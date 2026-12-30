package com.karga.android.ui.karga.chat

import com.karga.android.R
import com.karga.android.ui.chat.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Each kind of work a bot does has a glyph of its own, and a tool the app has not heard of still reads as words. */
class KargaToolLookTest {
    @Test
    fun `the tools a chat shows most are told apart by their glyph`() {
        val names = listOf(
            "terminal", "execute_code", "read_file", "patch", "list_files", "search_files", "web_search", "web_extract",
            "browser_navigate", "vision_analyze", "image_generate", "memory", "skill_view", "todo_list", "cronjob_manage",
            "clarify", "delegate_task", "text_to_speech", "process_manage", "computer_use", "mcp_notes_find", "never_heard_of",
        )
        assertEquals("one glyph each", names.size, names.map { toolLookOf(it).icon }.toSet().size)
    }

    @Test
    fun `an unknown tool keeps its family's glyph and is named in words`() {
        assertEquals(R.drawable.karga_tool_browser, toolLookOf("browser_scroll").icon)
        assertEquals(R.drawable.karga_tool_terminal, toolLookOf("remote_shell").icon)
        assertEquals("Used never heard of", toolLookOf("never_heard_of").done)
    }

    @Test
    fun `a call with no tool name keeps the title it was given`() {
        val run = toolLookOf(ToolCall(ToolCall.Kind.Terminal, "Run", "df -h", running = false))
        assertEquals("Run", run.done)
        assertNotEquals(run.icon, toolLookOf(ToolCall(ToolCall.Kind.File, "Read", "notes.txt", running = false)).icon)
    }
}
