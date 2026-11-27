package com.karga.android.ui.karga.brand

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaBrandColors
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors

/**
 * `Logo / Mark` (Figma 22:38) for the empty chat. The component's rule: ink follows `text/primary` and paper
 * follows `bg/canvas`, so it inverts in Dark mode. Scale proportionally; do not recolour by hand.
 */
@Composable
fun KargaLogoMark(modifier: Modifier = Modifier) =
    KargaCrow(KargaCrowStyle.MARK, body = KargaTokenColors.textPrimary, detail = KargaTokenColors.canvas, modifier = modifier)

/**
 * The app icon as the Welcome hero shows it (the hero's "App icon", 36:719; `Logo / App icon`, 22:58). It
 * follows the theme: an ink tile with the paper crow in Dark, a paper tile with the ink crow in Light. The
 * launcher and the Play Store icon are always the Light one (V, 2026-11-24).
 *
 * [modifier] gives the tile's size. The crow keeps the icon's proportions: 300 of the tile's 320, at 14, 6,
 * which centres the bird by eye rather than by its box.
 */
@Composable
fun KargaAppIcon(modifier: Modifier = Modifier) {
    val dark = KargaTokenColors.canvas.luminance() < 0.5f
    val tile = if (dark) KargaBrandColors.tileInk else KargaBrandColors.tilePaper
    val border = if (dark) KargaBrandColors.tileInkBorder else KargaBrandColors.tilePaperBorder
    BoxWithConstraints(modifier.aspectRatio(1f)) {
        val side = maxWidth
        val shape = KargaShapes.appIcon(side)
        Box(
            Modifier
                .fillMaxSize()
                .clip(shape)
                .background(tile),
        ) {
            // Dark only: a lift toward the bottom edge.
            if (dark) {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, KargaBrandColors.tileInkLift))))
            }
            // The crow is the tile's other tone: paper on ink, ink on paper.
            KargaCrow(
                style = if (dark) KargaCrowStyle.DISSOLVE else KargaCrowStyle.FLAT,
                body = if (dark) KargaBrandColors.tilePaper else KargaBrandColors.tileInk,
                detail = if (dark) KargaBrandColors.tileInk else KargaBrandColors.tilePaper,
                modifier = Modifier
                    .size(side * (300f / 320f))
                    .absoluteOffset(x = side * (14f / 320f), y = side * (6f / 320f)),
            )
        }
        Box(Modifier.fillMaxSize().border(0.3.dp, border, shape))
    }
}
