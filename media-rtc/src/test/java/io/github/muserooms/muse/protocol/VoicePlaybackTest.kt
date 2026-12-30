package io.github.muserooms.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoicePlaybackTest {
    private var now = 1000L
    private var writes = 0
    private val sink = object : VoicePcmSink {
        override val queueCapacityBytes = 3840
        override var queuedBytes = 0
        override fun write(pcm: ByteArray): Int {
            check(queuedBytes + pcm.size <= queueCapacityBytes) { "stalled" }
            writes++
            queuedBytes += pcm.size
            return queuedBytes
        }
        override fun flush() = queuedBytes.also { queuedBytes = 0 }
    }
    private val events = mutableListOf<VoiceCallEvent>()
    private val playback = VoicePlayback(sink, true, { events.add(it) }) { now }
    private val sound = ByteArray(1920) { 2 }
    private val quiet = ByteArray(1920)
    private fun provider(id: String) = JSONObject().put("type", "continuous_audio_video.delta").put("response_id", id)
    private fun hear() = playback.event(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "i"))
    private fun confirm() = playback.event(JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "i")
        .put("submission_message_id", "m"))
    private fun create(id: String) = playback.event(JSONObject().put("type", "response.created")
        .put("response", JSONObject().put("id", id)))
    private fun words(id: String, text: String) = playback.words(VoiceCallEvent.TranscriptDelta(id, text), text)

    @Test fun onlyCurrentProviderWordsAndAudioSurviveReplacement() {
        hear()
        create("a")
        words("a", "drop")
        playback.audio(provider("one"), sound, true, "a")
        create("b")
        words("b", "keep")
        playback.audio(provider("two"), sound, true, "b")
        playback.audio(provider("two"), quiet, true, "c")
        playback.audio(provider("one"), sound, true, "a")
        assertTrue(events.isEmpty())
        confirm()
        assertEquals(VoiceCallEvent.TranscriptDelta("b", "keep"), events.first())
        val accepted = events.last() as VoiceCallEvent.AudioChunk
        assertEquals("b", accepted.responseId)
        assertArrayEquals(sound + quiet, accepted.pcm)
        playback.play()
        playback.interrupt()
        assertEquals(VoiceCallEvent.PlaybackFlushed(listOf("b")), events.last())
        playback.audio(provider("two"), sound, true, "b")
        words("b", "late")
        assertEquals(3, events.size)
        assertFalse(playback.gated)
    }

    private val frame = ByteArray(VoiceCall.FRAME_BYTES) { 2 }

    @Test fun aReplyStartsOnceSomeOfItWaitsAndAgainAfterAGap() {
        val pb = VoicePlayback(sink, true, {}, startBufferMs = 60) { now }
        pb.audio(provider("p"), frame, true, null)
        pb.play()
        assertEquals("40 ms is not enough yet", 0, writes)
        assertTrue("the microphone is shut already", pb.gated)
        pb.audio(provider("p"), frame, true, null)
        repeat(2) { pb.play() }
        assertEquals(2, writes)
        // While sound is left in the device, more goes to it at once.
        sink.queuedBytes = frame.size
        pb.audio(provider("p"), frame, true, null)
        pb.play()
        assertEquals(3, writes)
        // The device ran dry: the next packets are gathered again, instead of a gap after each.
        sink.queuedBytes = 0
        now += 100
        pb.audio(provider("p"), frame, true, null)
        pb.play()
        assertEquals(3, writes)
    }

    @Test fun aShortLastPacketIsPlayedAfterItsTime() {
        val pb = VoicePlayback(sink, true, {}, startBufferMs = 60) { now }
        pb.audio(provider("p"), frame, true, null)
        pb.play()
        now += 59
        pb.play()
        assertEquals(0, writes)
        now += 1
        pb.play()
        assertEquals(1, writes)
    }

    @Test fun audibleTailEndsWhileQuietAudioStillQueued() {
        playback.audio(provider("p"), sound, true, null)
        playback.audio(provider("p"), quiet, true, "second")
        playback.play()
        playback.play()
        assertTrue(playback.gated)
        sink.queuedBytes = quiet.size
        now += 40
        playback.observe()
        now += 201
        assertFalse(playback.gated)
        assertEquals(quiet.size, sink.queuedBytes)
        val chunks = events.filterIsInstance<VoiceCallEvent.AudioChunk>()
        assertEquals(960L, chunks.last().offset)
        assertNull(chunks.last().responseId)
    }

    @Test fun replyLastsUntilAllItsAudioHasPlayed() {
        playback.audio(provider("p"), sound, true, null)
        playback.audio(provider("p"), quiet, true, null)
        playback.play()
        playback.play()
        sink.queuedBytes = quiet.size
        now += 40
        playback.observe()
        now += 201
        // The pause after a sentence: no longer audible, but the reply is still playing.
        assertFalse(playback.speaking)
        assertTrue(playback.replying)
        sink.queuedBytes = 0
        assertFalse(playback.replying)
    }

    @Test fun silenceLeftLongAfterTheReplyDoesNotCount() {
        playback.audio(provider("p"), sound, true, null)
        playback.play()
        sink.queuedBytes = 0
        playback.observe()
        now += 1000
        playback.audio(provider("p"), quiet, true, null)
        assertTrue(playback.replying)
        now += REPLY_TAIL_MS
        assertFalse(playback.replying)
    }

    @Test fun aFullOutputGetsOneBoundedWaitAndThenARealWrite() {
        sink.queuedBytes = sink.queueCapacityBytes
        playback.audio(provider("p"), sound, true, "r")
        var total = 0L
        assertThrows(IllegalStateException::class.java) {
            repeat(8) { total += playback.play() }
        }
        assertEquals(160L, total)
        assertEquals(0, writes)
        playback.flush()
        assertEquals(VoiceCallEvent.PlaybackFlushed(listOf("r")), events.last())
    }

    @Test fun whatWaitsForConfirmationIsBoundedAndTooMuchOfItDoesNotEndTheCall() {
        fun said() = events.filterIsInstance<VoiceCallEvent.TranscriptDelta>().map { it.text }
        hear()
        create("a")
        words("a", "é".repeat(32768))
        words("a", "x")
        confirm()
        assertEquals(listOf("é".repeat(32768)), said())
        events.clear()
        playback.event(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "j"))
        create("b")
        repeat(4097) { words("b", "a") }
        val audio = provider("one")
        repeat(126) { playback.audio(audio, sound, true, "b") }
        playback.event(JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "j").put("submission_message_id", "n"))
        assertEquals(emptyList<String>(), said()) // The words go with their sound.
        assertEquals(0, heard())
    }

    @Test fun defaultFalseWakeGuardStartsAfterThePreRollAndOnlyForVoiceActivation() {
        val wake = MicInput(0, false)
        val manual = MicInput(0, false)
        wake.armWake(48_000)
        repeat(150) { index ->
            val data = if (index < 25) sound else quiet
            val frame = wake.prepare(data, false, 40L * index)
            assertFalse(wake.noSpeech)
            wake.sent(frame, false, 1920L * index)
            manual.sent(frame, false, 1920L * index)
        }
        assertTrue(wake.noSpeech)
        assertFalse(manual.noSpeech)
    }

    @Test fun discardedSpeechDoesNotOpenOrExtendTheMicTail() {
        val input = MicInput(500, true)
        val soft = ByteArray(1920) { if (it % 2 == 0) 1 else 0 }
        input.prepare(sound, false, now) // Discarded while waiting for the send lock.
        assertArrayEquals(quiet, input.prepare(soft, false, now + 40).pcm)
        input.sent(input.prepare(sound, false, now + 80))
        input.prepare(sound, false, now + 440)
        assertArrayEquals(soft, input.prepare(soft, false, now + 480).pcm)
        assertArrayEquals(quiet, input.prepare(soft, false, now + 481).pcm)
        assertEquals(960L, input.stats!!.sentSamples)
    }

    @Test fun discardedCaptureIsCountedApartFromWhatWasSent() {
        val input = MicInput(0, true)
        input.gated(sound.copyOf(480), eof = false)
        input.gated(quiet, eof = true) // Silence made after the input ended is not capture.
        input.sent(input.prepare(sound, false, now))
        assertEquals(0.01, input.stats!!.gatedSeconds, 0.0)
        assertEquals(960L, input.stats.sentSamples)
        assertEquals(0L, input.stats.mutedSamples)
    }

    @Test fun micThresholdIsCheckedBeforeCapture() {
        for (threshold in listOf(-1, 32768)) {
            assertThrows(IllegalArgumentException::class.java) { MicInput(threshold, false) }
        }
        assertFalse(MicInput(0, false).prepare(quiet, false, now).muted)
        assertTrue(MicInput(32767, false).prepare(sound, false, now).muted)
    }

    @Test fun microphoneStatsAndFalseWakeIgnorePrerollAndEof() {
        val input = MicInput(500, true, 0.08, 1920)
        val first = input.prepare(sound, false, now)
        input.sent(first, false, 0)
        assertFalse(input.prepare(quiet, false, now + 400).muted)
        val muted = input.prepare(quiet, false, now + 401)
        assertTrue(muted.muted)
        input.sent(muted, false, 1920)
        assertFalse(input.noSpeech)
        input.sent(input.prepare(quiet, true, now + 441), true, 3840)
        assertTrue(input.noSpeech)
        assertEquals(1920L, input.stats!!.sentSamples)
        assertEquals(960L, input.stats.mutedSamples)
        assertEquals(1L, input.stats.belowThresholdFrames)
        assertEquals(0.5, input.stats.mutedFraction, 0.0)
    }

    @Test fun deviceOutputAndInputLatencyExtendHalfDuplexGateFlushAndDrain() = kotlinx.coroutines.runBlocking {
        var t = 1000L
        val latSink = object : VoicePcmSink {
            override val queueCapacityBytes = 3840
            override var queuedBytes = 0
            override var outputLatencyMs = 300L
            override fun write(pcm: ByteArray): Int {
                queuedBytes += pcm.size
                return queuedBytes
            }
            override fun flush() = queuedBytes.also { queuedBytes = 0 }
        }
        var inLat = 150L
        val pb = VoicePlayback(latSink, true, {}, inputLatency = { inLat }) { t }
        pb.audio(provider("p"), sound, true, "r")
        pb.play()
        // Frame duration 40ms + outputLatency 300ms + settle 200ms = 540ms; plus inputLatency 150ms = 690ms
        latSink.queuedBytes = 0
        t += 40
        pb.observe()
        // At t = 1040, finished = 1040 + 300 = 1340, playingUntil = 1540; gated until 1540 + 150 = 1690
        t = 1689
        assertTrue(pb.gated)
        t = 1690
        assertFalse(pb.gated)

        // flush() preserves outputLatency + settle for hardware-buffered audio
        pb.audio(provider("p2"), sound, true, "r2")
        pb.play()
        pb.flush()
        // lastMoved = 1690, playingUntil = 1690 + 300 + 200 = 2190, gated until 2190 + 150 = 2340
        t = 2339
        assertTrue(pb.gated)
        t = 2340
        assertFalse(pb.gated)

        // Clamping at MAX_DEVICE_LATENCY_MS (2000ms) and negative/throwing values
        latSink.outputLatencyMs = 99_999L
        inLat = -50L
        assertEquals(2_000L, safeDeviceLatencyMs { latSink.outputLatencyMs })
        assertEquals(0L, safeDeviceLatencyMs { inLat })
        assertEquals(0L, safeDeviceLatencyMs { error("boom") })
    }

    private var over = false
    private val holding = VoicePlayback(sink, true, { events.add(it) }, holdThroughReply = true, replyDone = { over }) { now }

    /** Plays one stretch of sound to its end, and past the settle time after it. */
    private fun sentence(on: VoicePlayback) {
        on.audio(provider("p"), sound, true, null)
        on.play()
        assertTrue(on.gated)
        sink.queuedBytes = 0
        now += 40
        on.observe()
        now += 201
    }

    @Test fun microphoneOpensBetweenSentencesUnlessItIsHeldThroughTheReply() {
        sentence(playback)
        assertFalse(playback.gated)
        sentence(holding)
        assertTrue(holding.gated)
        assertTrue(holding.speaking)
        sentence(holding)
        assertTrue(holding.gated)
        over = true
        assertFalse(holding.gated)
        assertFalse(holding.speaking)
    }

    @Test fun replyWhoseEndNeverComesHoldsTheMicrophoneThreeSeconds() {
        sentence(holding)
        val left = REPLY_QUIET_MS - 201
        now += left - 1
        assertTrue(holding.gated)
        now += 201
        assertFalse(holding.gated)
    }

    @Test fun wordsHoldTheMicrophoneUntilTheirSoundCanFollow() {
        over = true
        holding.words(VoiceCallEvent.TranscriptDelta(null, "hello"), "hello")
        assertTrue(holding.gated)
        now += REPLY_WORDS_MS - 1
        assertTrue(holding.gated)
        now += 1
        assertFalse(holding.gated)
    }

    @Test fun talkingOverTheReplyOrAServerHoldEndsIt() {
        sentence(holding)
        assertTrue(holding.gated)
        holding.interrupt()
        assertFalse(holding.gated)
        now += 1
        val next = VoicePlayback(sink, true, { events.add(it) }, holdThroughReply = true, replyDone = { false }) { now }
        sentence(next)
        next.hold(true)
        assertTrue(next.gated)
        next.hold(false)
        assertFalse(next.gated)
    }

    private fun finish(id: String) = playback.event(JSONObject().put("type", "response.done")
        .put("response", JSONObject().put("id", id)))
    private fun report() = playback.event(JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "earlier")
        .put("submission_message_id", "late"))
    private fun heard() = events.filterIsInstance<VoiceCallEvent.AudioChunk>().size

    @Test fun earlierWorkIsHeardOnceTheReplyIsFinishedAndNotBefore() {
        hear()
        confirm()
        create("a")
        playback.audio(provider("one"), sound, true, "a")
        report()
        playback.audio(provider("two"), sound, true, "a")
        assertEquals(1, heard())
        confirm()
        create("b")
        playback.audio(provider("three"), sound, true, "b")
        finish("b")
        report()
        playback.audio(provider("four"), sound, true, "c")
        assertEquals(3, heard())
    }

    @Test fun earlierWorkIsHeardAfterDroppedNoiseButNotAfterATapToStop() {
        hear()
        playback.event(JSONObject().put("type", "hatch.voice.input_suppressed").put("item_id", "i"))
        report()
        playback.audio(provider("one"), sound, true, "a")
        assertEquals(1, heard())
        playback.interrupt()
        report()
        playback.audio(provider("two"), sound, true, "a")
        assertEquals(1, heard())
    }

    @Test fun aFinishedReplyIsNotCutOffByTheNextOne() {
        hear()
        confirm()
        create("a")
        playback.audio(provider("one"), sound, true, "a")
        finish("a")
        playback.audio(provider("two"), sound, true, "b")
        assertEquals(2, heard())
        assertTrue(events.none { it is VoiceCallEvent.PlaybackFlushed })
    }

    @Test fun aReplyTooLongToHoldIsDroppedAndTheCallGoesOn() {
        hear()
        val second = ByteArray(48_000) { 2 }
        repeat(6) { playback.audio(provider("one"), second, true, "a") }
        confirm()
        assertEquals(0, heard())
        playback.audio(provider("two"), sound, true, "b")
        assertEquals(1, heard())
    }

    @Test fun theQueueTellsWhenItHasRoom() {
        assertTrue(playback.hasRoom(VoiceCall.MAX_AUDIO_BYTES))
        playback.audio(provider("p"), ByteArray(VoiceCall.MAX_PLAYBACK_BYTES - 1920) { 2 }, true, null)
        assertTrue(playback.hasRoom(1920))
        assertFalse(playback.hasRoom(1922))
        playback.play()
        assertTrue(playback.hasRoom(1922))
    }
}
