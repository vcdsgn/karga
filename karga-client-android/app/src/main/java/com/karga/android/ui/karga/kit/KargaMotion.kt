package com.karga.android.ui.karga.kit

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat

/**
 * Karga's motion values (DESIGN.md §3 "Motion"). Responses to a person use springs; waiting states breathe on slow
 * sine curves. Everything here goes through Compose's animation clock, so Android's "remove animations" setting
 * stops it.
 */
object KargaMotion {
    /** Material's emphasized curve: quick to leave, soft to land. */
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    const val SHORT_MS = 220
    const val MICRO_MS = 120

    /** A surface leaving (sheets, dialogs): quicker than it came, so it is never waited for. */
    const val LEAVE_MS = 180

    /** A press: quick, with a little give. */
    fun <T> press() = spring<T>(dampingRatio = 0.6f, stiffness = 800f)

    /** A surface arriving (sheets, chips): settles without bouncing past. */
    fun <T> arrive() = spring<T>(dampingRatio = 0.85f, stiffness = 400f)

    /** Size changes (rows opening). */
    fun <T> resize() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

    fun <T> fade() = tween<T>(durationMillis = SHORT_MS, easing = Emphasized)

    /** Breathing loops (thinking, transcribing, the quiet halo), in milliseconds. */
    const val THINKING_PERIOD_MS = 1400
    const val TRANSCRIBING_PERIOD_MS = 1600
    const val BREATH_PERIOD_MS = 2800

    /** How much of the gap to its level a waveform bar closes per frame (about 80 ms to settle at 60 fps). */
    const val BAR_FOLLOW = 0.28f
}

/** Scales to 0.96 while pressed and springs back. Pass the same [interaction] the clickable uses. */
fun Modifier.kargaPress(interaction: MutableInteractionSource): Modifier = composed {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, KargaMotion.press(), label = "karga-press")
    graphicsLayer { scaleX = scale; scaleY = scale }
}

/** Fades in with a scale from [from] on the arrive spring, once, when first composed. */
fun Modifier.kargaPopIn(from: Float = 0.9f): Modifier = composed {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, KargaMotion.arrive()) }
    graphicsLayer {
        val p = progress.value
        alpha = p.coerceIn(0f, 1f)
        val s = from + (1f - from) * p
        scaleX = s; scaleY = s
    }
}

/** Rises [rise] pixels' worth (in dp) and fades in, once, when first composed. */
fun Modifier.kargaRiseIn(riseDp: Float = 12f): Modifier = composed {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, KargaMotion.fade()) }
    graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * riseDp * density
    }
}

/** The breathing phase in 0..1 for a loop of [periodMs]; shared helper for sine-shaped waits. */
@Composable
fun rememberBreath(periodMs: Int, label: String): Float {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = label)
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable<Float>(
            tween<Float>(durationMillis = periodMs, easing = androidx.compose.animation.core.LinearEasing),
        ),
        label = label,
    )
    return phase
}

/** A smooth 0..1 sine of [phase] (0..1), offset by [shift] cycles. */
fun breathe(phase: Float, shift: Float = 0f): Float =
    (0.5f - 0.5f * kotlin.math.cos(2f * kotlin.math.PI.toFloat() * (phase - shift))).coerceIn(0f, 1f)

/**
 * A full page over the chat (Settings, Servers, Dictation, Search…): slides in from the right with a fade on the
 * arrive spring, and slides back out when [visible] turns false (DESIGN.md Motion: pages). One shape for every
 * page, so moving around the app always feels the same.
 */
@Composable
fun KargaPage(visible: Boolean, content: @Composable () -> Unit) {
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.slideInHorizontally(spring(dampingRatio = 0.9f, stiffness = 500f)) { it / 5 } +
            androidx.compose.animation.fadeIn(tween(KargaMotion.SHORT_MS, easing = KargaMotion.Emphasized)),
        exit = androidx.compose.animation.slideOutHorizontally(tween(180, easing = KargaMotion.Emphasized)) { it / 5 } +
            androidx.compose.animation.fadeOut(tween(160)),
    ) { content() }
}

/** [KargaPage] for content that is already showing when composed: it still enters with the page motion. */
@Composable
fun KargaPageEnter(key: Any?, content: @Composable () -> Unit) {
    val state = remember(key) { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
    androidx.compose.animation.AnimatedVisibility(
        visibleState = state,
        enter = androidx.compose.animation.slideInHorizontally(spring(dampingRatio = 0.9f, stiffness = 500f)) { it / 5 } +
            androidx.compose.animation.fadeIn(tween(KargaMotion.SHORT_MS, easing = KargaMotion.Emphasized)),
    ) { content() }
}

/** The drawer: slides in from the left edge on the arrive spring, and back out. */
@Composable
fun KargaDrawerMotion(visible: Boolean, content: @Composable () -> Unit) {
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.slideInHorizontally(spring(dampingRatio = 0.9f, stiffness = 500f)) { -it },
        exit = androidx.compose.animation.slideOutHorizontally(tween(200, easing = KargaMotion.Emphasized)) { -it },
    ) { content() }
}
