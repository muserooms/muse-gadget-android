package io.github.muserooms.muse.protocol

import io.github.muserooms.muse.protocol.VoiceCall.Companion.FRAME_BYTES
import io.github.muserooms.muse.protocol.VoiceCall.Companion.FRAME_MS
import io.github.muserooms.muse.protocol.VoiceCall.Companion.MAX_PLAYBACK_BYTES
import io.github.muserooms.muse.protocol.VoiceCall.Companion.SETTLE_MS
import io.github.muserooms.muse.protocol.VoiceCall.Companion.pcmRms
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque

/** All gate, queue and nonblocking output operations share one lock with barge-in. */
internal class VoicePlayback(
    private val sink: VoicePcmSink,
    private val halfDuplex: Boolean,
    private val emit: (VoiceCallEvent) -> Unit,
    private val inputLatency: () -> Long = { 0L },
    /** Half duplex keeps the microphone shut through the pauses of a reply; [replyDone] tells when Muse finished it. */
    private val holdThroughReply: Boolean = false,
    private val replyDone: () -> Boolean = { true },
    /** How much of a reply is kept back when the output starts from nothing, so that a late packet leaves no gap. */
    private val startBufferMs: Long = 0L,
    private val clock: () -> Long = ::monotonicMs,
) {
    private val gate = ReplyGate()
    private sealed interface Held
    private class Audio(val id: String?) : Held { val data = ByteArrayOutputStream() }
    private class Words(val event: VoiceCallEvent, val providers: List<String>, val size: Int) : Held
    private class Frame(val pcm: ByteArray, val audible: Boolean, val id: String?)
    private val waiting = mutableListOf<Held>()
    private var waitingBytes = 0
    private var waitingTextBytes = 0
    private val queue = ArrayDeque<Frame>()
    private var queuedBytes = 0
    private var audibleFrames = 0
    private var receivedAudio = false
    private val sources = mutableMapOf<String, String?>()
    private val offsets = linkedMapOf<String?, Long>()
    private val remaining = ArrayDeque<Pair<Int, String?>>()
    private var audibleQueued = 0
    private var quietSinceAudible = 0L
    private var lastSeen = 0L
    private var lastMoved = 0L
    private var playingUntil = 0L
    private var outputUntil = 0L
    private var waited = 0L
    private var starting = true
    private var startedAt: Long? = null
    private var activity = clock()
    var held = false
        private set
    var epoch = 0
        private set

    fun hold(value: Boolean) {
        if (value != held) epoch++
        held = value
        if (value) replyOpen = false
    }

    fun active() { activity = clock() }

    private fun outputLatencyMs(): Long = safeDeviceLatencyMs { sink.outputLatencyMs }
    private fun inputLatencyMs(): Long = safeDeviceLatencyMs(inputLatency)

    val response get() = gate.openResponse
    val audible get() = audibleFrames > 0 || audibleQueued > 0 || clock() < playingUntil
    val gated get() = held || halfDuplex &&
        (audibleFrames > 0 || audibleQueued > 0 || clock() < playingUntil + inputLatencyMs() || inReply())
    val speaking get() = audible || response != null || inReply()

    private var replyOpen = false
    private var wordsUntil = 0L

    /** The words or the sound of a reply reach the user: the reply is on from here. */
    private fun replyHeard(words: Boolean) {
        if (!holdThroughReply || held) return
        replyOpen = true
        if (words) wordsUntil = clock() + REPLY_WORDS_MS
    }

    /**
     * From the first word or sound of a reply until Muse has finished it and it has played, pauses
     * between its sentences included. When no word of its end comes, it is over after
     * [REPLY_QUIET_MS] of quiet, as in the ESP32 SDK.
     */
    private fun inReply(): Boolean {
        if (!replyOpen) return false
        val quietFor = clock() - maxOf(playingUntil, wordsUntil)
        if (audibleFrames == 0 && audibleQueued <= 0 && quietFor >= 0 && (quietFor >= REPLY_QUIET_MS || replyDone())) {
            replyOpen = false
        }
        return replyOpen
    }

    private var lastAudibleAt = 0L

    /**
     * Muse's reply is not over: it is [speaking], or some of its audio still waits anywhere (to be
     * confirmed, in this queue, or in the device's buffer), quiet stretches between sentences
     * included. The silence timer starts only once this is false. Audio left long after the last
     * audible frame (a stream of silence) no longer counts, after [REPLY_TAIL_MS].
     */
    val replying get() = speaking || clock() - lastAudibleAt < REPLY_TAIL_MS &&
        (waitingBytes > 0 || queue.isNotEmpty() || (room != null && runCatching { sink.queuedBytes }.getOrDefault(0) > 0))

    fun interrupt() {
        gate.interrupt()
        applyFlush()
    }

    fun event(event: JSONObject) {
        val wasHolding = gate.holding
        val lastItem = gate.item
        gate.onEvent(event)
        applyFlush()
        if (wasHolding && !gate.holding) {
            if (gate.confirmed) {
                for (held in waiting) when (held) {
                    is Audio -> enqueue(held.data.toByteArray(), held.id)
                    is Words -> {
                        replyHeard(words = true)
                        emit(held.event)
                    }
                }
            }
            clearWaiting()
        }
        if (event.opt("type") == "hatch.voice.input_suppressed" && lastItem != null && gate.item == null) {
            emit(VoiceCallEvent.InputSuppressed)
        }
    }

    fun words(event: VoiceCallEvent, text: String) {
        when (gate.wordsVerdict()) {
            ReplyGate.VERDICT_PLAY -> {
                replyHeard(words = true)
                emit(event)
            }
            ReplyGate.VERDICT_HOLD -> {
                val size = text.encodeToByteArray().size
                if (waiting.size >= 4096 || waitingTextBytes + size > 65536) {
                    gate.overflow()
                    applyFlush()
                    return
                }
                waiting.add(Words(event, gate.wordsIds, size))
                waitingTextBytes += size
            }
        }
    }

    fun audio(event: JSONObject, pcm: ByteArray, ready: Boolean, latest: String?) {
        val quiet = !receivedAudio && waitingBytes == 0 && pcm.all { it == 0.toByte() }
        if (!ready) {
            require(quiet) { "Audio received before voice readiness" }
            return
        }
        val verdict = gate.audioVerdict(event)
        val provider = ReplyGate.providerId(event)
        val id = if (provider == null || verdict == ReplyGate.VERDICT_DROP) latest else {
            if (provider !in sources) sources[provider] = latest
            sources[provider]
        }
        applyFlush()
        if (quiet || verdict == ReplyGate.VERDICT_DROP) return
        if (verdict == ReplyGate.VERDICT_HOLD) {
            val last = waiting.lastOrNull() as? Audio
            val joins = last != null && last.id == id
            if (!joins && waiting.size >= 4096 || waitingBytes + pcm.size > MAX_PLAYBACK_BYTES) {
                gate.overflow()
                applyFlush()
                return
            }
            val slot = if (joins) last!! else Audio(id).also { waiting.add(it) }
            slot.data.write(pcm)
            waitingBytes += pcm.size
            if (pcmRms(pcm) >= 300) lastAudibleAt = clock()
        } else enqueue(pcm, id)
    }

    /** Whether [bytes] more fit the queue; the caller waits until they do. */
    fun hasRoom(bytes: Int) = queue.isEmpty() || queuedBytes + bytes <= MAX_PLAYBACK_BYTES

    private fun clearWaiting() {
        waiting.clear()
        waitingBytes = 0
        waitingTextBytes = 0
    }

    private fun enqueue(pcm: ByteArray, id: String?) {
        receivedAudio = true
        for (start in pcm.indices step FRAME_BYTES) {
            val part = pcm.copyOfRange(start, minOf(start + FRAME_BYTES, pcm.size))
            val audible = pcmRms(part) >= 300
            queue.addLast(Frame(part, audible, id))
            if (audible) {
                lastAudibleAt = clock()
                audibleFrames++
                replyHeard(words = false)
                if (halfDuplex) epoch++
                active()
            }
        }
        queuedBytes += pcm.size
        val offset = offsets.remove(id) ?: 0L
        offsets[id] = offset + pcm.size / 2
        if (offsets.size > ReplyGate.MAX_IDS) {
            val live = mutableSetOf(id)
            queue.mapTo(live) { it.id }
            remaining.mapTo(live) { it.second }
            waiting.filterIsInstance<Audio>().mapTo(live) { it.id }
            for ((source, response) in sources) if (gate.ids[source] != ReplyGate.STALE) live.add(response)
            (offsets.keys - live).take(offsets.size - ReplyGate.MAX_IDS).forEach { offsets.remove(it) }
        }
        emit(VoiceCallEvent.AudioChunk(id, offset, pcm))
    }

    private fun applyFlush() {
        val (playing, held) = gate.takeFlush()
        if (playing) flush()
        else if (held) {
            if (gate.holding) {
                waiting.removeAll { it !is Words || it.providers.isNotEmpty() &&
                    it.providers.all { source -> gate.ids[source] == ReplyGate.STALE } }
                waitingBytes = 0
                waitingTextBytes = waiting.sumOf { (it as Words).size }
            } else clearWaiting()
        }
    }

    private val room get() = sink.queueCapacityBytes.takeIf { it >= 2 * FRAME_BYTES }
    private fun duration(bytes: Int) = bytes.toLong() * FRAME_MS / FRAME_BYTES

    fun observe() {
        if (audibleQueued <= 0) return
        val now = clock()
        val audible = sink.queuedBytes - quietSinceAudible
        if (audible > 0) {
            if (audible < audibleQueued) lastMoved = now
            audibleQueued = audible.toInt()
            lastSeen = now
        } else {
            val finished = maxOf(now, lastSeen + duration(audibleQueued)) + outputLatencyMs()
            playingUntil = maxOf(playingUntil, finished + SETTLE_MS)
            audibleQueued = 0
        }
    }

    fun lastActivity(): Long {
        var last = maxOf(activity, playingUntil - SETTLE_MS)
        if (audibleQueued > 0) room?.let { last = maxOf(last, minOf(clock(), lastMoved + duration(it) + FRAME_MS)) }
        return last
    }

    private fun trimOutput(bytes: Int) {
        var count = bytes
        val kept = ArrayDeque<Pair<Int, String?>>()
        while (count > 0 && remaining.isNotEmpty()) {
            val (size, id) = remaining.removeLast()
            val keep = minOf(size, count)
            kept.addFirst(keep to id)
            count -= keep
        }
        remaining.clear()
        remaining.addAll(kept)
    }

    fun flush() {
        val queued = queue.map { it.id }
        var failure = runCatching { observe(); activity = minOf(clock(), lastActivity()) }.exceptionOrNull()
        val latency = outputLatencyMs()
        val flushedPlayingUntil = when {
            latency <= 0L -> 0L
            audibleQueued > 0 -> lastMoved + latency + SETTLE_MS
            else -> minOf(playingUntil, clock() + latency + SETTLE_MS)
        }
        clearWaiting()
        queue.clear()
        queuedBytes = 0
        audibleFrames = 0
        audibleQueued = 0
        replyOpen = false // The reply talked over, or tapped away, is over.
        quietSinceAudible = 0
        receivedAudio = false
        playingUntil = flushedPlayingUntil
        outputUntil = 0
        waited = 0
        val discarded = runCatching { sink.flush() }
        if (failure == null) failure = discarded.exceptionOrNull()
        trimOutput(discarded.getOrDefault(0))
        val ids = (remaining.map { it.second } + queued).distinct()
        remaining.clear()
        if (ids.isNotEmpty()) {
            val notify = runCatching { emit(VoiceCallEvent.PlaybackFlushed(ids)) }
            if (failure == null) failure = notify.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    /**
     * Whether sound waits before the output starts from nothing, at the start of a reply or after a gap. As in the ESP32
     * SDK, it goes on once enough has come or the time for it is over, so that a last short packet is played too.
     */
    private fun buffering(): Boolean {
        val dry = if (room != null) sink.queuedBytes <= 0 else clock() >= outputUntil
        if (queue.isEmpty()) {
            if (dry) { starting = true; startedAt = null }
            return false
        }
        if (dry && !starting) { starting = true; startedAt = null }
        if (!starting) return false
        val since = startedAt ?: clock().also { startedAt = it }
        starting = duration(queuedBytes) < startBufferMs && clock() - since < startBufferMs
        return starting
    }

    /** Return the wait until the next attempt. A stalled device gets a real write, so it can fail. */
    fun play(): Long {
        observe()
        if (buffering()) return FRAME_MS / 4
        val next = queue.peekFirst() ?: return if (audibleQueued in 1..2 * FRAME_BYTES) 5 else 10
        val capacity = room
        if (capacity != null && waited <= duration(capacity) + FRAME_MS) {
            val need = sink.queuedBytes + next.pcm.size - capacity
            if (need > 0) {
                val step = duration(need).coerceIn(FRAME_MS / 4, FRAME_MS)
                waited += step
                return step
            }
        }
        waited = 0
        val pending = sink.write(next.pcm).coerceAtLeast(0)
        queue.removeFirst()
        queuedBytes -= next.pcm.size
        remaining.addLast(next.pcm.size to next.id)
        trimOutput(pending)
        val now = clock()
        outputUntil = now + duration(pending)
        if (next.audible) {
            audibleFrames--
            playingUntil = outputUntil + outputLatencyMs() + SETTLE_MS
            activity = now
            quietSinceAudible = 0
            lastSeen = now
            lastMoved = now
            audibleQueued = if (capacity != null) pending else 0
        } else quietSinceAudible += next.pcm.size
        return if (capacity == null) duration(next.pcm.size) else 0L
    }

    suspend fun drain() {
        val latency = synchronized(this) { outputLatencyMs() }
        val deadline = synchronized(this) { maxOf(clock(), outputUntil) + latency + duration(MAX_PLAYBACK_BYTES) + SETTLE_MS }
        var heldBefore = 0
        while (true) {
            synchronized(this) {
                observe()
                val held = if (room != null) sink.queuedBytes.coerceAtLeast(0) else 0
                val now = clock()
                if (held > 0 || heldBefore > 0) {
                    val activeHeld = if (held > 0) held else heldBefore
                    outputUntil = maxOf(outputUntil, now + duration(activeHeld))
                    heldBefore = held
                }
                if (now >= deadline || queue.isEmpty() && now >= maxOf(playingUntil, outputUntil + latency) && held == 0) return
            }
            delay(FRAME_MS)
        }
    }
}

/** How long after Muse's last audible frame leftover reply audio still counts as its reply. */
internal const val REPLY_TAIL_MS = 10_000L

/** A reply whose end never comes keeps the microphone shut this long past its last sound or word (ESP32: CALL_REPLY_QUIET_US). */
internal const val REPLY_QUIET_MS = 3_000L

/** Words can come before their first sound, which gets this long to follow (ESP32: caption_until). */
internal const val REPLY_WORDS_MS = 600L
