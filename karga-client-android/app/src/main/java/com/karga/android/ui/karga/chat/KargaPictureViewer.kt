package com.karga.android.ui.karga.chat

import android.app.Activity
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaTags
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.kit.KargaTopBar
import kotlinx.coroutines.CoroutineScope
import kotlin.math.max
import kotlin.math.roundToInt

/** Test handle on a page of the viewer: the full surface that takes a swipe, a pinch and a tap. */
const val KARGA_VIEWER_TAG = "karga-viewer"

/** The viewer's longest pinch (A4). */
private const val VIEWER_MAX_SCALE = 5f

/** What a double-tap goes to, about the finger (F36.05). */
private const val VIEWER_DOUBLE_TAP_SCALE = 2f

/** The double-tap's zoom takes this long; the chrome's coming and going as long (quiet). */
private const val VIEWER_ZOOM_MS = 250
private const val VIEWER_CHROME_MS = 200

/** What the viewer has open: the reply's pictures, the session they are claimed under, and the one tapped. */
internal data class KargaViewerOpen(val sessionId: String, val paths: List<String>, val index: Int)

/** The window's system bars: shown with the viewer's chrome, hidden while immersive (F36.04), back when it closes. */
internal interface KargaSystemBars {
    fun show()
    fun hide()
}

/** What the stage keeps of the viewer: what is open, or nothing. */
internal class KargaViewerState {
    var open by mutableStateOf<KargaViewerOpen?>(null)
        private set

    fun show(sessionId: String, paths: List<String>, index: Int) {
        open = KargaViewerOpen(sessionId, paths, index)
    }

    fun close() {
        open = null
    }
}

@Composable
internal fun rememberKargaViewer(): KargaViewerState = remember { KargaViewerState() }

/** Whether the Light palette is in use, read the way MainActivity reads it (K40): a night mode not known is Dark. */
internal fun paletteIsLight(configuration: Configuration): Boolean =
    (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_NO

/**
 * The viewer as the stage opens it: a dialog over everything, full width and height, edge to edge, as the table view
 * is. The dialog makes it modal (nothing behind it takes a tap or a TalkBack focus) and takes the keyboard away.
 * Without a [decoder] it keeps its own: the pages are decoded at twice the chat's size, and are let go when it closes.
 */
@Composable
internal fun KargaPictureViewerDialog(
    open: KargaViewerOpen,
    media: MediaDelivery,
    scope: CoroutineScope,
    onDismiss: () -> Unit,
    systemBars: KargaSystemBars? = null,
    decoder: PictureDecoder? = null,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val pages = decoder ?: rememberChatPictureDecoder()
        KargaPictureViewer(open, media, scope, pages, onDismiss, systemBars = systemBars)
    }
}

/**
 * The viewer (Flow 36: F36.03 fit, F36.04 immersive, F36.05 zoomed, F36.07 and F36.08 first and second of two). One
 * picture per page, whole at fit and centred in the page; turned by a swipe; zoomed by a double-tap (to 2x, about the
 * finger) or a pinch (to 5x), panned by one finger once zoomed, never off the page. A tap toggles the chrome, the bar
 * and the system bars together (A1), and the picture recentres in the whole screen. Back closes it from any state.
 * Loading, Retry and Unavailable keep their footprint in the page's centre; a path whose bytes are no picture keeps
 * its file card. The bar is the library's `Top bar`: Back, then "n of N" when there is more than one picture.
 */
