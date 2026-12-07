package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaTopBar

/** Copy for tables (Figma Flow 28). The frame's "View all 12 servers" names the rows by the first column. */
internal object KargaTableCopy {
    const val TITLE = "Table"
    fun viewAll(rows: Int, firstColumn: String): String {
        val noun = firstColumn.trim().lowercase().ifBlank { "rows" }
        return "View all $rows " + if (noun.endsWith("s")) noun else noun + "s"
    }
    fun more(hidden: Int): String = "$hidden more columns"
}

/**
 * Sizing rules for a table, in dp (K73). A table is as wide as its columns and the gaps between them and starts at
 * the text's edge: no spare width is shared into it. Every column starts at its left edge, numbers included (the
 * body font's figures are tabular, so digits still line up). A column wider than [LONG_COLUMN] is prose: when the
 * table would otherwise overflow, the prose columns wrap, down to the narrowest their own words allow, and only
 * when even that is not enough does the table pin its first column and scroll the rest.
 */
internal object KargaTableLimits {
    /** In chat, a table this long or shorter is shown whole; a longer one shows [PREVIEW_ROWS] and "View all". */
    const val CHAT_ROWS = 6
    const val PREVIEW_ROWS = 5
    /** The fixed room between two columns. */
    val CELL_GAP: Dp = 16.dp
    /** A column wider than this is prose, and wraps first. */
    val LONG_COLUMN: Dp = 220.dp
    /** The pinned first column never takes more than this share of the width. */
    const val MAX_PINNED_SHARE = 0.42f
    /** Room above and below each row's text, so every row is its text height plus twice this. */
    val ROW_PADDING: Dp = 8.dp
    /** The rule under the header and between rows. */
    val RULE: Dp = 1.dp
}

/**
 * The one text style of a table (K73): the body size in `text/primary`. The header is Medium, the rows Regular;
 * every cell starts at its column's left edge. Roboto Flex's digits share one advance width, so figures line up
 * in a column without a monospace face.
 */
internal fun tableTextStyle(header: Boolean): TextStyle =
    (if (header) KargaTokenType.bodyStrong else KargaTokenType.body).copy(color = KargaTokenColors.textPrimary)

/** The widths decided for a table, in px. [width] is the table's own width when it is not pinned. */
internal data class TablePlan(val widths: List<Float>, val pinned: Boolean, val scrollWidth: Float, val width: Float)

/**
 * Decides the layout. A table that fits keeps its content widths ([natural]) and takes nothing more. One that does
 * not fit wraps its prose columns (those wider than [longColumn]), in proportion to their room down to [minima],
 * until it fits; a table of short columns is never squeezed into wrapping. If it still does not fit, the first
 * column is pinned (at most [maxPinnedShare] of the width) and the rest scroll sideways, each no wider than
 * [longColumn]. Pure, so tests can check the layout decision.
 */
internal fun planTable(
    natural: List<Float>,
    minima: List<Float>,
    available: Float,
    gap: Float,
    longColumn: Float,
    maxPinnedShare: Float,
): TablePlan {
    val gaps = gap * (natural.size - 1).coerceAtLeast(0)
    fun widthOf(widths: List<Float>): Float = widths.sum() + gaps
    if (natural.size < 2) {
        // one column: it wraps at the available width rather than running off the screen
        val widths = listOf(natural.firstOrNull()?.coerceAtMost(available) ?: 0f)
        return TablePlan(widths, pinned = false, scrollWidth = 0f, width = widthOf(widths))
    }
    if (widthOf(natural) <= available) return TablePlan(natural, pinned = false, scrollWidth = 0f, width = widthOf(natural))
    val prose = natural.indices.filter { natural[it] > longColumn }
    val room = prose.sumOf { (natural[it] - minima[it]).coerceAtLeast(0f).toDouble() }.toFloat()
    val excess = widthOf(natural) - available
    if (excess <= room) {
        val widths = natural.toMutableList()
        prose.forEach { i -> widths[i] = natural[i] - excess * (natural[i] - minima[i]).coerceAtLeast(0f) / room }
        return TablePlan(widths, pinned = false, scrollWidth = 0f, width = widthOf(widths))
    }
    val first = natural.first().coerceAtMost(available * maxPinnedShare)
    val rest = natural.drop(1).map { it.coerceAtMost(longColumn) }
    return TablePlan(listOf(first) + rest, pinned = true, scrollWidth = rest.sum() + gap * rest.size, width = 0f)
}

/**
 * A table from a reply (Figma F28.01, rules K73): header over a rule, thin rules between rows, every column at its
 * left edge in the body size. The table is as wide as its content; one wider than the screen pins its first column
 * and scrolls the rest sideways, with a hairline at the pinned edge once scrolled. A long one shows its first rows
 * and opens whole (F28.02).
 */
@Composable
internal fun KargaMarkdownTable(table: MarkdownTable, modifier: Modifier = Modifier) {
    var open by remember(table) { mutableStateOf(false) }
    val long = table.rows.size > KargaTableLimits.CHAT_ROWS
    val shown = if (long) table.copy(rows = table.rows.take(KargaTableLimits.PREVIEW_ROWS)) else table
    Column(modifier) {
        KargaTableGrid(shown)
        if (long) {
            BasicText(
                KargaTableCopy.viewAll(table.rows.size, table.header.firstOrNull().orEmpty()) + " →",
                style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary),
                modifier = Modifier
                    .clickable(role = Role.Button) { open = true }
                    .padding(top = 12.dp, bottom = 4.dp),
            )
        }
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            KargaTableScreen(table, onBack = { open = false })
        }
    }
}

