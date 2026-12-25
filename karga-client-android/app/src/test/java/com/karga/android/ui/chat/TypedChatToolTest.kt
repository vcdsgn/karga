package com.karga.android.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reasoning and tool events shape the turn's rows (F06.04, F10.01-F10.03) through the same reducer as the reply. */
class TypedChatToolTest {

    private fun busy() = TypedChatState(turns = listOf(TypedChatTurn(prompt = "check the disk", status = TypedChatTurn.Status.Sending)))

    private val df = ToolCall(kind = ToolCall.Kind.Terminal, title = "Shell", target = "df -h /var/backups", running = true, id = "t1")

    /** The detail a complete brings (BL-22): the call's input and what came back. */
    private fun detail(output: String?) = ToolDetail(heading = "Shell", subtitle = "", inputLanguage = "shell", input = "df -h /var/backups", output = output)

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
    fun `a tool row runs, then settles and opens with what its complete brought`() {
        val running = busy().apply(TypedChatUpdate.ToolStarted(df))
        assertEquals(listOf(df), running.turns.last().tools)
        assertTrue(running.turns.last().tools.single().running)

        val withOutput = running.apply(TypedChatUpdate.ToolFinished("t1", detail("1.2G free")))
        val settled = withOutput.turns.last().tools.single()
        assertFalse(settled.running)
        assertTrue(settled.opensDetail)
        assertEquals("1.2G free", settled.detail?.output)
        assertEquals("df -h /var/backups", settled.detail?.input)

        // BL-22: a complete that brings no detail leaves what the row has: a row made without one opens nothing
        val silent = running.apply(TypedChatUpdate.ToolFinished("t1", null)).turns.last().tools.single()
        assertFalse(silent.running)
        assertFalse(silent.opensDetail)
    }

    @Test
    fun `BL-22, a row that started with its input opens with it once it is stopped, and keeps it when its complete says nothing of the input`() {
        val started = df.copy(detail = detail(null))
        val s = busy().apply(TypedChatUpdate.ToolStarted(started))
        assertFalse("running: no tap", s.turns.last().tools.single().opensDetail)
        val stopped = s.streamEnded().turns.last().tools.single()
        assertTrue(stopped.stopped)
        assertTrue("stopped: it opens with its input", stopped.opensDetail)
        assertEquals(null, stopped.detail?.output)
        val finished = s.apply(TypedChatUpdate.ToolFinished("t1", detail("ok").copy(input = "", heading = "other"))).turns.last().tools.single()
        assertEquals("the input its start brought", "df -h /var/backups", finished.detail?.input)
        assertEquals("ok", finished.detail?.output)
        assertEquals("under the row's own title", "Shell", finished.detail?.heading)
    }

    @Test
    fun `a finish for a call the turn does not own changes nothing`() {
        val state = busy().apply(TypedChatUpdate.ToolStarted(df))
        assertEquals(state.turns.last().tools, state.apply(TypedChatUpdate.ToolFinished("other", detail("x"))).turns.last().tools)
    }

    @Test
    fun `reasoning and tool events after the turn has ended are ignored`() {
        val ended = busy().apply(TypedChatUpdate.Complete)
        val after = ended.apply(TypedChatUpdate.ToolStarted(df)).apply(TypedChatUpdate.ReasoningDelta("late"))
        assertEquals(emptyList<ToolCall>(), after.turns.last().tools)
        assertEquals(null, after.turns.last().reasoning)
    }
}
