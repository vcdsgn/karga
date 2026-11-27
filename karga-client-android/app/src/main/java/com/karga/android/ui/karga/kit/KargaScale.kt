package com.karga.android.ui.karga.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The Figma canvas every Karga frame is drawn on (412 × 915 dp). The designs fix the structure: what sits
 * where, in what order, with which emphasis. They do not fix the size of a phone, so the app scales.
 */
object KargaCanvas {
    val WIDTH: Dp = 412.dp
    val HEIGHT: Dp = 915.dp

    /** Below this width the app is treated as narrow (the reported 360 × 740 dp phone sits here). */
    val NARROW: Dp = 380.dp

    /**
     * The reading width (K72): on a window wider than this, the chat keeps to one column of this width, centred,
     * and only the top bar and the background span the window. A phone never reaches it, so phones are unchanged.
     * 640 dp is about 75 characters of body text on a line, the top of the readable range, and leaves clear
     * margins on a 10-inch tablet (800 dp) and an unfolded foldable (841 dp).
     */
    val READING: Dp = 640.dp

    /**
     * The least width of a card's answer on a wide window (K72): Run and Reject, Skip and Save keep the width of their
     * label and are never narrower than this, so the pair reads as a pair and each is a comfortable target. A phone
     * splits the card between its two answers instead, as the frames draw it.
     */
    val WIDE_ACTION_MIN: Dp = 96.dp
}

/**
 * The scaling rules, once, for every Karga surface:
 * - gutters (side insets and the gaps between a screen's columns) scale with the window's width;
 * - placement offsets, measured down from the top, scale with its height;
 * - type sizes, touch targets (48 dp), control heights and icon sizes never scale. Text follows the system's
 *   font scale, and a control keeps the size that makes it touchable.
 * Both scales are clamped so a narrow phone never gets cramped gutters or a wall of space on a tall one.
 */
@Immutable
data class KargaMetrics(val width: Dp, val height: Dp) {
    /** 0.8 on the narrowest phones up to 1 at the canvas width. */
    val widthScale: Float = (width / KargaCanvas.WIDTH).coerceIn(0.8f, 1f)

    /** 0.7 on short phones up to 1 at the canvas height. */
    val heightScale: Float = (height / KargaCanvas.HEIGHT).coerceIn(0.7f, 1f)

    /** True when the window is narrower than [KargaCanvas.NARROW]. Paired actions stack when they do not fit. */
    val narrow: Boolean = width < KargaCanvas.NARROW

    /** True when the window is wider than [KargaCanvas.READING] (K72): the chat reads in a centred column and its cards size their actions to their content. */
    val wide: Boolean = width > KargaCanvas.READING

    /** A horizontal gutter or gap, scaled to the width. */
    fun gutter(base: Dp): Dp = base * widthScale

    /** A vertical placement offset, scaled to the height. */
    fun offset(base: Dp): Dp = base * heightScale
}

/** The window's size as Karga sees it. Recomposes on rotation or a window resize. */
@Composable
fun rememberKargaMetrics(): KargaMetrics {
    val configuration = LocalConfiguration.current
    return remember(configuration.screenWidthDp, configuration.screenHeightDp) {
        KargaMetrics(configuration.screenWidthDp.dp, configuration.screenHeightDp.dp)
    }
}

/**
 * Whether [labels], laid out side by side with [horizontalPadding] on both sides of each and [gap] between,
 * fit within the available width. Measured with the real text style, so the answer follows the user's font
 * scale. Use it to choose between a row and a stack, never to shrink the text.
 */
@Composable
internal fun rememberFitsSideBySide(
    labels: List<String>,
    style: TextStyle,
    horizontalPadding: Dp,
    gap: Dp,
): (available: Dp) -> Boolean {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(labels, style, horizontalPadding, gap, density) {
        { available: Dp ->
            val textPx = labels.sumOf { measurer.measure(it, style).size.width }
            val needed = with(density) { textPx.toDp() } + horizontalPadding * (2 * labels.size) + gap * (labels.size - 1)
            needed <= available
        }
    }
}
