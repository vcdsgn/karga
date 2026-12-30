package com.karga.android.ui.karga.kit

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import kotlinx.coroutines.launch

/** True inside [KargaSheetHost]: the host moves the sheet, so [KargaSheetFrame] does not rise by itself. */
internal val LocalKargaSheetHosted = staticCompositionLocalOf { false }

/**
 * Every bottom sheet of the app stands in this (DESIGN.md §3 "Sheets"). It owns what each sheet used to do for itself,
 * or left out:
 *
 * - the keyboard is put away as the sheet opens, and a sheet with a field of its own stands on the keyboard;
 * - the sheet stays under the status bar, and on a wide window it is as wide as the reading column (K72);
 * - it follows the finger down, from its header or from content that is scrolled to its top, and goes when let go far
 *   or fast enough; the scrim and Back close it too;
 * - it leaves the way it came. While it leaves it takes no touch and says nothing to accessibility.
 *
 * [target] is what the sheet is about, null when there is none; the last one is kept on screen while the sheet leaves.
 * A null [onDismiss] is a sheet that must be answered: the scrim does nothing and a drag springs back. [onBack] is its
 * own parameter for the sheet that swallows Back; null leaves Back alone.
 */
@Composable
fun <T : Any> KargaSheetHost(
    target: T?,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = onDismiss,
    content: @Composable (T) -> Unit,
) = KargaModal(target, onDismiss, onBack, sheet = true, modifier = modifier, content = content)

/** [KargaSheetHost] for a sheet that is only open or closed. */
@Composable
fun KargaSheetHost(
    visible: Boolean,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = onDismiss,
    content: @Composable () -> Unit,
) = KargaModal(if (visible) Unit else null, onDismiss, onBack, sheet = true, modifier = modifier) { content() }

/** A centred question over the scrim ([KargaDialog]), with the same keyboard, Back and leaving rules as a sheet. */
@Composable
fun <T : Any> KargaDialogHost(target: T?, onDismiss: (() -> Unit)?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) =
    KargaModal(target, onDismiss, onDismiss, sheet = false, modifier = modifier, content = content)

/** [KargaDialogHost] for a question that is only open or closed. */
@Composable
fun KargaDialogHost(visible: Boolean, onDismiss: (() -> Unit)?, modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    KargaModal(if (visible) Unit else null, onDismiss, onDismiss, sheet = false, modifier = modifier) { content() }

@Composable
private fun <T : Any> KargaModal(
    target: T?,
    onDismiss: (() -> Unit)?,
    onBack: (() -> Unit)?,
    sheet: Boolean,
    modifier: Modifier,
    content: @Composable (T) -> Unit,
) {
    // the last target, for the time it takes to leave; not a state: it changes only together with [target]
    val held = remember { Held<T>() }
    if (target != null) held.value = target
    var present by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }
    val drag = remember { mutableFloatStateOf(0f) }
    var focusInside by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val open = target != null
    LaunchedEffect(open) {
        if (open) {
            // runs before any effect of the content, so a field inside may ask for the keyboard again
            focus.clearFocus()
            keyboard?.hide()
            present = true
            drag.floatValue = 0f
            progress.animateTo(1f, KargaMotion.arrive())
        } else if (present) {
            if (focusInside) {
                focus.clearFocus()
                keyboard?.hide()
            }
            progress.animateTo(0f, tween(KargaMotion.LEAVE_MS, easing = KargaMotion.Emphasized))
            present = false
            held.value = null
        }
    }
    val shown = target ?: held.value?.takeIf { present } ?: return
    // composed only while open: a handler registered when it opens is the one Android asks first
    if (open && onBack != null) BackHandler(onBack = onBack)
    val body = rememberSheetDrag(open, onDismiss, drag).takeIf { sheet }
    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) * (body?.remaining() ?: 1f) }
                .background(KargaTokenColors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = open, onClick = onDismiss ?: {}),
        )
        Box(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars).imePadding().padding(top = 8.dp),
            contentAlignment = if (sheet) Alignment.BottomCenter else Alignment.Center,
        ) {
            Box(
                Modifier
                    .then(if (body != null) Modifier.widthIn(max = KargaCanvas.READING).fillMaxWidth().then(body.modifier) else Modifier.padding(24.dp))
                    .graphicsLayer {
                        val p = progress.value
                        if (body != null) {
                            // the spring's overshoot would lift the sheet off the edge it stands on
                            translationY = ((1f - p) * size.height).coerceAtLeast(0f) + drag.floatValue
                        } else {
                            alpha = p.coerceIn(0f, 1f)
                            val scale = 0.94f + 0.06f * p
                            scaleX = scale
                            scaleY = scale
                        }
                    }
                    .onFocusChanged { focusInside = it.hasFocus }
                    // a tap on the sheet itself never reaches the scrim
                    .pointerInput(Unit) { detectTapGestures { } }
                    .then(if (open) Modifier else Modifier.kargaDeaf()),
            ) {
                CompositionLocalProvider(LocalKargaSheetHosted provides true) { content(shown) }
            }
        }
    }
}

private class Held<T> {
    var value: T? = null
}

/** A surface on its way out: no touch reaches it, and accessibility no longer finds it. */
private fun Modifier.kargaDeaf(): Modifier = this
    .clearAndSetSemantics { }
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

private class SheetDrag(val modifier: Modifier, val remaining: () -> Float)

/** The finger on the sheet: how far it has been pulled down, and whether letting go closes it. */
@Composable
private fun rememberSheetDrag(open: Boolean, onDismiss: (() -> Unit)?, drag: androidx.compose.runtime.MutableFloatState): SheetDrag {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val height = remember { mutableIntStateOf(0) }
    val dismiss by rememberUpdatedState(onDismiss)
    val stillOpen by rememberUpdatedState(open)
    fun pull(by: Float): Float {
        val before = drag.floatValue
        // a sheet that must be answered gives a little, and says no more than that
        drag.floatValue = (before + if (dismiss == null && by > 0f) by * 0.2f else by).coerceAtLeast(0f)
        return drag.floatValue - before
    }
    suspend fun letGo(velocity: Float) {
        val away = dismiss
        val fast = with(density) { FLING_AWAY.toPx() }
        if (away != null && drag.floatValue > 0f && (velocity > fast || (drag.floatValue > height.intValue * 0.35f && velocity > -fast))) {
            away()
            // the owner may refuse (a save under way): then the sheet comes back
            repeat(2) { withFrameNanos { } }
            if (!stillOpen) return
        }
        animate(drag.floatValue, 0f, initialVelocity = velocity, animationSpec = KargaMotion.arrive()) { value, _ -> drag.floatValue = value.coerceAtLeast(0f) }
    }
    val nested = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y < 0f && drag.floatValue > 0f) Offset(0f, pull(available.y)) else Offset.Zero

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                pull(available.y)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (drag.floatValue <= 0f) return Velocity.Zero
                letGo(available.y)
                return available
            }
        }
    }
    val state = rememberDraggableState { pull(it) }
    return SheetDrag(
        modifier = Modifier
            .onSizeChanged { height.intValue = it.height }
            .nestedScroll(nested)
            .draggable(state, Orientation.Vertical, onDragStopped = { velocity -> scope.launch { letGo(velocity) } }),
        remaining = { if (height.intValue == 0) 1f else (1f - drag.floatValue / height.intValue).coerceIn(0f, 1f) },
    )
}

/** Let go faster than this, downwards, and the sheet goes however little it was pulled. */
private val FLING_AWAY = 900.dp
