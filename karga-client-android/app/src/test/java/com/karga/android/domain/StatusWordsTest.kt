package com.karga.android.domain

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class StatusWordsTest {

    @Test
    fun `every CLI thinking verb maps to a capitalised live word`() {
        for (verb in StatusWords.VERBS) {
            assertEquals(verb.replaceFirstChar { it.uppercase() } + "...", StatusWords.fromStatusText("(◔_◔) $verb... (1.2s)"))
        }
        assertEquals(15, StatusWords.VERBS.size)
    }

    @Test
    fun `the face, case, timing and surrounding text do not matter`() {
        assertEquals("Pondering...", StatusWords.fromStatusText("(｡•́︿•̀｡) pondering..."))
        assertEquals("Reflecting...", StatusWords.fromStatusText("◜ REFLECTING... (3.4s)"))
        assertEquals("Formulating...", StatusWords.fromStatusText("formulating"))
        assertEquals("the latest verb wins", "Processing...", StatusWords.fromStatusText("pondering... then processing..."))
    }

    @Test
    fun `text without a verb gives nothing, and a verb inside a longer word does not count`() {
        assertNull(StatusWords.fromStatusText("⏳ still waiting for the model (12s)"))
        assertNull(StatusWords.fromStatusText(""))
        assertNull(StatusWords.fromStatusText("preprocessing the unreasoning"))
    }

    @Test
    fun `the verb list matches hermes-agent display_py when the source is on this machine`() {
        val file = File(System.getProperty("user.home"), ".hermes/hermes-agent/agent/display.py")
        assumeTrue("hermes-agent source not present", file.exists())
        val text = file.readText()
        val block = Regex("THINKING_VERBS = \\[([^\\]]+)]").find(text)!!.groupValues[1]
        val source = Regex("\"([a-z]+)\"").findAll(block).map { it.groupValues[1] }.toList()
        assertEquals("the app's verbs drifted from the CLI's THINKING_VERBS", source, StatusWords.VERBS)
        assertTrue(source.isNotEmpty())
    }
}
