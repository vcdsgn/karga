package com.karga.android.ui.karga

import com.karga.android.ui.karga.kit.kargaPress
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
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
import com.karga.android.theme.KargaTokenSpace
import com.karga.android.theme.KargaTokenType

enum class KargaButtonKind { Primary, Secondary, Ghost }

/**
 * The approved pill button (Figma `Button`, 52 dp, radius/full). Primary is the inverse
 * fill; Secondary is text only. Ghost (Figma `Button`, Style=Ghost) is the label alone: no
 * fill and no stroke, so whatever is behind it shows through (F36.09 / download-failed, under
 * the "Couldn't download" line). Stretches to the width its parent gives it.
 */
@Composable
fun KargaButton(
    label: String,
    kind: KargaButtonKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: Int? = null,
    enabled: Boolean = true,
    /** False lets the pill wrap its label (with the width [modifier] asks for), for a row of answers at the end of a card (K72). */
    fillWidth: Boolean = true,
) {
    // the library's Secondary is a sunken pill with a border (Figma 25:29); the app has always drawn it text only,
    // and its screens were approved like that. Ghost (25:44) is bare by definition, and is the one F36.09 draws.
    val fill = when (kind) {
        KargaButtonKind.Primary -> KargaTokenColors.bgInverse
        KargaButtonKind.Secondary -> Color.Transparent
        KargaButtonKind.Ghost -> Color.Transparent
    }
    val labelColor = when (kind) {
        KargaButtonKind.Primary -> KargaTokenColors.textInverse
        KargaButtonKind.Secondary -> KargaTokenColors.textPrimary
        KargaButtonKind.Ghost -> KargaTokenColors.textPrimary
    }
    val press = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Row(
        modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .height(KargaTokenSpace.buttonHeight)
            .kargaPress(press)
            .clip(KargaShapes.pill)
            .background(if (enabled) fill else KargaTokenColors.bgSurface, KargaShapes.pill)
            .clickable(interactionSource = press, indication = androidx.compose.foundation.LocalIndication.current, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = KargaTokenSpace.s20),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Image(
                painter = painterResource(leadingIcon),
                contentDescription = null,
                modifier = Modifier.size(KargaTokenSpace.iconSize),
                // The icon sits on the same fill as its label, so it wears the label's colour. Bound to icon/primary it
                // was the fill's own colour in both themes (dark on black, light on white): laid out, 20 dp wide, and
                // invisible on every Primary button (found on the device: no plus on "New automation").
                colorFilter = ColorFilter.tint(if (enabled) labelColor else KargaTokenColors.textMuted),
            )
            Spacer(Modifier.width(KargaTokenSpace.s8))
        }
        BasicText(
            text = label,
            style = KargaTokenType.bodyStrong.copy(color = if (enabled) labelColor else KargaTokenColors.textMuted),
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}
