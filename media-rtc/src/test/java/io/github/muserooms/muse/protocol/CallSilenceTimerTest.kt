package io.github.muserooms.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSilenceTimerTest {
    private val shown = mutableListOf<Int>()
    private val timer = CallSilenceTimer { shown.add(it) }

    @Test fun noSpeechEndsAfterSevenSeconds() {
        for (second in 0..6) assertFalse(timer.expired(false, second * 1000L))
        assertEquals(listOf(5, 4, 3, 2, 1), shown)
        assertTrue(timer.expired(false, 7000))
    }

    @Test fun busyTimeDoesNotConsumeReplyWindow() {
        timer.reply("おはようございます。")
        assertFalse(timer.expired(true, 0))
        assertFalse(timer.expired(true, 60_000))
        assertFalse(timer.expired(false, 61_000))
        assertFalse(timer.expired(false, 75_999))
        assertTrue(timer.expired(false, 76_000))
    }

    @Test fun questionWaitsThirtySeconds() {
        for (text in listOf("どうですか？", "Ready? ", "始めましょうか。")) {
            timer.reply(text)
            assertFalse(timer.expired(false, 0))
            assertFalse(timer.expired(false, 29_999))
            assertTrue(timer.expired(false, 30_000))
        }
    }

    @Test fun aSoundAfterAQuestionDoesNotShortenTheTimeToAnswer() {
        timer.reply("Ready?")
        assertFalse(timer.expired(false, 0))
        timer.speech()
        assertFalse(timer.expired(false, 1_000))
        assertFalse(timer.expired(false, 30_999))
        assertTrue(timer.expired(false, 31_000))
        // The next reply asks nothing.
        timer.reply("Good.")
        timer.speech()
        assertFalse(timer.expired(false, 40_000))
        assertTrue(timer.expired(false, 55_000))
    }

    @Test fun aShortSoundNeitherStopsTheCountdownNorLetsTheCallEndAtOnce() {
        timer.reply("Good.")
        timer.expired(false, 0)
        timer.expired(false, 10_000)
        timer.sound(10_100)
        timer.expired(false, 10_100)
        assertEquals("still counting", listOf(5), shown)
        timer.expired(false, 14_000)
        timer.sound(14_500)
        assertFalse("time for words to follow", timer.expired(false, 17_400))
        assertTrue(timer.expired(false, 17_500))
        assertFalse("never cancelled", 0 in shown)
    }

    @Test fun speechAndNewReplyCancelCountdown() {
        timer.expired(false, 0)
        timer.expired(false, 6000)
        timer.speech()
        assertFalse(timer.expired(false, 7000))
        timer.expired(false, 17_000)
        assertFalse(timer.expired(true, 18_000))
        assertEquals(listOf(1, 0, 5, 0), shown)
    }
}
