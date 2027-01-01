package io.github.muserooms.muse.protocol

import org.json.JSONObject

/**
 * Decides which reply may be heard once the caller has spoken, as the Linux client's ReplyGate. Two rules come from
 * the ESP32 SDK's: a finished reply plays to its end when the next one starts, and earlier work that reports back
 * after it, such as the result of a search, is heard.
 */
class ReplyGate {
    companion object {
        const val MAX_IDS = 128
        const val STALE = 0
        const val WAITING = 1
        const val PLAYING = 2
        const val CONTINUING = 3
        /** The reply is finished; what still arrives of it plays, and a new one does not cut it off. */
        const val TAIL = 4

        const val VERDICT_DROP = 0
        const val VERDICT_HOLD = 1
        const val VERDICT_PLAY = 2

        fun identifier(value: Any?): String? {
            val s = value as? String ?: return null
            if (s.isEmpty() || '\u0000' in s) return null
            return if (s.length <= 128 && Charsets.UTF_8.newEncoder().canEncode(s) &&
                s.encodeToByteArray().size <= 128) s else null
        }

        fun providerId(event: JSONObject): String? {
            if (event.opt("type") != "continuous_audio_video.delta") return null
            return identifier(event.opt("response_id"))
        }
    }

    val ids = LinkedHashMap<String, Int>()
    private val items = HashSet<String>()
    var fenced = false
        private set
    var item: String? = null
        private set
    var confirmed = false
        private set
    var blocked = false
        private set
    private var turnFresh = false
    private var lastSpoken: String? = null
    private var dropped = false
    // The current turn's own reply: the response.created after its turn_started.
    private var wantResponse = false
    private var turnResponse: String? = null
    private var turnResponseOpen = false
    private var replyPlayed = false
    private var flushPlaying = false
    private var flushWaiting = false
    var openResponse: String? = null
        private set
    private var wordsFenced = false
    var wordsIds = mutableListOf<String>()
        private set

    val waiting: Boolean
        get() = ids.values.any { it == WAITING }

    val playing: Boolean
        get() = ids.values.any { it == PLAYING || it == CONTINUING }

    val holding: Boolean
        get() = fenced && item != null && !blocked && !confirmed

    fun interrupt(newItem: String? = null) {
        fenced = true
        wordsFenced = true
        for (k in ids.keys.toList()) {
            ids[k] = STALE
        }
        item = newItem
        confirmed = false
        blocked = false
        turnFresh = false
        dropped = false
        wantResponse = false
        turnResponse = null
        turnResponseOpen = false
        replyPlayed = false
        openResponse = null
        flushPlaying = true
        flushWaiting = true
    }

    private fun replaceStates(targets: Set<Int>, replacement: Int) {
        for ((k, v) in ids.entries) {
            if (v in targets) ids[k] = replacement
        }
    }

    fun takeFlush(): Pair<Boolean, Boolean> {
        val res = flushPlaying to flushWaiting
        flushPlaying = false
        flushWaiting = false
        return res
    }

    fun onEvent(event: JSONObject) {
        when (val type = event.opt("type")) {
            "input_audio_buffer.speech_started" -> callerSpoke(identifier(event.opt("item_id")))
            "hatch.voice.turn_started" -> {
                val turn = identifier(event.opt("item_id"))
                if (turn != null && identifier(event.opt("submission_message_id")) != null) turnStarted(turn)
            }
            "hatch.voice.input_suppressed" ->
                if (item != null && identifier(event.opt("item_id")) == item) {
                    interrupt(null)
                    dropped = true
                }
            "response.created", "response.done", "response.completed" -> {
                val response = identifier(event.optJSONObject("response")?.opt("id"))
                if (type == "response.created") responseCreated(response) else responseEnded(response)
            }
        }
    }

    private fun callerSpoke(spoken: String?) {
        if (spoken != null) {
            if (spoken in items) return
            check(items.size < MAX_IDS) { "Too many caller input identities" }
            items.add(spoken)
        }
        lastSpoken = spoken
        interrupt(spoken)
    }

