package io.github.muserooms.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.UUID

/** Opt-in. Only the crash kind, count, version, uptime and exception class can go on the wire. */
class CrashReports internal constructor(private val store: GadgetStateStore) {
    companion object {
        /** ERROR_REPORT.md: fault.cause is 1 to 47 characters, version 1 to 31. */
        const val MAX_CAUSE_CHARS = 47
        const val MAX_VERSION_CHARS = 31

        /** Printable ASCII only, cut to [limit]; null when nothing is left. Like the Linux client's _printable. */
        internal fun printable(text: String, limit: Int): String? =
            text.map { if (it in ' '..'~') it else ' ' }.joinToString("").take(limit).takeIf { it.isNotBlank() }

        internal fun defaultBootId(): String? =
            runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull()
    }

    private val file = File(store.dir, "error_report.json")
    private val sending = Mutex()
    private var boot: String? = null
    private var run: String? = null
    @Volatile private var current: Run? = null
    @Volatile private var lastSentId: String? = null

    private fun record(state: JSONObject, reason: String, error: Throwable? = null, uptime: Long? = null) {
        val count = state.optInt("count", 0) + 1
        val report = JSONObject().put("schema_version", 1).put("kind", "crash")
            .put("reason", reason).put("consecutive_count", count)
        printable(state.optString("version", MuseApi.APP_VERSION), MAX_VERSION_CHARS)?.let { report.put("version", it) }
        if (error != null) {
            // The class name comes from this program's own code; its message never goes on the wire.
            printable(error.javaClass.simpleName, MAX_CAUSE_CHARS)?.let {
                report.put("fault", JSONObject().put("cause", it))
            }
            if (uptime != null && uptime >= 0) report.put("uptime_seconds", uptime)
        }
        state.remove("run")
        state.remove("boot")
        state.put("count", count).put("pending", report).put("id", UUID.randomUUID().toString())
    }

    fun recordCrash() = synchronized(store.lock) {
        if (store.loadPairing() == null) return@synchronized
        val state = store.readJson(file) ?: JSONObject()
        record(state, "unhandled_exception")
        store.writeAtomic(file, state.toString())
    }

    fun recordNormalExit() = synchronized(store.lock) {
        val state = store.readJson(file) ?: return@synchronized
        state.remove("run")
        state.remove("boot")
        store.writeAtomic(file, state.put("count", 0).toString())
    }

    /** Called again when a running service discovers a new pairing. */
    internal fun beginOwner() = synchronized(store.lock) {
        val id = run ?: return@synchronized
        if (store.loadPairing() == null) return@synchronized
        val state = store.readJson(file) ?: JSONObject()
        if (state.opt("run") == id) return@synchronized
        if (state.has("run") && boot != null && state.opt("boot") == boot) {
            record(state, "unclean_exit")
        } else if (state.has("run")) {
            state.put("count", 0)
        }
        state.put("run", id).put("boot", boot).put("version", MuseApi.APP_VERSION)
        store.writeAtomic(file, state.toString())
    }

    /**
     * One service lifetime, for an app whose service is not a single coroutine (see [trackService]).
     * Close it on a normal stop; [fail] records the fault instead. A run that never ends (the process
     * was killed) is reported as an unclean exit by the next run on the same boot.
     */
    inner class Run internal constructor(
        private val handle: RandomAccessFile,
        private val lease: FileLock,
        private val startNanos: Long,
    ) : Closeable {
        private var ended = false

        /** Records the fault as this run's end. Safe from an uncaught-exception handler. */
        fun fail(error: Throwable) = end(error)

        override fun close() = end(null)

        private fun end(fault: Throwable?) {
            synchronized(store.lock) {
                if (ended) return
                ended = true
                runCatching {
                    val state = store.readJson(file)
                    if (state != null && state.opt("run") == run) {
                        if (fault == null) recordNormalExit() else {
                            record(state, "unhandled_exception", fault, (System.nanoTime() - startNanos) / 1_000_000_000)
                            store.writeAtomic(file, state.toString())
                        }
                    }
                }
                run = null
                boot = null
                if (current === this) current = null
            }
            runCatching { lease.release() }
            runCatching { handle.close() }
        }
    }

    /** Starts a [Run]. Pass Android's boot count if boot_id cannot be read. Fails if a run is already active. */
    fun watchRun(bootId: String? = defaultBootId()): Run {
        // An unfinished marker belongs to a dead process only if no service still holds this file.
        val handle = RandomAccessFile(File(store.dir, ".report.lock"), "rw")
        val lease: FileLock? = try {
            handle.channel.tryLock()
        } catch (e: Exception) {
            handle.close()
            throw e
        }
        if (lease == null) {
            handle.close()
            error("Service reporting already active")
        }
        return synchronized(store.lock) {
            run = UUID.randomUUID().toString()
            boot = bootId?.takeIf { it.isNotBlank() }
            Run(handle, lease, System.nanoTime()).also { current = it }
        }.also { runCatching { beginOwner() } }
    }

    /**
     * Records an uncaught exception as the active run's fault, then hands it to the handler that was
     * installed before. Call once, after [watchRun]; without an active run it only passes the exception on.
     */
    fun installUncaughtHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { current?.fail(error) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Wrap one service lifetime. Pass Android's boot count if boot_id cannot be read. */
    suspend fun <T> trackService(
        bootId: String? = defaultBootId(),
        block: suspend () -> T,
    ): T {
        val tracked = watchRun(bootId)
        var fault: Exception? = null
        try {
            return block()
        } catch (e: Exception) {
            if (e !is CancellationException) fault = e
            throw e
        } finally {
            fault?.let(tracked::fail) ?: tracked.close()
        }
    }

    internal fun clear() {
        lastSentId = null
        file.delete()
    }

    internal suspend fun sendPending(send: suspend (JSONObject) -> Unit): Unit = sending.withLock {
        val state = synchronized(store.lock) { store.readJson(file) } ?: return@withLock
        val id = state.optString("id")
        if (id.isNotEmpty() && id == lastSentId) return@withLock
        val report = state.optJSONObject("pending") ?: return@withLock
        send(JSONObject().put("method", "link.error_report").put("report", report))
        if (id.isNotEmpty()) lastSentId = id
        synchronized(store.lock) {
            runCatching {
                val current = store.readJson(file)
                if (current != null && current.optString("id") == id) {
                    current.remove("pending")
                    store.writeAtomic(file, current.toString())
                }
            }
            Unit
        }
    }
}
