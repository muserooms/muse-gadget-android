package io.github.muserooms.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

enum class JsonType {
    STRING, INTEGER, NUMBER, BOOLEAN, OBJECT, ARRAY;

    internal fun accepts(value: Any?) = when (this) {
        STRING -> value is String
        INTEGER -> value is Int || value is Long || value is java.math.BigInteger
        NUMBER -> value is Number && value.toDouble().isFinite()
        BOOLEAN -> value is Boolean
        OBJECT -> value is JSONObject
        ARRAY -> value is JSONArray
    }
}

data class Parameter(val type: JsonType, val description: String)

/** Result codes the Skills rules define (protocols/README.md, Skills). Apps may add their own. */
object CommandCodes {
    const val UNKNOWN_SKILL = "unknown_skill"
    const val INVALID_PARAMS = "invalid_params"
    const val BUSY = "busy"
    const val UNSUPPORTED = "unsupported"
    const val FAILED = "failed"
    const val TIMEOUT = "timeout"
    val standard = setOf(UNKNOWN_SKILL, INVALID_PARAMS, BUSY, UNSUPPORTED, FAILED, TIMEOUT)
}

/** A command refusal safe to send to Muse. Arbitrary exception text never goes on the wire. */
class CommandFailure(
    val code: String,
    override val message: String,
    val payload: JSONObject? = null,
) : Exception(message) {
    init {
        require(code.matches(Regex("[a-z][a-z0-9_]{0,31}"))) { "error codes are short lowercase words" }
    }
}

class Command(
    val name: String,
    val description: String,
    required: Map<String, Parameter> = emptyMap(),
    optional: Map<String, Parameter> = emptyMap(),
    val timeoutMs: Long = 30_000,
    internal val handler: suspend (JSONObject) -> JSONObject,
) {
    private val required = required.toMap()
    private val optional = optional.toMap()

    init {
        require(name.length <= 64 && name.matches(Regex("""[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+""")))
        require(name.substringBefore('.') !in setOf("system", "file", "device", "link"))
        require(description.isNotBlank() && timeoutMs in 1..600_000)
        require(required.keys.intersect(optional.keys).isEmpty())
    }

    /**
     * Whether the command also fits the Skills rules: a name of at most 48 bytes and a description of
     * at most 300 UTF-8 bytes. A longer one still registers (the Linux client allows 64 and no limit),
     * but Muse may cut what it reads.
     */
    val followsSkillRules: Boolean
        get() = name.length <= MAX_SKILL_NAME_BYTES &&
            description.encodeToByteArray().size <= MAX_SKILL_DESCRIPTION_BYTES

    companion object {
        const val MAX_SKILL_NAME_BYTES = 48
        const val MAX_SKILL_DESCRIPTION_BYTES = 300
    }

    private fun schema(params: Map<String, Parameter>) = JSONObject().apply {
        for ((key, param) in params) {
            put(key, JSONObject().put("type", param.type.name.lowercase()).put("description", param.description))
        }
    }

    internal fun skill() = spec().put("name", name)

    internal fun spec() = JSONObject().put("description", description)
        .put("required", schema(required)).put("optional", schema(optional))
        .put("timeout_ms", timeoutMs + 5_000)

    internal suspend fun execute(args: JSONObject, onStart: () -> Unit = {}): JSONObject {
        val clean = JSONObject()
        for ((key, param) in required + optional) {
            if (!args.has(key) && key !in required) continue
            val value = args.opt(key)
            if (!param.type.accepts(value)) {
                return failure(CommandCodes.INVALID_PARAMS, "$key must be ${param.type.name.lowercase()}")
            }
            clean.put(key, value)
        }
        return try {
            val output = withTimeoutOrNull(timeoutMs) {
                onStart()
                handler(clean).also { currentCoroutineContext().ensureActive() }
            } ?: return failure(CommandCodes.TIMEOUT, "command timed out")
            JSONObject().put("ok", true).put("payload", output)
        } catch (e: CommandFailure) {
            failure(e.code, e.message, e.payload)
        } catch (e: CancellationException) {
            // Only a handler's own cancellation reaches here; a cancelled session rethrows.
            currentCoroutineContext().ensureActive()
            failure(CommandCodes.FAILED, "command cancelled")
        } catch (_: Exception) {
            failure(CommandCodes.FAILED, "command failed")
        }
    }
}

