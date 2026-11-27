package com.karga.android.ui.karga.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Waveform bars (Figma `Waveform`, 26:132): 1.86 dp bars with 1.86 dp gaps in a 24.8 dp row.
 * [heights] are the bar heights in dp, taken from the frame; a 0 height is drawn as a dot.
 */
@Composable
fun KargaWaveform(heights: List<Float>, color: Color, modifier: Modifier = Modifier) {
    Row(
        modifier.height(24.8.dp),
        horizontalArrangement = Arrangement.spacedBy(1.86.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        heights.forEach { h ->
            Box(Modifier.size(width = 1.86.dp, height = h.coerceAtLeast(1.86f).dp).clip(CircleShape).background(color, CircleShape))
        }
    }
}
