package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The context banner rule and token labels (DG6 section 28, Figma F21; todo #129). */
class ContextFormatTest {

    @Test
    fun `the banner shows at 85 percent and clears below 80`() {
        assertTrue(contextPressureOn(current = false, percent = 85))
        assertFalse(contextPressureOn(current = true, percent = 79))
    }

    @Test
    fun `between 80 and 85 the banner keeps its state`() {
        assertFalse(contextPressureOn(current = false, percent = 82))
        assertTrue(contextPressureOn(current = true, percent = 82))
    }

    @Test
    fun `unknown usage shows no warning`() {
        assertFalse(contextPressureOn(current = true, percent = null))
    }

    @Test
    fun `token counts read in units`() {
        assertEquals("950", formatTokens(950))
        assertEquals("12.3k", formatTokens(12_345))
        assertEquals("2.5M", formatTokens(2_500_000))
    }
}
