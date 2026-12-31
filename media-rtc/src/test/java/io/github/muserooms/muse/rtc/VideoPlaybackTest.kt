package io.github.muserooms.muse.rtc

import io.github.muserooms.muse.protocol.VoiceCall
import io.github.muserooms.muse.protocol.VoicePcmSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackTest {
    private var now = 1_000L
    private var writes = 0
    private var capacity = 8 * VoiceCall.FRAME_BYTES
    private val sink = object : VoicePcmSink {
        override val queueCapacityBytes get() = capacity
        override var queuedBytes = 0
        override fun write(pcm: ByteArray): Int {
            writes++
            queuedBytes += pcm.size
            return queuedBytes
        }
        override fun flush() = queuedBytes.also { queuedBytes = 0 }
    }
    private val levels = mutableListOf<Boolean>()
    private val playback = VideoPlayback({ levels.add(it) }, {}, startBufferMs = 100) { now }
    private val sound = ByteArray(VoiceCall.FRAME_BYTES) { 2 }
    private val frameMs = VoiceCall.FRAME_BYTES * 1000L / (VoiceCall.SAMPLE_RATE * 2)
    private val enough = ((100 + frameMs - 1) / frameMs).toInt()

    private fun playAll() { while (playback.play(sink) == 0L) Unit }

    @Test fun theVoiceStartsOnceEnoughWaitsAndThenAllOfItGoesOut() {
        repeat(enough - 1) { playback.add(sound) }
        playAll()
        assertEquals(0, writes)
        assertTrue("the microphone is shut already", now < playback.playingUntilMs)
        playback.add(sound)
        playAll()
        assertEquals(enough, writes)
        assertTrue(levels.last())
    }

    @Test fun aLatePacketIsPlayedAtOnceWhileSoundIsLeftAndGatheredAgainAfterAGap() {
        repeat(enough) { playback.add(sound) }
        playAll()
        sink.queuedBytes = sound.size
        playback.add(sound)
        playAll()
        assertEquals(enough + 1, writes)
        sink.queuedBytes = 0
        now += 200
        playback.add(sound)
        playAll()
        assertEquals(enough + 1, writes)
    }

    @Test fun aShortLastPartIsPlayedAfterItsTime() {
        playback.add(sound)
        playAll()
        now += 99
        playAll()
        assertEquals(0, writes)
        now += 1
        playAll()
        assertEquals(1, writes)
    }

    @Test fun aFullOutputWaits() {
        repeat(enough + 8) { playback.add(sound) }
        playAll()
        assertEquals(8, writes)
        assertTrue(sink.queuedBytes <= capacity)
    }

    @Test fun anOutputThatDoesNotTellWhatItHoldsGetsTheSoundAtItsSpeed() {
        capacity = 0
        repeat(enough + 20) { playback.add(sound) }
        val start = now
        while (writes < enough + 20) now += playback.play(sink)
        assertEquals((enough + 19) * frameMs, now - start)
    }

    @Test fun speakingEndsWhenAllHasBeenHeardAndAnInterruptionClearsIt() {
        repeat(enough) { playback.add(sound) }
        playAll()
        sink.queuedBytes = 0
        now = playback.playingUntilMs
        playAll()
        assertFalse(levels.last())
        repeat(enough) { playback.add(sound) }
        playback.interrupt()
        playAll()
        assertEquals(enough, writes)
        assertTrue(playback.playingUntilMs <= now)
    }
}