/**
 * A failed result in the official Linux client's shape, `{"ok":false,"error":"<message>"}` (with the
 * command's own `payload`, if it gave one). The code stays on the device: it goes only to the
 * command observer.
 */
private class FailedReply(val code: String) : JSONObject()

private fun failure(code: String, message: String, payload: JSONObject? = null): JSONObject =
    FailedReply(code).put("ok", false).put("error", message).put("payload", payload)

internal const val MAX_CONTROL_BYTES = 256 * 1024

/** Reuse across connections so handlers still running count toward the four slots. */
class CommandSlots {
    internal val permits = Semaphore(4)
}

/** The accepted command set belongs to exactly one registration on one session. */
internal class CommandDispatcher(
    private val device: DeviceDescription,
    commands: List<Command>,
    requestId: String,
    private val slots: CommandSlots = CommandSlots(),
    private val onCommandEvent: (String, String) -> Unit = { _, _ -> },
) {
    private val accepted = mutableMapOf<String, Command>()
    val registration = device.registerMessage(requestId)
    val omitted: Set<String>

    init {
        require(commands.distinctBy { it.name }.size == commands.size) { "duplicate command" }
        var size = ControlFraming.encodedSize(registration)
        require(size <= MAX_CONTROL_BYTES) { "device metadata too large" }
        val specs = registration.getJSONObject("params").getJSONObject("commands_v2")
        val skipped = mutableSetOf<String>()
        for (command in commands) {
            val spec = command.spec()
            // commands_v2 already contains device.health. Add a comma, quoted ASCII name and colon.
            val added = command.name.length + 4 + spec.toString().encodeToByteArray().size
            if (size + added > MAX_CONTROL_BYTES) {
                skipped.add(command.name)
            } else {
                size += added
                specs.put(command.name, spec)
                accepted[command.name] = command
            }
        }
        omitted = skipped
    }

    /** The skills document for `device.skills`: every command this registration carries. */
    private val skills = JSONObject().put("v", 1).put("skills", JSONArray().apply {
        for (command in accepted.values) put(command.skill())
    })

    private companion object {
        val BUILT_IN = setOf("device.health", "device.guide", "device.skills")
    }

    suspend fun dispatch(id: String, name: String, params: Any?, owned: () -> Boolean): JSONObject? {
        // Never expose a caller-supplied name, arguments, reply bodies or request IDs to diagnostics.
        val label = if (name in accepted || name in BUILT_IN) name else "unknown"
        fun report(event: String) {
            try {
                onCommandEvent(label, event)
            } catch (_: Exception) {
                // Observers must not affect command execution or replies.
            }
        }
        report("received")
        val reply = dispatchOwned(id, name, params, owned) { report("started") }
        report(when {
            reply == null -> "dropped"
            reply.optBoolean("ok") -> "ok"
            else -> (reply as? FailedReply)?.code ?: CommandCodes.FAILED
        })
        return reply
    }

    private suspend fun dispatchOwned(
        id: String, name: String, params: Any?, owned: () -> Boolean, onStart: () -> Unit,
    ): JSONObject? {
        fun envelope(result: JSONObject) = result.put("id", id).put("method", "link.result")
        if (id.isEmpty() || !owned()) return null
        val result = when {
            params !is JSONObject -> failure(CommandCodes.INVALID_PARAMS, "params must be an object")
            // Answered at once, outside the four slots: they only read what this session registered.
            name == "device.guide" && device.guide != null -> JSONObject().put("ok", true).put("payload", device.guidePayload())
            name == "device.skills" -> JSONObject().put("ok", true).put("payload", skills)
            else -> slots.permits.withPermit {
                currentCoroutineContext().ensureActive()
                if (!owned()) return null
                if (name == "device.health") JSONObject().put("ok", true).put("payload", deviceHealth())
                else accepted[name]?.execute(params, onStart)
                    ?: failure(CommandCodes.UNKNOWN_SKILL, "unknown command")
            }
        }
        currentCoroutineContext().ensureActive()
        if (!owned()) return null
        // Measure the actual wire JSON, including escapes and UTF-8 expansion.
        val reply = envelope(result)
        val size = runCatching { ControlFraming.encodedSize(reply) }.getOrNull()
        if (size != null && size <= 96 * 1024) return reply
        val error = envelope(failure(CommandCodes.FAILED, "command output too large or invalid"))
        return error.takeIf { ControlFraming.encodedSize(it) <= MAX_CONTROL_BYTES }
    }
}
