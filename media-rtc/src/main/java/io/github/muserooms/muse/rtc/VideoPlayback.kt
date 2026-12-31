package io.github.muserooms.muse.rtc

import io.github.muserooms.muse.protocol.VoiceCall
import io.github.muserooms.muse.protocol.VoicePcmSink
import io.github.muserooms.muse.protocol.monotonicMs
import io.github.muserooms.muse.protocol.safeDeviceLatencyMs
import java.util.ArrayDeque

/**
 * Muse's voice in a video call, between the network and the output. Packets come one by one and not evenly, so
 * [startBufferMs] of sound is gathered before the output starts from nothing: a late packet then leaves no gap.
 */
internal class VideoPlayback(
    private val level: (speaking: Boolean) -> Unit,
    /** Something audible was played at this time. */
    private val heard: (Long) -> Unit,
    private val startBufferMs: Long = START_BUFFER_MS,
    private val clock: () -> Long = ::monotonicMs,
) {
    private class Part(val pcm: ByteArray, val audible: Boolean)

    private val queue = ArrayDeque<Part>()
    private var bytes = 0
    private var starting = true
    private var startedAt: Long? = null
    private var speaking = false
    /** When what was written has been played, for an output that does not tell what it holds. */
    private var outputUntil = 0L

    /** Muse is heard until then: the microphone stays shut in half duplex. */
    @Volatile var playingUntilMs = clock() - 300
        private set
    @Volatile var dropped = 0L
        private set

    @Synchronized fun add(pcm24: ByteArray) {
        for (start in pcm24.indices step VoiceCall.FRAME_BYTES) {
            val pcm = pcm24.copyOfRange(start, minOf(start + VoiceCall.FRAME_BYTES, pcm24.size))
            while (queue.isNotEmpty() && bytes + pcm.size > VoiceCall.MAX_PLAYBACK_BYTES) {
                bytes -= queue.removeFirst().pcm.size
                dropped++
            }
            queue.addLast(Part(pcm, VoiceCall.pcmRms(pcm) > 300))
            bytes += pcm.size
        }
    }

    @Synchronized fun clear() {
        queue.clear()
        bytes = 0
        outputUntil = 0
        starting = true
        startedAt = null
    }

    @Synchronized fun interrupt() {
        clear()
        playingUntilMs = clock() - 300
    }

    /** Writes the next part when it is time for it. Returns the wait until the next call. */
    @Synchronized fun play(sink: VoicePcmSink): Long {
        val next = queue.peekFirst()
        val capacity = sink.queueCapacityBytes
        if (buffering(sink)) {
            // It is about to be heard: the microphone must not open meanwhile.
            if (queue.any { it.audible }) playingUntilMs = maxOf(playingUntilMs, clock() + startBufferMs)
            return WAIT_MS
        }
        if (next == null || capacity > 0 && sink.queuedBytes + next.pcm.size > capacity) {
            if (speaking && clock() >= playingUntilMs) tell(false)
            return WAIT_MS
        }
        queue.removeFirst()
        bytes -= next.pcm.size
        val written = sink.write(next.pcm).coerceAtLeast(0)
        val now = clock()
        outputUntil = if (capacity > 0) now + duration(written) else maxOf(outputUntil, now) + duration(next.pcm.size)
        if (next.audible) {
            playingUntilMs = maxOf(playingUntilMs, outputUntil + safeDeviceLatencyMs { sink.outputLatencyMs } + VoiceCall.SETTLE_MS)
            heard(now)
        }
        val active = now < playingUntilMs
        if (active || speaking != active) tell(active)
        // An output that tells what it holds takes all that fits; another gets its sound at the speed it plays.
        return if (capacity > 0) 0 else (outputUntil - now - duration(next.pcm.size)).coerceIn(0, MAX_AHEAD_MS)
    }

    private fun buffering(sink: VoicePcmSink): Boolean {
        val dry = if (sink.queueCapacityBytes > 0) sink.queuedBytes <= 0 else clock() >= outputUntil
        if (dry && !starting) starting = true
        if (queue.isEmpty()) {
            startedAt = null
            return false
        }
        if (!starting) return false
        val since = startedAt ?: clock().also { startedAt = it }
        // The time limit lets a short last part be played too.
        starting = duration(bytes) < startBufferMs && clock() - since < startBufferMs
        if (!starting) startedAt = null
        return starting
    }

    private fun tell(now: Boolean) {
        speaking = now
        level(now)
    }

    private fun duration(bytes: Int) = bytes * 1000L / (VoiceCall.SAMPLE_RATE * 2)

    private companion object {
        /** More than a voice call's: the packets come over UDP, and the device decodes video beside them. */
        const val START_BUFFER_MS = 100L
        const val WAIT_MS = 10L
        const val MAX_AHEAD_MS = 200L
    }
}
