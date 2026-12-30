package com.karga.android.ui.karga.kit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/**
 * Bottom notice sheet (Figma `Notice sheet`, 32:543): one decision or recoverable error.
 * [iconCircle] is the circle colour (warning or danger soft). [icon] is tinted with [iconTint], the token for its state, so it
 * keeps contrast in both palettes (todo #45).
 * Buttons are exposed; the sheet stands in a [KargaSheetHost].
 */
@Composable
fun KargaNoticeSheet(
    icon: Int,
    iconCircle: Color,
    iconTint: Color = KargaTokenColors.iconPrimary,
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val metrics = rememberKargaMetrics()
    KargaSheetFrame(modifier) {
        KargaSheetGrabber(Modifier.padding(bottom = 20.dp))
        Column(
            Modifier.fillMaxWidth().padding(horizontal = metrics.gutter(24.dp)),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(56.dp).background(iconCircle, KargaPill), contentAlignment = Alignment.Center) {
                Image(painterResource(icon), null, Modifier.size(26.dp), colorFilter = ColorFilter.tint(iconTint))
            }
            BasicText(title, style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center))
            BasicText(body, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center))
        }
        Column(
            Modifier.fillMaxWidth().padding(start = metrics.gutter(24.dp), end = metrics.gutter(24.dp), top = 24.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KargaPillButton(label = primaryLabel, primary = true, onClick = onPrimary)
            if (secondaryLabel != null) KargaPillButton(label = secondaryLabel, primary = false, onClick = onSecondary)
        }
    }
}

/** Full-width 52 dp pill for sheets: inverse when primary, text-only when secondary. */
@Composable
internal fun KargaPillButton(label: String, primary: Boolean, onClick: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    Box(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .kargaPress(press)
            .background(if (primary) KargaTokenColors.bgInverse else Color.Transparent, KargaPill)
            .clickable(interactionSource = press, indication = null, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = KargaTokenType.bodyStrong.copy(color = if (primary) KargaTokenColors.textInverse else KargaTokenColors.textPrimary),
        )
    }
}