/** The whole table (Figma F28.02): every row, scrolling down, with the same pinned first column across. */
@Composable
internal fun KargaTableScreen(table: MarkdownTable, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(KargaTokenColors.canvas).windowInsetsPadding(WindowInsets.systemBars)) {
        KargaTopBar(title = KargaTableCopy.TITLE, onBack = onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
            KargaTableGrid(table)
        }
    }
}

/**
 * The grid itself. Row heights are measured up front, so the pinned column and the scrolling columns are two plain
 * stacks of the same row heights and never drift apart. The rules run the table's own width (the whole width once
 * the table is pinned and scrolls).
 */
@Composable
private fun KargaTableGrid(table: MarkdownTable) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val all = remember(table) { listOf(table.header) + table.rows }
    // a column's preferred width: its widest cell on one line (the header in its own weight)
    val natural = remember(table) {
        replyTrace("KargaTableWidths") {
            with(density) {
                table.header.indices.map { col ->
                    all.indices.maxOf { r ->
                        measurer.measure(inlineAnnotated(all[r][col]), tableTextStyle(header = r == 0), maxLines = 1, softWrap = false).size.width.toFloat()
                    } + 1f
                }
            }
        }
    }
    val headerRule = KargaTokenColors.borderDefault
    val bodyRule = KargaTokenColors.borderSubtle
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = constraints.maxWidth.toFloat()
        val gap = with(density) { KargaTableLimits.CELL_GAP.toPx() }
        val longColumn = with(density) { KargaTableLimits.LONG_COLUMN.toPx() }
        // the least each column can wrap to (its widest word), worked out only once the table overflows
        val minima = remember(natural, available) {
            if (natural.sum() + gap * (natural.size - 1) <= available) {
                emptyList()
            } else {
                replyTrace("KargaTableMinima") {
                    with(density) {
                        table.header.indices.map { col ->
                            all.indices.maxOf { r ->
                                all[r][col].split(' ').filter { it.isNotEmpty() }.maxOfOrNull { piece ->
                                    measurer.measure(inlineAnnotated(piece), tableTextStyle(header = false), maxLines = 1, softWrap = false).size.width.toFloat()
                                } ?: 0f
                            } + 1f
                        }
                    }
                }
            }
        }
        val plan = remember(natural, minima, available) {
            planTable(natural, minima, available, gap, longColumn, KargaTableLimits.MAX_PINNED_SHARE)
        }
        val rowHeights = remember(plan, table) {
            replyTrace("KargaTableRows") {
                all.mapIndexed { r, row ->
                    row.indices.maxOf { c ->
                        measurer.measure(inlineAnnotated(row[c]), tableTextStyle(header = r == 0), constraints = Constraints(maxWidth = plan.widths[c].toInt())).size.height
                    }
                }
            }
        }
        val dp = { px: Float -> with(density) { px.toDp() } }
        val gapDp = KargaTableLimits.CELL_GAP
        @Composable
        fun Cells(columns: IntRange) {
            Column {
                all.forEachIndexed { r, row ->
                    Row(
                        Modifier.padding(vertical = KargaTableLimits.ROW_PADDING),
                        horizontalArrangement = Arrangement.spacedBy(gapDp),
                    ) {
                        for (c in columns) {
                            Box(Modifier.width(dp(plan.widths[c])).height(dp(rowHeights[r].toFloat()))) {
                                KargaInlineText(row[c], tableTextStyle(header = r == 0), Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        val pad = with(density) { KargaTableLimits.ROW_PADDING.toPx() }
        val rule = with(density) { KargaTableLimits.RULE.toPx() }
        // one rule under each row, across the table's width: the header's rule in border/default, the rest hairlines
        val rules = Modifier.drawWithContent {
            drawContent()
            var y = 0f
            rowHeights.forEachIndexed { r, h ->
                y += h + pad * 2
                drawRect(if (r == 0) headerRule else bodyRule, Offset(0f, y - rule), Size(size.width, rule))
            }
        }
        if (!plan.pinned) {
            // wraps its content: the table is as wide as its columns and starts at the text's edge
            Box(rules) { Cells(0 until table.header.size) }
        } else {
            val scroll = rememberScrollState()
            val edge = KargaTokenColors.borderDefault
            Row(rules) {
                Cells(0..0)
                Box(Modifier.width(gapDp)) // the pinned column's gutter keeps its rule line short of the next column
                Box(
                    Modifier
                        .weight(1f)
                        .semantics { contentDescription = KargaTableCopy.more(table.header.size - 1) }
                        .drawWithContent {
                            drawContent()
                            // K21 allows no gradients here: once scrolled, a hairline marks where the pinned column
                            // ends; what is still to come shows as the column cut at the edge.
                            if (scroll.value > 0) drawRect(edge, Offset.Zero, Size(1.dp.toPx(), size.height))
                        }
                        .horizontalScroll(scroll),
                ) {
                    Cells(1 until table.header.size)
                }
            }
        }
    }
}
