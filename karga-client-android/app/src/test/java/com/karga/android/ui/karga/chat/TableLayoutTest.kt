package com.karga.android.ui.karga.chat

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import com.karga.android.domain.MessageParser
import com.karga.android.domain.MessagePart
import com.karga.android.theme.KargaTokenColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tables are as wide as their content, start at the text's edge, wrap prose before they scroll (K73). */
class TableLayoutTest {

    @Test
    fun `a table that fits keeps its content widths and takes nothing of the spare width`() {
        val plan = planTable(listOf(100f, 50f), listOf(40f, 30f), available = 300f, gap = 10f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertFalse(plan.pinned)
        assertEquals(listOf(100f, 50f), plan.widths)
        assertEquals(160f, plan.width, 0.01f)
    }

    @Test
    fun `an overflowing table wraps its prose column down to its words, and the short columns stay on one line`() {
        // 48 + 16 + 92 + 16 + 300 = 472: 92 over. The prose column has 250 of room and takes the whole 92.
        val plan = planTable(listOf(48f, 92f, 300f), listOf(46f, 40f, 50f), available = 380f, gap = 16f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertFalse(plan.pinned)
        assertEquals(listOf(48f, 92f), plan.widths.take(2))
        assertEquals(208f, plan.widths[2], 0.01f)
        assertEquals(380f, plan.width, 0.01f)
    }

    @Test
    fun `two prose columns share the wrapping in proportion to their room`() {
        // 48 + 300 + 300 + 32 = 680: 300 over, shared 250 : 200
        val plan = planTable(listOf(48f, 300f, 300f), listOf(46f, 50f, 100f), available = 380f, gap = 16f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertFalse(plan.pinned)
        assertEquals(48f, plan.widths[0], 0.01f)
        assertEquals(133.33f, plan.widths[1], 0.01f)
        assertEquals(166.67f, plan.widths[2], 0.01f)
    }

    @Test
    fun `a table of short columns that does not fit is never squeezed into wrapping`() {
        val plan = planTable(listOf(90f, 90f, 90f, 90f, 90f), listOf(50f, 50f, 50f, 50f, 50f), available = 380f, gap = 16f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertTrue(plan.pinned)
    }

    @Test
    fun `a table that overflows even with its prose wrapped pins its first column, capped, and scrolls the rest`() {
        // 300 + 3 × 120 + 30 = 690 over 400; the prose column's 200 of room is not the 290 needed
        val plan = planTable(listOf(300f, 120f, 120f, 120f), listOf(100f, 60f, 60f, 60f), available = 400f, gap = 10f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertTrue(plan.pinned)
        assertEquals(168f, plan.widths[0], 0.01f)
        assertEquals(listOf(120f, 120f, 120f), plan.widths.drop(1))
        assertEquals(390f, plan.scrollWidth, 0.01f)
    }

    @Test
    fun `a scrolling column is never wider than a prose column, and a pinned one never past its share`() {
        // 600 + 10 + 900 = 1510 over 400; the second column is one long word (880 of its 900), so wrapping cannot save it
        val plan = planTable(listOf(600f, 900f), listOf(100f, 880f), available = 400f, gap = 10f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertTrue(plan.pinned)
        assertEquals(168f, plan.widths[0], 0.01f)
        assertEquals(220f, plan.widths[1], 0.01f)
    }

    @Test
    fun `a one-column table wraps at the available width instead of running off the screen`() {
        val plan = planTable(listOf(900f), listOf(60f), available = 380f, gap = 16f, longColumn = 220f, maxPinnedShare = 0.42f)
        assertFalse(plan.pinned)
        assertEquals(listOf(380f), plan.widths)
    }

    @Test
    fun `every cell is the body size in primary text, the header Medium, and nothing is end-aligned`() {
        val header = tableTextStyle(header = true)
        val body = tableTextStyle(header = false)
        assertEquals(16.sp, header.fontSize)
        assertEquals(header.fontSize, body.fontSize)
        assertEquals(header.lineHeight, body.lineHeight)
        assertEquals(FontWeight.Medium, header.fontWeight)
        assertEquals(FontWeight.Normal, body.fontWeight)
        assertEquals(KargaTokenColors.textPrimary, header.color)
        assertEquals(KargaTokenColors.textPrimary, body.color)
        assertEquals(TextAlign.Unspecified, header.textAlign)
        assertEquals(TextAlign.Unspecified, body.textAlign)
    }

    @Test
    fun `a separator row's colons are accepted and kept out of the table`() {
        val table = MessageParser.parse("| Drive | Size |\n|:---|---:|\n| sda | 512 GB |").single() as MessagePart.Table
        assertEquals(listOf("Drive", "Size"), table.header)
        assertEquals(listOf(listOf("sda", "512 GB")), table.rows)
    }

    @Test
    fun `view all names the rows by the first column like the frame`() {
        assertEquals("View all 12 servers", KargaTableCopy.viewAll(12, "Servers"))
        assertEquals("View all 8 servers", KargaTableCopy.viewAll(8, "Server"))
        assertEquals("View all 8 rows", KargaTableCopy.viewAll(8, ""))
    }
}
