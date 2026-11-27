package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaDetailRow
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader
import com.karga.android.ui.karga.kit.KargaSpinner

/** One line of the context breakdown (Figma `Row 1`–`Row 4`): what it is, and how many tokens it takes. */
data class KargaContextRow(val label: String, val value: String)

/** Copy for context and compression (Figma F21.01–F21.04). Quoted strings are verbatim from the frames. */
internal object KargaContextCopy {
    const val TITLE = "Context"
    const val USAGE_CAPTION = "Context"
    const val COMPRESS = "Compress conversation"
    const val COMPRESS_NOTE = "Older turns are summarized; recent turns stay word for word."
    const val COMPRESSING = "Compressing context"
    const val COMPRESSED = "Compressed context"
    /** DG6 §28: no claim of automatic compression unless it is known to be enabled. */
    fun banner(percent: Int): String = "Context is $percent% full."
    const val DETAILS = "Details"
    fun usage(percent: Int, used: String, limit: String): String = "$percent% · $used / $limit"
    fun turns(count: Int): String = "$count older turns"
    fun compressed(before: String, after: String, turns: Int): String = "$before → $after tokens · $turns turns summarized"
    fun afterCompression(percent: Int): String = "Context at $percent%. Recent turns kept word for word."
    fun subtitle(model: String): String = "$model · this chat"
}

/**
 * The context sheet (Figma F21.02, `Context sheet`): the usage bar with its figures, the breakdown by kind, and
 * Compress conversation. Compressing summarizes older turns; the recent turns stay as written.
 */
@Composable
fun KargaContextSheet(
    model: String,
    percent: Int,
    used: String,
    limit: String,
    rows: List<KargaContextRow>,
    onCompress: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = KargaContextCopy.TITLE, subtitle = KargaContextCopy.subtitle(model), onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 12.dp, end = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(KargaContextCopy.USAGE_CAPTION, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
                Spacer(Modifier.weight(1f))
                BasicText(KargaContextCopy.usage(percent, used, limit), style = KargaTokenType.caption.copy(color = KargaTokenColors.textPrimary))
            }
            UsageTrack(percent = percent)
            Spacer(Modifier.height(4.dp))
            rows.forEach { row -> KargaDetailRow(label = row.label, value = row.value) }
        }
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 0.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            KargaButton(label = KargaContextCopy.COMPRESS, kind = KargaButtonKind.Primary, onClick = onCompress)
            BasicText(
                KargaContextCopy.COMPRESS_NOTE,
                style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The usage track: 6 dp, sunken, with the used share filled (Figma `Track`). */
@Composable
private fun UsageTrack(percent: Int) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(KargaShapes.pill).background(KargaTokenColors.bgPressed, KargaShapes.pill)) {
        Box(
            Modifier
                .fillMaxWidth(fraction = (percent.coerceIn(0, 100) / 100f))
                .height(6.dp)
                .clip(KargaShapes.pill)
                .background(KargaTokenColors.textPrimary, KargaShapes.pill),
        )
    }
}

/** The row shown while the context is being compressed (Figma `Compressing`): a spinner, the title, and the turn count. */
@Composable
fun KargaCompressingRow(turns: Int, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        KargaSpinner(size = 16.dp)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(KargaContextCopy.COMPRESSING, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
            BasicText(KargaContextCopy.turns(turns), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
    }
}

/** The row kept at the top of the chat after compression (Figma `Compressed`): a check, the title, and the saving. */
@Composable
fun KargaCompressedRow(before: String, after: String, turns: Int, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Image(painterResource(R.drawable.karga_approval_check), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.statusOk))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(KargaContextCopy.COMPRESSED, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
            BasicText(KargaContextCopy.compressed(before, after, turns), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
    }
}

/** The usage percentage shown beside the banner, or null when usage or the limit is unknown (DG6 §28). */
fun contextPercent(used: Int?, limit: Int?): Int? =
    if (used == null || limit == null || limit <= 0) null else (used * 100) / limit

/**
 * DG6 §28: the banner appears at 85% or more of a known positive limit, and clears below 80%. Between the two it keeps
 * what it was. Unknown usage never shows a guessed warning. This threshold controls display only.
 */
fun contextBannerVisible(used: Int?, limit: Int?, currentlyVisible: Boolean): Boolean {
    val percent = contextPercent(used, limit) ?: return false
    return when {
        percent >= 85 -> true
        percent < 80 -> false
        else -> currentlyVisible
    }
}
