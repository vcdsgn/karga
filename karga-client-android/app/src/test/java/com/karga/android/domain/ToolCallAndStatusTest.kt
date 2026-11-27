package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolCallAndStatusTest {

    @Test
    fun `a terminal tool becomes the 💻 terminal Shell card with its command`() {
        val t = ToolCall.fromStart("t1", "terminal", preview = "cd /tmp/work && ls", argsText = null, args = null)
        assertEquals("💻", t.emoji)
        assertEquals("terminal", t.name)
        assertEquals("Shell", t.title)
        assertEquals("cd /tmp/work && ls", t.command)
        assertEquals(false, t.done)
    }

    @Test
    fun `the gateway label wins over the name-derived emoji and title`() {
        val t = ToolCall.fromStart("t2", "mcp_call", null, null, null, labelEmoji = "🗂️", labelApp = "Drive")
        assertEquals("🗂️", t.emoji)
        assertEquals("Drive", t.title)
    }

    @Test
    fun `the command falls back preview then args text then command arg then first arg`() {
        assertEquals("p", ToolCall.commandOf("p", "a", mapOf("command" to "c")))
        assertEquals("a", ToolCall.commandOf(" ", "a", mapOf("command" to "c")))
        assertEquals("c", ToolCall.commandOf(null, null, mapOf("x" to "1", "command" to "c")))
        assertEquals("1", ToolCall.commandOf(null, null, mapOf("x" to "1")))
        assertEquals("", ToolCall.commandOf(null, null, null))
    }

    @Test
    fun `unknown tools get a readable title and a generic emoji`() {
        val t = ToolCall.fromStart("t3", "read_file", "x.kt", null, null)
        assertEquals("📄", t.emoji)
        assertEquals("Read file", t.title)
        assertEquals("🔧", ToolCall.defaultEmoji("frobnicate"))
    }

    private fun turn(text: String = "", streaming: Boolean = true, tools: List<ToolCall> = emptyList()) =
        ChatMessage("m", MessageRole.ASSISTANT, text, streaming = streaming, tools = tools)

    @Test
    fun `status word - Thinking before any output, Processing while a tool runs, Formulating while writing`() {
        assertEquals(AgentStatus.THINKING, AgentStatus.word(turn()))
        val running = ToolCall("t", "terminal", "💻", "Shell", "ls")
        assertEquals(AgentStatus.PROCESSING, AgentStatus.word(turn(tools = listOf(running))))
        assertEquals(AgentStatus.PROCESSING, AgentStatus.word(turn(text = "partial", tools = listOf(running))))
        assertEquals(AgentStatus.FORMULATING, AgentStatus.word(turn(text = "partial", tools = listOf(running.copy(done = true)))))
        assertEquals(AgentStatus.FORMULATING, AgentStatus.word(turn(text = "writing…")))
        assertEquals(AgentStatus.THINKING, AgentStatus.word(turn(tools = listOf(running.copy(done = true)))))
    }

    @Test
    fun `no loader once the turn is complete, and never on user or system rows`() {
        assertNull(AgentStatus.word(turn(text = "done", streaming = false)))
        assertNull(AgentStatus.word(ChatMessage("u", MessageRole.USER, "hi", streaming = true)))
        assertNull(AgentStatus.word(ChatMessage("s", MessageRole.SYSTEM, "x", streaming = true)))
    }
}
