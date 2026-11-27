package com.karga.android.ui.karga.kit

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.text.TextStyle
import com.karga.android.theme.KargaTokenColors

/**
 * Text with a light passing over it, left to right (V, 2026-11-26: "a shimmering effect" while the agent works).
 * The words stay in `text/secondary`; a soft band of `text/primary` crosses them once per [periodMs] (DESIGN.md
 * Motion: never faster than once a second; stops with "remove animations", leaving plain secondary text). The only
 * gradient here is this band, clipped to the glyphs.
 */
@Composable
fun KargaShimmerText(text: String, style: TextStyle, modifier: Modifier = Modifier, periodMs: Int = SHIMMER_PERIOD_MS) {
    var width by remember { mutableFloatStateOf(0f) }
    val phase = rememberBreath(periodMs, "karga-shimmer")
    val band = (width * 0.6f).coerceAtLeast(48f)
    // the band starts fully left of the text and leaves fully right of it, so each pass begins and ends at rest
    val x = -band + (width + 2 * band) * phase
    val brush = Brush.linearGradient(
        colors = listOf(KargaTokenColors.textSecondary, KargaTokenColors.textPrimary, KargaTokenColors.textSecondary),
        start = Offset(x, 0f),
        end = Offset(x + band, 0f),
        tileMode = TileMode.Clamp,
    )
    BasicText(
        text,
        modifier,
        style = style.copy(brush = brush),
        onTextLayout = { width = it.size.width.toFloat() },
    )
}

/** One pass every 1.8 s: slow enough to read as calm, quick enough to show life. */
const val SHIMMER_PERIOD_MS = 1_800
