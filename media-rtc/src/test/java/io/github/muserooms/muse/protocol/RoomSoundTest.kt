package io.github.muserooms.muse.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomSoundTest {
    private val sound = RoomSound()
    private fun hear(from: Long, ms: Long) = (from until from + ms step 20).map { sound.speech(it, 20) }.last()

    @Test fun aShortNoiseIsNoSpeechHoweverOftenItComes() {
        for (second in 0..20L) assertFalse(hear(second * 1_000, 200))
    }

    @Test fun wordsAreSpeechAlsoWithShortPauses() {
        assertFalse(hear(0, 140))
        assertTrue(hear(400, 140))
        assertTrue("it goes on", hear(900, 20))
        assertFalse("after a long pause it begins anew", hear(3_000, 140))
    }
}
