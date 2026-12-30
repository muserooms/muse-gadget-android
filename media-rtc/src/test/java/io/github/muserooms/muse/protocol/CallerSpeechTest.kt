package io.github.muserooms.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerSpeechTest {
    private val speech = CallerSpeech()

    /** A second of sound as loud as quiet speech; true when it counts. */
    private fun second() = (1..25).count { speech.goesOn(200, 960) } > 0

    @Test fun soundThatMuseDoesNotTakeForSpeechDoesNotCount() = assertFalse(second())

    @Test fun longSpeechCountsUntilMuseHearsItsEnd() {
        for (end in listOf("input_audio_buffer.speech_stopped", "hatch.voice.turn_started", "hatch.voice.input_suppressed",
            "conversation.item.input_audio_transcription.completed", "response.created")) {
            speech.event("input_audio_buffer.speech_started")
            repeat(30) { assertTrue(second()) }
            speech.event("response.output_audio_transcript.delta")
            assertTrue(second())
            speech.event(end)
            assertFalse(end, second())
        }
    }

    @Test fun aPauseIsSilenceEvenWhileSpeechIsOpen() {
        speech.event("input_audio_buffer.speech_started")
        assertTrue(second())
        assertFalse(speech.goesOn(40, 960))
    }

    @Test fun aNoisyRoomLetsTheCountdownRunToItsEnd() {
        val shown = mutableListOf<Int>()
        val timer = CallSilenceTimer { shown.add(it) }
        var ended = -1L
        for (ms in 0L..60_000L step 40) {
            if (speech.goesOn(200, 960)) timer.speech()
            if (timer.expired(false, ms)) { ended = ms; break }
        }
        assertEquals(7_000L, ended)
        assertEquals(listOf(5, 4, 3, 2, 1), shown)
    }
}
