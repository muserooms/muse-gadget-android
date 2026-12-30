package io.github.muserooms.muse.protocol

import org.json.JSONObject

/**
 * The questions Muse is working on, and whether the latest has its reply. The server does not settle every turn by
 * name, so turns are counted as the ESP32 SDK's call core does: a settlement with nothing pending settles them all,
 * and speech that the server dropped gets no reply. The Linux client keeps those open, and with them the call.
 */
internal class VoiceTurns(private val emit: (VoiceCallEvent) -> Unit) {
    private val active = linkedMapOf<String, String>()
    private val settled = mutableMapOf<String, String>()
    private val dropped = ArrayDeque<String>()
    private var awaitingCaller = false
    private var awaitingReply = false
    private var keptReply = false
    private var replyItem: String? = null
    private var replyResponse: String? = null
    private var openResponse: String? = null
    private var unmarked = false
    var latestResponseId: String? = null
        private set
    var working = false
        private set
    val busy get() = active.isNotEmpty()
    /** Muse has finished answering: no response is open, and the caller's last turn has its reply or gets none. */
    val replyDone get() = !awaitingReply && openResponse == null

    /** Returns true only for fresh activity, never for replays or unidentified settlements. */
    fun turn(event: JSONObject): Boolean {
        val changed = if (event.getString("type") == "hatch.voice.turn_started") start(event) else settle(event)
        showWorking()
        return changed
    }

    /** The server dropped what the caller said on [item]: nothing answers it, not even when its turn starts later. */
    fun suppressed(item: String?) {
        if (item == null || item in settled.values) return
        val turn = active.keys.firstOrNull { active[it] == item }
        if (turn != null) {
            retire(listOf(turn))
            if (item == replyItem) awaitingReply = false
        } else if (item !in dropped) {
            if (dropped.size == MAX_DROPPED) dropped.removeFirst()
            dropped.addLast(item)
        }
        showWorking()
    }

    private fun showWorking() {
        val current = !awaitingCaller && busy
        if (working != current) {
            working = current
            emit(VoiceCallEvent.WorkingChanged(current))
        }
    }

    private fun start(event: JSONObject): Boolean {
        val id = requireNotNull(ReplyGate.identifier(event.opt("submission_message_id"))) { "Invalid voice turn identity" }
        val item = requireNotNull(ReplyGate.identifier(event.opt("item_id"))) { "Invalid voice turn identity" }
        val previous = active[id] ?: settled[id]
        if (previous != null) {
            require(previous == item) { "Conflicting voice turn identity" }
            return false
        }
        if (dropped.remove(item)) {
            settled[id] = item
            return false
        }
        require(active.size < 64) { "Too many active voice turns" }
        awaitingCaller = false
        // A turn for an earlier item reports back about it: not a new question.
        if (item != replyItem && item !in active.values && item !in settled.values) {
            awaitingReply = true
            keptReply = false
            replyItem = item
            replyResponse = if (unmarked) openResponse else null
        }
        active[id] = item
        return true
    }

    private fun settle(event: JSONObject): Boolean {
        val id = ReplyGate.identifier(event.opt("response_message_id"))
        if (id != null && id in settled) return false
        val item = active[id]
        if (item != null) {
            retire(active.keys.takeWhile { it != id }.filter { active[it] == item } + id!!)
            if (awaitingReply && item == replyItem) {
                awaitingReply = false
                if (openResponse == replyResponse) openResponse = null
            }
        }
        return settleAll(event.opt("async_handoffs_pending")) || item != null
    }

    private fun settleAll(pending: Any?): Boolean {
        if (pending !is Int && pending !is Long) return false
        val count = (pending as Number).toLong()
        if (count < 0) return false
        awaitingCaller = count > 0
        if (count > 0 || !busy) return false
        // An interrupted reply's settlement can come after the next question. That one stays open, but only once.
        val keep = awaitingReply && !keptReply
        retire(active.keys.filter { !keep || active[it] != replyItem })
        if (keep) keptReply = true else awaitingReply = false
        return !busy
    }

    private fun retire(turns: List<String>) {
        require(settled.size + turns.size <= 1024) { "Too many settled voice turns" }
        for (turn in turns) settled[turn] = active.remove(turn)!!
    }

    fun response(kind: String, response: JSONObject?) {
        val id = ReplyGate.identifier(response?.opt("id"))
        if (kind == "response.created") {
            latestResponseId = id
            val submission = ReplyGate.identifier(response?.opt("submission_message_id"))
            openResponse = id
            unmarked = submission == null
            if (awaitingReply && id != null && (submission == null || active[submission] == replyItem)) replyResponse = id
            emit(VoiceCallEvent.ResponseStarted(id))
        } else {
            if (id != null) {
                if (id == openResponse) openResponse = null
                if (id == replyResponse) awaitingReply = false
            }
            emit(VoiceCallEvent.ResponseDone(id, response?.opt("status") as? String))
        }
    }
}

private const val MAX_DROPPED = 16
