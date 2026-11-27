package com.karga.android.ui.karga.kit

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors

/** Test handle on every placeholder, so tests can wait for loading to end. */
const val KARGA_SKELETON_TAG = "karga-skeleton"

/** Read by screen readers once per loading area, instead of one word per placeholder bar. */
const val KARGA_LOADING = "Loading"

/**
 * Loading placeholders (DESIGN.md §3 Motion: "things that wait breathe"). Each bar has the shape of the text it stands
 * for, on `bg/sunken`; a list breathes as a slow wave running down its rows, so waiting reads as something arriving,
 * not a frozen screen. Flat colour only (K21: no gradient shimmer). One phase per area keeps every bar in step.
 */
@Composable
fun rememberSkeletonPhase(): Float = rememberBreath(SKELETON_PERIOD_MS, "karga-skeleton")

/** V, 2026-11-26: the first pulse was too loud. A slow, shallow one: placeholders sit still more than they flash. */
private const val SKELETON_PERIOD_MS = 2_400
private const val SKELETON_LOW = 0.6f

/** One bar the size of a line of text. [shift] (0..1) offsets it in the wave. */
@Composable
fun KargaSkeletonLine(
    modifier: Modifier = Modifier,
    width: Dp? = null,
    height: Dp = 12.dp,
    phase: Float = rememberSkeletonPhase(),
    shift: Float = 0f,
) {
    val b = breathe(phase, shift)
    Box(
        modifier
            .then(if (width != null) Modifier.width(width) else Modifier.fillMaxWidth())
            .height(height)
            .clip(KargaShapes.pill)
            .graphicsLayer { alpha = SKELETON_LOW + (1f - SKELETON_LOW) * b }
            .background(KargaTokenColors.bgSunken, KargaShapes.pill)
            .testTag(KARGA_SKELETON_TAG),
    )
}

/**
 * A list row while it loads: a title bar and, when [subtitle], a shorter caption bar, with an optional leading tile
 * and a trailing dot (where a ring or a chevron will be). [rowHeight] matches the real row so nothing jumps.
 */
@Composable
fun KargaSkeletonRow(
    index: Int,
    phase: Float,
    rowHeight: Dp = 64.dp,
    subtitle: Boolean = true,
    leading: Boolean = false,
    trailing: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // the widths vary row to row, as real names do; the wave moves one row per tenth of the cycle
    val title = listOf(0.52f, 0.68f, 0.44f, 0.6f, 0.5f, 0.64f)[index % 6]
    val caption = listOf(0.3f, 0.24f, 0.36f, 0.28f, 0.32f, 0.22f)[index % 6]
    val shift = (index * 0.1f) % 1f
    Row(
        modifier.fillMaxWidth().height(rowHeight).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (leading) {
            Box(
                Modifier.size(36.dp).clip(KargaShapes.sm)
                    .graphicsLayer { alpha = SKELETON_LOW + (1f - SKELETON_LOW) * breathe(phase, shift) }
                    .background(KargaTokenColors.bgSunken, KargaShapes.sm),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.fillMaxWidth(title)) { KargaSkeletonLine(height = 14.dp, phase = phase, shift = shift) }
            if (subtitle) Box(Modifier.fillMaxWidth(caption)) { KargaSkeletonLine(height = 10.dp, phase = phase, shift = shift + 0.05f) }
        }
        if (trailing) KargaSkeletonLine(width = 20.dp, height = 20.dp, phase = phase, shift = shift)
    }
}

/** [count] loading rows under one phase, announced once as "Loading". */
@Composable
fun KargaSkeletonList(
    count: Int,
    modifier: Modifier = Modifier,
    rowHeight: Dp = 64.dp,
    subtitle: Boolean = true,
    leading: Boolean = false,
    trailing: Boolean = false,
) {
    val phase = rememberSkeletonPhase()
    Column(modifier.fillMaxWidth().semantics { contentDescription = KARGA_LOADING }) {
        repeat(count) { i -> KargaSkeletonRow(i, phase, rowHeight, subtitle, leading, trailing) }
    }
}

/**
 * Shows [placeholder] while [loading], then crossfades to [content] (DESIGN.md Motion: 220 ms emphasized), so data
 * arriving from the server settles in instead of popping.
 */
@Composable
fun KargaLoaded(
    loading: Boolean,
    modifier: Modifier = Modifier,
    placeholder: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    AnimatedContent(
        targetState = loading,
        modifier = modifier,
        transitionSpec = { fadeIn(KargaMotion.fade()) togetherWith fadeOut(KargaMotion.fade()) },
        label = "karga-loaded",
    ) { waiting -> if (waiting) placeholder() else content() }
}