@Composable
internal fun KargaPictureViewer(
    open: KargaViewerOpen,
    media: MediaDelivery,
    scope: CoroutineScope,
    decoder: PictureDecoder,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    systemBars: KargaSystemBars? = null,
) {
    BackHandler(onBack = onDismiss)
    val view = LocalView.current
    val window = remember(view) { windowOf(view) }
    val bars = systemBars ?: remember(view, window) { WindowSystemBars(window, view) }
    var chrome by remember { mutableStateOf(true) }
    val light = paletteIsLight(LocalConfiguration.current)

    // the window's bars have icons that read on the canvas, and are shown again when the viewer closes
    DisposableEffect(bars, window) {
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = light
            controller.isAppearanceLightNavigationBars = light
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onDispose {
            // immersive let the picture into the cutout (Android 8.1 and up): the chat does not go there
            if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT }
            }
            bars.show()
        }
    }
    // the chrome and the system bars come and go together (A1)
    DisposableEffect(bars, chrome, window) {
        if (!chrome && window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        }
        if (chrome) bars.show() else bars.hide()
        onDispose { }
    }

    val pager = rememberPagerState(initialPage = open.index) { open.paths.size }
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val gesture = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // the page is the frames' Content, under the bar and over the gesture bar; immersive, it is the whole screen
    val top by animateDpAsState(if (chrome) status + 56.dp else 0.dp, tween(VIEWER_CHROME_MS), label = "viewerTop")
    val bottom by animateDpAsState(if (chrome) gesture else 0.dp, tween(VIEWER_CHROME_MS), label = "viewerBottom")
    val viewport = remember { mutableStateOf(IntSize.Zero) }
    val count = if (open.paths.size > 1) KargaPictureCopy.position(pager.currentPage + 1, open.paths.size) else ""

    Box(modifier.fillMaxSize().background(KargaTokenColors.canvas).onSizeChanged { viewport.value = it }) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().padding(top = top, bottom = bottom)) { page ->
            KargaViewerPage(
                sessionId = open.sessionId, path = open.paths[page], media = media, scope = scope, decoder = decoder,
                viewport = viewport.value,
                onToggleChrome = { chrome = !chrome }, modifier = Modifier.fillMaxSize(),
            )
        }
        AnimatedVisibility(visible = chrome, enter = fadeIn(tween(VIEWER_CHROME_MS)), exit = fadeOut(tween(VIEWER_CHROME_MS)), modifier = Modifier.align(Alignment.TopStart)) {
            Box(Modifier.fillMaxWidth().padding(top = status).height(56.dp).background(KargaTokenColors.canvas)) {
                KargaTopBar(title = count, onBack = onDismiss)
            }
        }
    }
}

/** One page: the picture, zoomable; or what stands in its place while it waits or cannot. */
@Composable
private fun KargaViewerPage(
    sessionId: String,
    path: String,
    media: MediaDelivery,
    scope: CoroutineScope,
    decoder: PictureDecoder,
    viewport: IntSize,
    onToggleChrome: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val target = remember(viewport) { if (viewport == IntSize.Zero) null else PictureTargets.viewer(viewport.width, viewport.height) }
    // twice the page, and no longer an edge than the viewer's cap: one page stays a handful of megabytes
    val holder = rememberPictureState(sessionId, path, media, scope, decoder, target, maxEdge = KargaPictureDecoders.VIEWER_MAX_EDGE)
    val page = modifier.fillMaxSize().testTag(KARGA_VIEWER_TAG)
    when (val state = holder.state) {
        is KargaPictureState.Inline -> KargaZoomablePicture(state.bitmap, MediaTags.label(path), onToggleChrome, page)
        // the bytes are no picture a platform opens: the card, as in the chat, 380 wide in the middle of the page
        KargaPictureState.File -> Box(page.pageTaps(onToggleChrome), contentAlignment = Alignment.Center) {
            Box(Modifier.width(380.dp)) { KargaFileCard(sessionId, path, media, scope) }
        }
        else -> Box(page.pageTaps(onToggleChrome), contentAlignment = Alignment.Center) {
            KargaPictureBlock(state, KargaPicturePresentation.Viewer, onRetry = holder.retry)
        }
    }
}

/** A tap anywhere on the page toggles the chrome. What sits on the page takes its own taps first: they are deeper. */
@Composable
private fun Modifier.pageTaps(onTap: () -> Unit): Modifier {
    val current by rememberUpdatedState(onTap)
    return pointerInput(Unit) { detectTapGestures(onTap = { current() }) }
}

/** The page and the picture's fit size in it, as the gestures need them: plain, nothing composes from these. */
private class ZoomBox {
    var page = IntSize.Zero
    var fit = IntSize.Zero

    fun clamp(scale: Float, offset: Offset): Offset {
        if (page == IntSize.Zero) return Offset.Zero
        val maxX = max(0f, (fit.width * scale - page.width) / 2f)
        val maxY = max(0f, (fit.height * scale - page.height) / 2f)
        return Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
    }
}

/**
 * The picture at the size it fits the page, whole (F36.03), centred; scaled and moved by the gestures about the page's
 * centre. The zoom it is at is its semantics state ("200%") for TalkBack. A zoomed page keeps its zoom while it is the
 * page in front; it cannot be swiped away, so a double-tap back to fit comes first.
 */
