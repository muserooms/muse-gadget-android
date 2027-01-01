package io.github.muserooms.muse.protocol

/**
 * One timer per call. Only the watchdog publishes countdown changes. The wait is [firstMs]
 * before the first words, [talkMs] after speech or a reply, and [questionMs] after a question,
 * until the next reply: a sound at the microphone does not shorten the time to answer.
 */
class CallSilenceTimer(
    private val firstMs: Long = 7_000L,
    private val talkMs: Long = 15_000L,
    private val questionMs: Long = 30_000L,
    private val onCountdown: (Int) -> Unit,
) {
    private var timeoutMs = firstMs
    private var waitingFirst = true
    private var asked = false
    private var sinceMs: Long? = null
    private var displayed = 0

    @Synchronized
    fun speech() {
        waitingFirst = false
        timeoutMs = if (asked) questionMs else talkMs
        sinceMs = null
    }

    /**
     * Sound that may be the start of speech: the call does not end within the next [SOUND_MS], but the countdown goes on
     * unless [speech] follows.
     */
    @Synchronized
    internal fun sound(nowMs: Long = System.nanoTime() / 1_000_000) {
        val since = sinceMs ?: return
        sinceMs = maxOf(since, nowMs + minOf(SOUND_MS, timeoutMs) - timeoutMs)
    }

    @Synchronized
    fun reply(text: String) {
        val end = text.trimEnd { it.isWhitespace() || it in "。.!！…」』）”" }
        waitingFirst = false
        asked = end.endsWith('?') || end.endsWith('？') || end.endsWith("ですか") ||
            end.endsWith("ますか") || end.endsWith("しょうか")
        timeoutMs = if (asked) questionMs else talkMs
        sinceMs = null
    }

    @Synchronized
    fun expired(busy: Boolean, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        if (busy) {
            sinceMs = null
            if (waitingFirst) { waitingFirst = false; timeoutMs = talkMs }
        } else if (sinceMs == null) {
            sinceMs = nowMs
        }
        val remaining = timeoutMs - (nowMs - (sinceMs ?: nowMs))
        val seconds = if (remaining in 1..5_000L) ((remaining + 999) / 1000).toInt() else 0
        if (seconds != displayed && remaining > 0) {
            displayed = seconds
            onCountdown(seconds)
        }
        return remaining <= 0
    }

    private companion object { const val SOUND_MS = 3_000L }
}
