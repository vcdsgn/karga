package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/**
 * Inline warning banner (Figma `Banner`, 27:248): soft surface, alert glyph, one line of text and an
 * optional action. The same banner serves the speech notice (F09.04) and the interrupted reply (F06.07), in
 * [Tone.Warning]; a turn that failed uses [Tone.Danger] so a failure never reads as the user's own Stop
 * (karga-dev #13, same frame in the danger tone: an assumption recorded in DESIGN.md §6). With no [actionLabel]
 * the banner only reports.
 */
@Composable
fun KargaWarningBanner(
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    tone: Tone = Tone.Warning,
) {
    val surface = when (tone) {
        Tone.Warning -> KargaTokenColors.bgWarningSoft
        Tone.Danger -> KargaTokenColors.bgDangerSoft
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(surface, KargaShapes.md)
            .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(painterResource(R.drawable.karga_banner_alert), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        BasicText(
            text,
            modifier = Modifier.weight(1f),
            style = KargaTokenType.caption.copy(color = KargaTokenColors.textPrimary),
        )
        if (actionLabel != null) {
            Box(Modifier.clip(KargaShapes.pill).clickable(role = Role.Button, onClick = onAction).padding(horizontal = 10.dp, vertical = 6.dp)) {
                BasicText(actionLabel, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
            }
        }
    }
}

/** A banner's tone: amber for a warning or an interruption the user asked for, red for a failure. */
enum class Tone { Warning, Danger }
