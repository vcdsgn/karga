package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaOutlinedPill
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader

/** Copy from Figma F08.02 and F08.05 (Dictation review sheet, 37:846). */
internal object KargaReviewCopy {
    const val TITLE = "Dictation"
    const val SUBTITLE = "Transcribed and refined on %s"
    const val NOTE = "Clean-up only touches punctuation, grammar and filler words. Names, numbers, commands and meaning stay as you said them."
    /** The review opened from the refined chip (F08.02): the other version is one tap away. */
    const val USE_ORIGINAL = "Use original"
    const val KEEP_REFINED = "Keep refined"
    /** The review opened from the original chip (F08.05). */
    const val USE_REFINED = "Use refined"
    const val KEEP_ORIGINAL = "Keep original"
    const val CLOSE = "Close"
}

/**
 * The dictation review sheet (Figma `Dictation review sheet`, 37:846). It shows both versions so the raw
 * transcript stays recoverable. Opened from the refined chip, the secondary action is "Use original"; opened
 * from the original chip, it is "Use refined" (F08.05). Close, Back and the scrim leave the text unchanged.
 * Nothing here sends. The caller draws the scrim.
 */
@Composable
fun KargaDictationReview(
    refined: String,
    original: String,
    fromRefined: Boolean,
    serverName: String?,
    onSwitch: () -> Unit,
    onKeep: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = KargaReviewCopy.TITLE, subtitle = KargaReviewCopy.SUBTITLE.format(serverName ?: "this server"), onClose = onClose)
        Column(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ReviewVersion(label = KargaChatCopy.REFINED, text = refined, background = KargaTokenColors.bgAccentSoft, textColor = KargaTokenColors.textPrimary)
            ReviewVersion(label = KargaChatCopy.ORIGINAL, text = original, background = KargaTokenColors.bgSurface, textColor = KargaTokenColors.textSecondary)
            BasicText(KargaReviewCopy.NOTE, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val switchLabel = if (fromRefined) KargaReviewCopy.USE_ORIGINAL else KargaReviewCopy.USE_REFINED
            val keepLabel = if (fromRefined) KargaReviewCopy.KEEP_REFINED else KargaReviewCopy.KEEP_ORIGINAL
            Box(Modifier.weight(1f)) { KargaOutlinedPill(switchLabel, onClick = onSwitch) }
            Box(Modifier.weight(1f)) { KargaButton(keepLabel, KargaButtonKind.Primary, onClick = onKeep) }
        }
    }
}

/** One version in the review: a labelled block. The refined block is accent-soft, the original surface. */
@Composable
private fun ReviewVersion(label: String, text: String, background: Color, textColor: Color) {
    Column(
        Modifier.fillMaxWidth().clip(KargaShapes.md).background(background, KargaShapes.md).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BasicText(label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
        BasicText(text, style = KargaTokenType.callout.copy(color = textColor))
    }
}
