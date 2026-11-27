package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/**
 * A read-only data table (Figma `Data / Table preview`, `Data row`). Hierarchy comes from the header's type and rule,
 * the figures' right alignment, and thin row rules. There is no header band and nothing in the table is editable.
 */
@Composable
fun KargaDataTable(headers: List<String>, rows: List<List<String>>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        TableRow(cells = headers, header = true)
        Box(Modifier.fillMaxWidth().height(1.dp).background(KargaTokenColors.borderDefault))
        rows.forEachIndexed { index, cells ->
            TableRow(cells = cells, header = false)
            if (index < rows.lastIndex) Box(Modifier.fillMaxWidth().height(1.dp).background(KargaTokenColors.borderSubtle))
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, header: Boolean) {
    Row(
        Modifier.fillMaxWidth().height(if (header) 36.dp else 44.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        cells.forEachIndexed { index, cell ->
            // the first column names the row; the rest are figures, read right-aligned
            val first = index == 0
            BasicText(
                cell,
                style = if (header) {
                    KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary, textAlign = if (first) TextAlign.Start else TextAlign.End)
                } else {
                    KargaTokenType.callout.copy(color = KargaTokenColors.textPrimary, textAlign = if (first) TextAlign.Start else TextAlign.End)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(if (first) 1.6f else 1f).padding(horizontal = 4.dp),
            )
        }
    }
}

/** A chart card's label, title, and meta (Figma `Data / Label`, `Data / Title`, `Data / Meta`). */
@Composable
fun KargaDataHeader(label: String?, title: String, meta: String?, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (label != null) BasicText(label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
        BasicText(title, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
        if (meta != null) BasicText(meta, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    }
}

/** A donut of shares (Figma `Data / Storage breakdown`): each slice is drawn in order from the top; the centre names the total. */
@Composable
fun KargaDonut(shares: List<Pair<Float, Color>>, centre: String, sub: String, modifier: Modifier = Modifier) {
    Box(modifier.size(180.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(180.dp)) {
            val stroke = 22.dp.toPx()
            val inset = stroke / 2
            var start = -90f
            shares.forEach { (fraction, color) ->
                val sweep = 360f * fraction
                drawArc(
                    color = color,
                    startAngle = start,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(width = stroke),
                )
                start += sweep
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(centre, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
            BasicText(sub, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
    }
}

/** A line over a few values (Figma `Data / Storage trend`): gridlines at the labelled levels, the line, and the marked point. */
@Composable
fun KargaLineChart(values: List<Float>, levels: List<Float>, markedIndex: Int? = null, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxWidth().height(180.dp)) {
        val low = levels.minOrNull() ?: 0f
        val high = levels.maxOrNull() ?: 1f
        fun y(v: Float) = size.height - ((v - low) / (high - low)) * size.height
        levels.forEach { level ->
            drawLine(color = KargaTokenColors.borderDefault, start = Offset(0f, y(level)), end = Offset(size.width, y(level)), strokeWidth = 1.dp.toPx())
        }
        if (values.size >= 2) {
            val step = size.width / (values.size - 1)
            val path = androidx.compose.ui.graphics.Path()
            values.forEachIndexed { i, v ->
                val p = Offset(i * step, y(v))
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            drawPath(path, color = KargaTokenColors.chartOcean, style = Stroke(width = 2.dp.toPx()))
            // the marked point is the one the header names (F29.02 marks Nov 15); the last point by default
            val mark = (markedIndex ?: (values.size - 1)).coerceIn(0, values.lastIndex)
            drawCircle(color = KargaTokenColors.chartOcean, radius = 4.dp.toPx(), center = Offset(mark * step, y(values[mark])))
        }
    }
}

/** The "View all →" or "← Storage columns" link under a table (Figma `Link`): a tappable line of text. */
@Composable
fun KargaDataLink(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.clip(KargaShapes.xs).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 4.dp, vertical = 8.dp)) {
        BasicText(text, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

/** A chart card for a chat turn (Figma `Data / Table preview`, `Data / Storage breakdown`): header, then the content. */
@Composable
fun KargaDataCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurface, KargaShapes.lg)
            .border(1.dp, KargaTokenColors.borderSubtle, KargaShapes.lg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        content()
    }
}
