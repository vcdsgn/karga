package com.karga.android.ui.karga.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the slash palette is offered (Figma F20.01, F20.02). */
class SlashTokenTest {

    @Test
    fun `a draft that is one slash token offers the palette, the bare slash included`() {
        assertTrue(isSlashToken("/"))
        assertTrue(isSlashToken("/he"))
        assertTrue(isSlashToken("/help"))
    }

    @Test
    fun `a sentence, an empty draft or a command with its argument does not`() {
        assertFalse(isSlashToken("hello"))
        assertFalse(isSlashToken("/help me"))
        assertFalse(isSlashToken(""))
    }
}
