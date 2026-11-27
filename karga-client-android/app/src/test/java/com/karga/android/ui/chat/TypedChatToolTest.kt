package com.karga.android.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reasoning and tool events shape the turn's rows (F06.04, F10.01-F10.03) through the same reducer as the reply. */
class TypedChatToolTest {

    private fun busy() = TypedChatState(turns = listOf(TypedChatTurn(prompt = "check the disk", status = TypedChatTurn.Status.Sending)))

    private val df = ToolCall(kind = ToolCall.Kind.Terminal, title = "Shell", target = "df -h /var/backups", running = true, id = "t1")

    @Test
    fun `reasoning streams as Thinking and is timed when the reply starts`() {
        val state = busy()
            .apply(TypedChatUpdate.ReasoningDelta("The job log "))
            .apply(TypedChatUpdate.ReasoningDelta("ends with a full disk."))
            .apply(TypedChatUpdate.ReasoningFinished(6))
            .apply(TypedChatUpdate.Delta("Disk is full."))
        val reasoning = state.turns.last().reasoning
        assertEquals("Thought for 6s", reasoning?.label)
        assertEquals("The job log ends with a full disk.", reasoning?.detail)
        assertEquals("Disk is full.", state.turns.last().reply)
    }

    @Test
    fun `a tool row runs, then settles and opens only when it has output`() {
        val running = busy().apply(TypedChatUpdate.ToolStarted(df))
        assertEquals(listOf(df), running.turns.last().tools)
        assertTrue(running.turns.last().tools.single().running)

        val withOutput = running.apply(TypedChatUpdate.ToolFinished("t1", "1.2G free"))
        val settled = withOutput.turns.last().tools.single()
        assertFalse(settled.running)
        assertTrue(settled.opensDetail)
        assertEquals("1.2G free", settled.detail?.output)
        assertEquals("df -h /var/backups", settled.detail?.input)

        val silent = running.apply(TypedChatUpdate.ToolFinished("t1", null)).turns.last().tools.single()
        assertFalse(silent.running)
        assertFalse(silent.opensDetail)
    }

    @Test
    fun `a finish for a call the turn does not own changes nothing`() {
        val state = busy().apply(TypedChatUpdate.ToolStarted(df))
        assertEquals(state.turns.last().tools, state.apply(TypedChatUpdate.ToolFinished("other", "x")).turns.last().tools)
    }

    @Test
    fun `reasoning and tool events after the turn has ended are ignored`() {
        val ended = busy().apply(TypedChatUpdate.Complete)
        val after = ended.apply(TypedChatUpdate.ToolStarted(df)).apply(TypedChatUpdate.ReasoningDelta("late"))
        assertEquals(emptyList<ToolCall>(), after.turns.last().tools)
        assertEquals(null, after.turns.last().reasoning)
    }
}
