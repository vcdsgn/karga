package com.karga.android.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BL-21: the server names the row of a turn's reply as the reply ends (`message.complete`'s `persisted_turn`), live. */
class ReplyRowTest {

    @Test
    fun `the end names the reply's row on the phone's own turn, and the turn is complete`() {
        val turn = TypedChatTurn("count", "One two three", status = TypedChatTurn.Status.Sending, madeHere = true)
        val after = TypedChatState(turns = listOf(turn)).apply(TypedChatUpdate.ReplyRow(41L)).apply(TypedChatUpdate.Complete)
        assertEquals(41L, after.turns.single().replyRow)
        assertEquals(TypedChatTurn.Status.Complete, after.turns.single().status)
    }

    @Test
    fun `a complete that names no row leaves the turn without one`() {
        val turn = TypedChatTurn("count", "One two three", status = TypedChatTurn.Status.Sending, madeHere = true)
        assertNull(TypedChatState(turns = listOf(turn)).apply(TypedChatUpdate.Complete).turns.single().replyRow)
    }

    @Test
    fun `and on another device's turn, the one that runs`() {
        val own = TypedChatTurn("count", "", status = TypedChatTurn.Status.Sending, madeHere = true)
        val foreign = TypedChatTurn("from the Mac", "Working", status = TypedChatTurn.Status.Sending, turnId = "t7")
        val state = TypedChatState(turns = listOf(own, foreign), runningTurnId = "t7")
        val after = state.apply(TypedChatUpdate.ReplyRow(52L)).apply(TypedChatUpdate.Complete)
        assertEquals("the running turn's", 52L, after.turns[1].replyRow)
        assertEquals(TypedChatTurn.Status.Complete, after.turns[1].status)
        assertNull("the phone's own, waiting behind it, is not ended", after.turns[0].replyRow)
        assertEquals(TypedChatTurn.Status.Sending, after.turns[0].status)
    }

    @Test
    fun `a row named while nothing runs is nothing's`() {
        val done = TypedChatTurn("count", "One two three", status = TypedChatTurn.Status.Complete)
        assertEquals(TypedChatState(turns = listOf(done)), TypedChatState(turns = listOf(done)).apply(TypedChatUpdate.ReplyRow(41L)))
    }
}
