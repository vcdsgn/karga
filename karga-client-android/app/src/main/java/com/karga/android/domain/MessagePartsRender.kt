package com.karga.android.domain

/**
 * Pure render-model decisions for [MessagePart]s (A5) — everything the
 * composables need precomputed so the UI layer stays mechanical and the
 * logic stays JVM-testable: streaming-caret placement and mono-table
 * column widths.
 */
object MessagePartsRender {

    /** Index of the part the streaming caret attaches to (last), or -1. */
    fun caretTarget(parts: List<MessagePart>): Int =
        if (parts.isEmpty()) -1 else parts.lastIndex

    /** Paragraph text with the caret rune appended. */
    const val CARET = "▌"

    /**
     * Mono-table column widths in *characters* (the renderer multiplies by
     * the measured mono char width). Width = widest cell content, clamped
     * to [maxChars] so pathological columns wrap instead of exploding the
     * horizontal scroll; a floor of [minChars] keeps empty columns visible.
     */
    fun tableColumnCharWidths(
        header: List<String>,
        rows: List<List<String>>,
        minChars: Int = 3,
        maxChars: Int = 28,
    ): IntArray {
        val widths = IntArray(header.size) { minChars }
        header.forEachIndexed { c, cell ->
            widths[c] = maxOf(widths[c], longestLine(cell))
        }
        rows.forEach { row ->
            row.forEachIndexed { c, cell ->
                if (c < widths.size) widths[c] = maxOf(widths[c], longestLine(cell))
            }
        }
        for (c in widths.indices) widths[c] = widths[c].coerceIn(minChars, maxChars)
        return widths
    }

    private fun longestLine(cell: String): Int =
        cell.lines().maxOfOrNull { it.length } ?: 0
}
