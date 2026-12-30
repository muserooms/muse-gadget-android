package io.github.muserooms.muse.protocol

/**
 * Whether the caller goes on speaking, for the silence timer of a voice call. Only what Muse took for speech counts:
 * sound in the room alone must not keep a call open. While Muse hears speech, sound at the microphone shows that it
 * goes on, because Muse tells only where it begins and ends.
 */
internal class CallerSpeech {
    private val activity = SpeechActivity()
    @Volatile private var heard = false

    /** An event of the call, by its type. */
    fun event(kind: String) {
        when (kind) {
            "input_audio_buffer.speech_started" -> heard = true
            "input_audio_buffer.speech_stopped", "hatch.voice.turn_started", "hatch.voice.input_suppressed",
            "conversation.item.input_audio_transcription.completed", "response.created" -> heard = false
        }
    }

    /** One microphone frame; true while the caller goes on. */
    fun goesOn(rms: Int, samples24k: Int): Boolean = activity.update(rms, samples24k) && heard

    /** The microphone is held. */
    fun reset() = activity.reset()
}