@Composable
private fun KargaZoomablePicture(bitmap: Bitmap, name: String, onToggleChrome: () -> Unit, modifier: Modifier = Modifier) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var animated by remember { mutableStateOf(false) }
    val spec: AnimationSpec<Float> = if (animated) tween(VIEWER_ZOOM_MS) else snap()
    val offsetSpec: AnimationSpec<Offset> = if (animated) tween(VIEWER_ZOOM_MS) else snap()
    val shownScale = animateFloatAsState(scale, spec, label = "pictureZoom")
    val shownOffset = animateOffsetAsState(offset, offsetSpec, label = "picturePan")
    val box = remember { ZoomBox() }
    val toggle by rememberUpdatedState(onToggleChrome)

    fun centre() = Offset(box.page.width / 2f, box.page.height / 2f)

    Layout(
        content = {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = name,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(KARGA_PICTURE_TAG)
                    .graphicsLayer {
                        scaleX = shownScale.value
                        scaleY = shownScale.value
                        translationX = shownOffset.value.x
                        translationY = shownOffset.value.y
                    }
                    .semantics { if (scale > 1.01f) stateDescription = "${(scale * 100).roundToInt()}%" },
            )
        },
        modifier = modifier
            .onSizeChanged {
                box.page = it
                offset = box.clamp(scale, offset)
            }
            .pointerInput(bitmap) {
                detectTapGestures(
                    // the finger's point stays under the finger: the centre moves away by as much as it grew
                    onDoubleTap = { tap ->
                        animated = true
                        if (scale > 1.01f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = VIEWER_DOUBLE_TAP_SCALE
                            offset = box.clamp(scale, -(tap - centre()) * (scale - 1f))
                        }
                    },
                    // a single tap is confirmed once the double-tap window has passed
                    onTap = { toggle() },
                )
            }
            .pointerInput(bitmap) {
                detectPictureTransforms(
                    isZoomed = { scale > 1.01f },
                    onStart = {
                        // a pinch takes over from a zoom still in flight: from where it is
                        animated = false
                        scale = shownScale.value
                        offset = shownOffset.value
                    },
                ) { centroid, pan, zoom ->
                    val s = (scale * zoom).coerceIn(1f, VIEWER_MAX_SCALE)
                    offset = box.clamp(s, offset + pan - (centroid - centre()) * (s - scale))
                    scale = s
                }
            },
    ) { measurables, constraints ->
        val w = fittedSize(bitmap.width, bitmap.height, constraints.maxWidth, constraints.maxHeight)
        box.fit = w
        val placeable = measurables.first().measure(Constraints.fixed(w.width, w.height))
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeable.place((constraints.maxWidth - w.width) / 2, (constraints.maxHeight - w.height) / 2)
        }
    }
}

/**
 * The size a picture of [width] x [height] takes to fit whole inside a [maxWidth] x [maxHeight] page: its own ratio,
 * as large as the page allows. A picture smaller than the page is drawn larger here: the decoder, not the view, is
 * what keeps a picture to its pixels.
 */
private fun fittedSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): IntSize {
    val s = minOf(maxWidth.toFloat() / width, maxHeight.toFloat() / height)
    return IntSize(max(1, (width * s).roundToInt()), max(1, (height * s).roundToInt()))
}

/**
 * Pinch to zoom, and once zoomed a drag to pan. With one finger at fit the drag is not taken here: the pager, above,
 * turns the page. Whatever is consumed above this node (the pager has taken the drag) ends the gesture.
 */
private suspend fun PointerInputScope.detectPictureTransforms(
    isZoomed: () -> Boolean,
    onStart: () -> Unit,
    onGesture: (centroid: Offset, pan: Offset, zoom: Float) -> Unit,
) {
    awaitEachGesture {
        var multi = false
        var pastSlop = false
        var travel = 0f
        awaitFirstDown(requireUnconsumed = false)
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) return@awaitEachGesture
            if (pressed.size > 1) multi = true
            if (event.changes.any { it.isConsumed }) return@awaitEachGesture
            // one finger at fit: the pager's
            if (!multi && !isZoomed()) continue
            val pan = event.calculatePan()
            val zoom = event.calculateZoom()
            val centroid = event.calculateCentroid(useCurrent = true)
            if (!pastSlop) {
                travel += pan.getDistance()
                if (travel > viewConfiguration.touchSlop || zoom != 1f) {
                    pastSlop = true
                    onStart()
                }
            }
            if (pastSlop && centroid.isSpecified && pressed.isNotEmpty()) {
                event.changes.forEach { if (it.positionChanged()) it.consume() }
                onGesture(centroid, pan, zoom)
            }
        }
    }
}

/** The window a view is in: the dialog's, or else the activity's. */
private fun windowOf(view: View): Window? =
    (view.parent as? DialogWindowProvider)?.window
        ?: generateSequence(view.context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()?.window

/** The window's own bars, through its insets controller; a swipe from the edge shows them for a moment (Android 11 and up). */
private class WindowSystemBars(private val window: Window?, private val view: View) : KargaSystemBars {
    override fun show() {
        window?.let { WindowCompat.getInsetsController(it, view).show(WindowInsetsCompat.Type.systemBars()) }
    }

    override fun hide() {
        window?.let { WindowCompat.getInsetsController(it, view).hide(WindowInsetsCompat.Type.systemBars()) }
    }
}
