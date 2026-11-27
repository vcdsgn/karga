package com.karga.android.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Render-model decisions: caret placement + mono-table width math. */
class MessagePartsRenderTest {

    @Test
    fun `caret targets the last part`() {
        val parts = listOf(MessagePart.Paragraph("a"), MessagePart.CodeBlock(null, "x"))
        assertEquals(1, MessagePartsRender.caretTarget(parts))
        assertEquals(-1, MessagePartsRender.caretTarget(emptyList()))
    }

    @Test
    fun `column widths are the widest cell clamped`() {
        val header = listOf("id", "description", "x")
        val rows = listOf(
            listOf("1", "short", ""),
            listOf("22", "a very long cell value indeed", "z"),
        )
        val widths = MessagePartsRender.tableColumnCharWidths(header, rows)
        // id: max(2, 1, 2) = 2 -> floor 3
        // description: 28 chars -> capped at 28
        // x: max(1, 0, 1) -> floor 3
        assertArrayEquals(intArrayOf(3, 28, 3), widths)
    }

    @Test
    fun `custom clamps are honored`() {
        val widths = MessagePartsRender.tableColumnCharWidths(
            listOf("aaaaaaaaaa"),
            emptyList(),
            minChars = 2,
            maxChars = 5,
        )
        assertArrayEquals(intArrayOf(5), widths)
    }

    @Test
    fun `multiline cells measure their longest line`() {
        val widths = MessagePartsRender.tableColumnCharWidths(
            listOf("k"),
            listOf(listOf("abc\ndefgh\nx")),
        )
        assertEquals(5, widths[0]) // "defgh", not the full 10-char joined cell
    }

    @Test
    fun `ragged rows cannot crash the width pass`() {
        val widths = MessagePartsRender.tableColumnCharWidths(
            listOf("a", "b", "c"),
            listOf(listOf("toolongfortheschemabutignored")),
        )
        assertEquals(3, widths.size)
    }
}
