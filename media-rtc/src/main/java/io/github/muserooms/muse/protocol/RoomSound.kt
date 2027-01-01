package io.github.muserooms.muse.protocol

/**
 * Whether sound at the microphone is long enough for speech, for the silence timer of a video call: the server does not
 * tell there what it takes for speech. A knock or a cough is not; words with short pauses between them are.
 */
internal class RoomSound {
    private var heardMs = 0L
    private var lastMs: Long? = null

    /** [frameMs] of sound at [nowMs]; true once there was enough of it. */
    fun speech(nowMs: Long, frameMs: Long): Boolean {
        if (lastMs?.let { nowMs - it > PAUSE_MS } != false) heardMs = 0
        lastMs = nowMs
        heardMs += frameMs
        return heardMs >= SPEECH_MS
    }

    private companion object {
        /** Counted after the 80 ms of [SpeechActivity]. */
        const val SPEECH_MS = 220L
        const val PAUSE_MS = 600L
    }
}
