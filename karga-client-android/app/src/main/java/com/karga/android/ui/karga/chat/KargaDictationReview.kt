package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaOutlinedPill

/** Copy from Figma F08.02 and F08.05 (Dictation review sheet, 37:846). */
internal object KargaReviewCopy {
    const val TITLE = "Dictation"
    const val SUBTITLE = "Transcribed and refined on %s"
    const val NOTE = "Cleanup fixes punctuation, grammar and filler words only. Names, numbers, commands and meaning stay as spoken."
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
    Column(
        modifier
            .fillMaxWidth()
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sheet)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(width = 36.dp, height = 4.dp).background(KargaTokenColors.borderStrong, KargaShapes.pill))
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(KargaReviewCopy.TITLE, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
                    BasicText(
                        KargaReviewCopy.SUBTITLE.format(serverName ?: "this server"),
                        style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                    )
                }
                Box(
                    Modifier.size(32.dp).clip(CircleShape).background(KargaTokenColors.bgSurface, CircleShape)
                        .clickable(role = Role.Button, onClick = onClose).semantics { contentDescription = KargaReviewCopy.CLOSE },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(painterResource(R.drawable.karga_sheet_close), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
                }
            }
        }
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
        // the frames' gesture bar stands for Android's own, which draws itself: only its space stays
        Box(Modifier.fillMaxWidth().height(24.dp))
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
