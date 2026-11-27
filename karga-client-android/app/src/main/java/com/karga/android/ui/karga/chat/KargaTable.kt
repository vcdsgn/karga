package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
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
import androidx.compose.ui.text.style.TextAlign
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

/** Sizing rules for a table, in dp. */
internal object KargaTableLimits {
    /** In chat, a table this long or shorter is shown whole; a longer one shows [PREVIEW_ROWS] and "View all". */
    const val CHAT_ROWS = 6
    const val PREVIEW_ROWS = 5
    val CELL_GAP: Dp = 16.dp
    val MIN_COLUMN: Dp = 48.dp
    /** Long text wraps instead of making one column the width of a paragraph. */
    val MAX_COLUMN: Dp = 220.dp
    /** The pinned first column never takes more than this share of the width. */
    const val MAX_PINNED_SHARE = 0.42f
    val ROW_PADDING: Dp = 10.dp
}

private val NUMERIC = Regex("""^[-+−]?[$€£₺]?\s?\d[\d,.\s]*\s?(%|[kKmMgGtT]?[bB]|ms|s|h|d|x|×|GB|MB|KB|TB)?$""")

/**
 * A column reads as numbers when every non-empty body cell is one (sizes, percentages, times like 02:07 count too).
 * Those columns line up at the end in the monospace style, even when the reply's separator row did not say `---:`.
 */
internal fun numericColumns(table: MarkdownTable): List<Boolean> = table.header.indices.map { col ->
    val values = table.rows.map { it[col].trim() }.filter { it.isNotEmpty() && it != "—" && it != "-" }
    table.align[col] == ColumnAlign.End ||
        (values.isNotEmpty() && values.all { NUMERIC.matches(it) || Regex("""^\d{1,2}:\d{2}(:\d{2})?$""").matches(it) })
}

/**
 * How wide each column wants to be: its widest cell on one line, clamped to [KargaTableLimits.MIN_COLUMN] and
 * [KargaTableLimits.MAX_COLUMN]. Pure, so tests can check the layout decision.
 */
internal data class TablePlan(val widths: List<Float>, val pinned: Boolean, val scrollWidth: Float)

/**
 * Decides the layout: when the natural widths fit, the spare width is shared in proportion to them, so a long text
 * column gets more than a short number column. When they do not fit, the first column is pinned and the rest scroll.
 */
internal fun planTable(natural: List<Float>, available: Float, gap: Float, maxPinnedShare: Float): TablePlan {
    val total = natural.sum() + gap * (natural.size - 1).coerceAtLeast(0)
    if (total <= available || natural.size < 2) {
        val spare = (available - total).coerceAtLeast(0f)
        val sum = natural.sum().coerceAtLeast(1f)
        return TablePlan(natural.map { it + spare * it / sum }, pinned = false, scrollWidth = 0f)
    }
    val first = natural.first().coerceAtMost(available * maxPinnedShare)
    val rest = natural.drop(1)
    return TablePlan(listOf(first) + rest, pinned = true, scrollWidth = rest.sum() + gap * rest.size)
}

/**
 * A table from a reply (Figma F28.01): header over a rule, thin rules between rows, number columns at the end in
 * monospace. Columns size to their content; a table wider than the screen pins its first column and scrolls the rest
 * sideways, with a hairline at the pinned edge once scrolled. A long one shows its first rows and opens whole (F28.02).
 */
@Composable
internal fun KargaMarkdownTable(table: MarkdownTable, modifier: Modifier = Modifier) {
    var open by remember(table) { mutableStateOf(false) }
    val long = table.rows.size > KargaTableLimits.CHAT_ROWS
    val shown = if (long) table.copy(rows = table.rows.take(KargaTableLimits.PREVIEW_ROWS)) else table
    Column(modifier.fillMaxWidth()) {
        KargaTableGrid(shown, numericColumns(table))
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
            KargaTableGrid(table, numericColumns(table))
        }
    }
}

/**
 * The grid itself. Row heights are measured up front, so the pinned column and the scrolling columns are two plain
 * stacks of the same row heights and never drift apart.
 */
@Composable
private fun KargaTableGrid(table: MarkdownTable, numeric: List<Boolean>) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val headerStyle = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary)
    val bodyStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary)
    val numberStyle = KargaTokenType.code.copy(color = KargaTokenColors.textPrimary)
    fun style(col: Int, header: Boolean): TextStyle =
        (if (header) headerStyle else if (numeric[col]) numberStyle else bodyStyle)
            .copy(textAlign = if (numeric[col]) TextAlign.End else TextAlign.Start)
    val all = remember(table) { listOf(table.header) + table.rows }

    val natural = remember(table) {
        with(density) {
            table.header.indices.map { col ->
                val widest = all.withIndex().maxOf { (r, row) ->
                    measurer.measure(inlineAnnotated(row[col]), style(col, r == 0), maxLines = 1, softWrap = false).size.width.toFloat()
                }
                widest.coerceIn(KargaTableLimits.MIN_COLUMN.toPx(), KargaTableLimits.MAX_COLUMN.toPx()) + 1f
            }
        }
    }
    val headerRule = KargaTokenColors.borderDefault
    val bodyRule = KargaTokenColors.borderSubtle
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = constraints.maxWidth.toFloat()
        val gap = with(density) { KargaTableLimits.CELL_GAP.toPx() }
        val plan = remember(natural, available) { planTable(natural, available, gap, KargaTableLimits.MAX_PINNED_SHARE) }
        val rowHeights = remember(plan, table) {
            all.mapIndexed { r, row ->
                row.indices.maxOf { c ->
                    measurer.measure(inlineAnnotated(row[c]), style(c, r == 0), constraints = Constraints(maxWidth = plan.widths[c].toInt())).size.height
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
                                KargaInlineText(row[c], style(c, r == 0), Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        val pad = with(density) { KargaTableLimits.ROW_PADDING.toPx() }
        // one rule under each row across the whole width, so it runs unbroken past the pinned column's gutter
        val rules = Modifier.drawWithContent {
            drawContent()
            var y = 0f
            rowHeights.forEachIndexed { r, h ->
                y += h + pad * 2
                drawRect(if (r == 0) headerRule else bodyRule, Offset(0f, y - 1f), Size(size.width, 1f))
            }
        }
        if (!plan.pinned) {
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
