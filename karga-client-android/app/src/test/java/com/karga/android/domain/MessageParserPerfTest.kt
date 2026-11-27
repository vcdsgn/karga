package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Long-message resilience, JVM-side: a generated 200×8 pipe table parses in
 * single-digit milliseconds. This bounds the pure parse + width pass — the
 * remaining Compose-side cost (one mono-char measurement + 1600 text
 * nodes, composed only when the table scrolls into view) needs on-device
 * verification during the manual phone test (noted in android/README.md).
 */
class MessageParserPerfTest {

    private fun bigReply(rows: Int = 200, cols: Int = 8): String {
        val sb = StringBuilder()
        sb.append("Analysis of the rollout:\n\n")
        sb.append((0 until cols).joinToString(" | ", "| ", " |") { "col_$it" }).append('\n')
        sb.append((0 until cols).joinToString(" | ", "| ", " |") { "---" }).append('\n')
        repeat(rows) { r ->
            sb.append(
                (0 until cols).joinToString(" | ", "| ", " |") { c -> "r${r}c${c}-value" },
            ).append('\n')
        }
        sb.append("\n```kotlin\nval summary = table.rows.size\n```\n")
        return sb.toString()
    }

    @Test
    fun `200x8 table parses in bounded time with correct structure`() {
        val text = bigReply()
        val started = System.nanoTime()
        val parts = MessageParser.parse(text)
        val parseNanos = System.nanoTime() - started

        assertEquals(3, parts.size)
        val table = parts[1] as MessagePart.Table
        assertEquals(8, table.header.size)
        assertEquals(200, table.rows.size)
        assertEquals("r199c7-value", table.rows[199][7])

        val widthStarted = System.nanoTime()
        val widths = MessagePartsRender.tableColumnCharWidths(table.header, table.rows)
        val widthNanos = System.nanoTime() - widthStarted
        assertEquals(8, widths.size)

        // Generous CI-safe ceilings; typical runs are ~1-3 ms.
        assertTrue("parse took ${parseNanos / 1_000_000} ms", parseNanos < 250_000_000L)
        assertTrue("width pass took ${widthNanos / 1_000_000} ms", widthNanos < 50_000_000L)
    }

    @Test
    fun `streaming re-parse of a growing document stays cheap`() {
        // Simulates per-delta re-parses while a big reply streams in.
        val full = bigReply()
        var total = 0L
        var length = 0
        val step = full.length / 40
        while (length < full.length) {
            length = minOf(length + step, full.length)
            val started = System.nanoTime()
            MessageParser.parse(full.substring(0, length))
            total += System.nanoTime() - started
        }
        assertTrue("40 incremental parses took ${total / 1_000_000} ms", total < 2_000_000_000L)
    }
}