    private fun turnStarted(turn: String) {
        if (item == null && !dropped) return
        if (turn != item && turn == lastSpoken && !dropped) {
            // Back to the latest question, after earlier work: that work's reply stops, without a flush.
            replaceStates(setOf(PLAYING, CONTINUING), STALE)
            item = turn
        } else if (turn != item && turn != lastSpoken && (dropped || replyFinished)) {
            earlierWorkReports(turn)
            return
        }
        if (turn == item) confirmTurn() else if (item != null) blockTurn()
    }

    /** What already plays without a turn of its own was its reply. */
    private fun earlierWorkReports(turn: String) {
        val early = playing
        replaceStates(setOf(CONTINUING), PLAYING)
        item = turn
        confirmed = true
        dropped = false
        turnFresh = !early
        awaitResponse(early)
    }

    /** The turn is the caller's question: what waited for it plays. */
    private fun confirmTurn() {
        val hadReply = waiting || playing
        replaceStates(setOf(WAITING, CONTINUING), PLAYING)
        confirmed = true
        blocked = false
        turnFresh = !hadReply
        awaitResponse(playing)
    }

    /** The turn is not the caller's question: nothing of it plays. */
    private fun blockTurn() {
        flushWaiting = flushWaiting || waiting
        flushPlaying = flushPlaying || ids.values.any { it == CONTINUING }
        replaceStates(setOf(WAITING, CONTINUING), STALE)
        blocked = true
        turnFresh = false
    }

    private fun responseCreated(response: String?) {
        wordsFenced = false
        wordsIds = mutableListOf()
        if (response == null) return
        openResponse = response
        if (wantResponse) {
            wantResponse = false
            turnResponse = response
            turnResponseOpen = true
        }
    }

    private fun responseEnded(response: String?) {
        if (response == null) return
        if (response == openResponse) openResponse = null
        if (turnResponseOpen && response == turnResponse) {
            turnResponseOpen = false
            replaceStates(setOf(PLAYING, CONTINUING), TAIL)
        }
    }

    /** The current question is answered in full, so that earlier work cannot be mistaken for its reply. */
    private val replyFinished get() =
        confirmed && !blocked && turnResponse != null && !turnResponseOpen && replyPlayed && !waiting

    private fun awaitResponse(played: Boolean) {
        replyPlayed = played
        turnResponse = null
        turnResponseOpen = false
        wantResponse = true
    }

    /** What waits outgrew its buffer: it is dropped, and the call goes on. */
    fun overflow() {
        flushWaiting = flushWaiting || waiting
        replaceStates(setOf(WAITING), STALE)
    }

    fun wordsVerdict(): Int {
        if (wordsFenced) return VERDICT_DROP
        if (wordsIds.isNotEmpty()) {
            val states = wordsIds.mapNotNull { ids[it] }.toSet()
            if (PLAYING in states || CONTINUING in states || TAIL in states) return VERDICT_PLAY
            return if (WAITING in states) VERDICT_HOLD else VERDICT_DROP
        }
        if (fenced && (item == null || blocked)) return VERDICT_DROP
        return if (holding) VERDICT_HOLD else VERDICT_PLAY
    }

    fun audioVerdict(event: JSONObject): Int {
        val response = providerId(event) ?: return if (fenced) VERDICT_DROP else VERDICT_PLAY
        val known = ids[response]
        if (known == PLAYING || known == CONTINUING) replyPlayed = true
        return verdict(known ?: admit(response))
    }

    private fun verdict(state: Int): Int = when (state) {
        WAITING -> VERDICT_HOLD
        STALE -> VERDICT_DROP
        else -> VERDICT_PLAY
    }

    /** The first sound of [response]: its state from here on. */
    private fun admit(response: String): Int {
        check(ids.size < MAX_IDS) { "Too many provider response identities" }
        val state = when {
            !fenced -> PLAYING
            item == null || blocked -> STALE
            confirmed -> {
                flushPlaying = flushPlaying || playing
                replaceStates(setOf(PLAYING, CONTINUING, TAIL), STALE)
                replyPlayed = true
                (if (turnFresh) PLAYING else CONTINUING).also { turnFresh = false }
            }
            else -> {
                flushWaiting = flushWaiting || waiting
                replaceStates(setOf(WAITING), STALE)
                WAITING
            }
        }
        ids[response] = state
        wordsIds.add(response)
        return state
    }
}
