package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** V 17 Oct: /reasoning showed only text in the app — Telegram shows buttons. */
class ChoicePickerTest {

    // the app's live answer to a bare /reasoning (transcribed from V's screenshot, 17 Oct)
    private val reasoning = """
        Reasoning effort:  xhigh
        Reasoning display: off (clamped to 10 lines)
        Usage: /reasoning <none|minimal|low|medium|high|xhigh|max|ultra|show|hide|full|clamp> [--global]
    """.trimIndent()

    @Test
    fun `bare reasoning becomes a picker over Hermes's own options`() {
        val p = ChoicePicker.from("/reasoning", reasoning)
        assertNotNull(p)
        p!!
        assertEquals("/reasoning", p.command)
        assertEquals(
            listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "show", "hide", "full", "clamp"),
            p.choices.map { it.value },
        )
        assertEquals("the status line marks the current level", listOf("xhigh"), p.choices.filter { it.current }.map { it.value })
        assertEquals("none — disable reasoning", p.choices.first().label)
        assertTrue("the usage line becomes the buttons, not text", "Usage" !in p.header)
        assertTrue(p.header.startsWith("Reasoning effort:"))
    }

    @Test
    fun `a command with an argument never opens a picker`() {
        assertNull(ChoicePicker.from("/reasoning high", reasoning))
    }

    @Test
    fun `free-form usage is not a picker`() {
        assertNull(ChoicePicker.from("/title", "Usage: /title <name>"))
        assertNull("a placeholder slot is free-form", ChoicePicker.from("/personality", "Usage: /personality <name|none>"))
    }

    @Test
    fun `usage for another command is ignored`() {
        assertNull(ChoicePicker.from("/fast", reasoning))
    }

    @Test
    fun `plain output without usage stays text`() {
        assertNull(ChoicePicker.from("/status", "Session: abc\nModel: glm-5.3"))
    }
}
