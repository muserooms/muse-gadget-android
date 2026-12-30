package io.github.muserooms.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceTurnsTest {
    private val events = mutableListOf<VoiceCallEvent>()
    private val turns = VoiceTurns { events.add(it) }

    private fun start(id: String, item: String = id) = turns.turn(JSONObject().put("type", "hatch.voice.turn_started")
        .put("submission_message_id", id).put("item_id", item))

    private fun settle(id: String?, pending: Any? = null) = turns.turn(JSONObject().put("type", "hatch.voice.turn_settled")
        .put("response_message_id", id).put("async_handoffs_pending", pending))

    @Test fun aliasesSettleInOrderWithoutRemovingNewerWork() {
        assertTrue(start("a", "first"))
        assertTrue(start("b", "second"))
        assertTrue(start("alias", "first"))
        assertFalse(start("alias", "first"))
        assertTrue(settle("a", 0))
        assertFalse(settle("a", 0))
        assertTrue(turns.working)
        // Nothing was pending, so "alias" is over too. "b" has no reply yet and stays.
        assertFalse(settle("alias", 0))
        assertTrue(turns.working)
        assertTrue(turns.busy)
        assertFalse(start("a", "first"))
        assertThrows(IllegalArgumentException::class.java) { start("a", "second") }
        assertTrue(settle("b"))
        assertFalse(turns.busy)
        assertEquals(listOf(VoiceCallEvent.WorkingChanged(true), VoiceCallEvent.WorkingChanged(false)), events)
    }

    @Test fun approvalPausesIndicatorButUnidentifiedSettlementNeverRetiresTheActiveTurn() {
        start("a")
        for (bad in listOf(false, -1, "1", 1.5)) {
            assertFalse(settle(null, bad))
            assertTrue(turns.working)
        }
        assertFalse(settle(null, 1))
        assertFalse(turns.working)
        start("b")
        turns.response("response.created", JSONObject().put("id", "r").put("submission_message_id", "a"))
        turns.response("response.done", JSONObject().put("id", "r"))
        assertFalse(settle(null, 0))
        assertTrue(turns.working)
        turns.response("response.created", JSONObject().put("id", "r2"))
        turns.response("response.done", JSONObject().put("id", "r2"))
        assertTrue(settle(null, 0))
        assertFalse(turns.working)
        // Nothing is open any more, so the call can end on silence.
        assertFalse(turns.busy)
        assertFalse(settle("b"))
        assertFalse(settle("a"))
    }

    @Test fun boundariesIncludeReplaysAtCapacityAndUtf8IdentityLimits() {
        assertEquals("日".repeat(42), ReplyGate.identifier("日".repeat(42)))
        for (bad in listOf("\u0000", "", "\uD800", "日".repeat(43))) {
            assertThrows(IllegalArgumentException::class.java) { start(bad) }
        }
        repeat(64) { start("t$it") }
        assertFalse(start("t0"))
        assertThrows(IllegalArgumentException::class.java) { start("t64") }
        repeat(64) { settle("t$it") }
        for (i in 64 until 1024) {
            start("t$i")
            assertTrue(settle("t$i"))
        }
        assertFalse(start("t1023"))
        start("t1024")
        assertThrows(IllegalArgumentException::class.java) { settle("t1024") }
    }

    private fun create(id: String, turn: String? = null) =
        turns.response("response.created", JSONObject().put("id", id).put("submission_message_id", turn))
    private fun finish(id: String) = turns.response("response.done", JSONObject().put("id", id))

    @Test fun replyIsOverWithItsOwnResponseNotAnOlderOne() {
        assertTrue(turns.replyDone)
        start("t", "i")
        create("old", "t")
        start("u", "j")
        finish("old")
        assertFalse(turns.replyDone)
        create("new", "u")
        assertFalse(turns.replyDone)
        finish("new")
        assertTrue(turns.replyDone)
    }

    @Test fun turnSettledWithoutAResponseDoneEndsItsReply() {
        start("t", "i")
        create("r", "t")
        settle("t")
        assertTrue(turns.replyDone)
    }

    @Test fun droppedSpeechLeavesNothingOpenEvenWhenItsTurnStartsLater() {
        start("t", "i")
        turns.suppressed("i")
        assertFalse(turns.busy)
        assertFalse(turns.working)
        assertTrue(turns.replyDone)
        turns.suppressed("j")
        assertFalse(start("u", "j"))
        assertFalse(turns.busy)
        assertTrue(start("v", "k"))
        turns.suppressed(null)
        assertTrue(turns.busy)
    }

}
