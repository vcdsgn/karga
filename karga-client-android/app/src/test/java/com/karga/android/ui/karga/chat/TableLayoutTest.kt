package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tables size columns to their content and pin the first column only when the table is wider than the screen. */
class TableLayoutTest {

    @Test
    fun `a table that fits shares the spare width in proportion, so long text gets more than a number`() {
        val plan = planTable(listOf(100f, 50f), available = 300f, gap = 10f, maxPinnedShare = 0.42f)
        assertFalse(plan.pinned)
        assertEquals(2 * plan.widths[1], plan.widths[0], 0.01f)
        assertEquals(290f, plan.widths.sum(), 0.01f)
    }

    @Test
    fun `a wide table pins its first column, capped, and scrolls the rest`() {
        val plan = planTable(listOf(300f, 120f, 120f, 120f), available = 400f, gap = 10f, maxPinnedShare = 0.42f)
        assertTrue(plan.pinned)
        assertEquals(168f, plan.widths[0], 0.01f)
        assertEquals(390f, plan.scrollWidth, 0.01f)
    }

    @Test
    fun `numbers, sizes, percentages and times read as number columns, words do not`() {
        val table = parseMarkdownTable(
            """
            | Server | Stored | Share | Last run | Note |
            |---|---|---|---|---|
            | Atlas | 480 GB | 40% | 02:00 | nightly |
            | Orion | 1,360 | 0.75% | 02:07 | — |
            """.trimIndent(),
        )!!
        assertEquals(listOf(false, true, true, true, false), numericColumns(table))
    }

    @Test
    fun `view all names the rows by the first column like the frame`() {
        assertEquals("View all 12 servers", KargaTableCopy.viewAll(12, "Servers"))
        assertEquals("View all 8 servers", KargaTableCopy.viewAll(8, "Server"))
        assertEquals("View all 8 rows", KargaTableCopy.viewAll(8, ""))
    }
}
