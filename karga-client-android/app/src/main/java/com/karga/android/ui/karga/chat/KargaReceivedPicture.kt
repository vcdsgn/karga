package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaDelivery.MediaEntry
import com.karga.android.domain.MediaKind
import com.karga.android.domain.MediaKindDispatch
import com.karga.android.domain.MediaTags
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.kargaPopIn
import com.karga.android.ui.karga.kit.kargaPress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Copy of a received picture (Figma `Media / Received picture`). Three of its four lines are the file card's words. */
internal object KargaPictureCopy {
    /** F36.01 / loading: the caption alone; no spinner and no progress ring. */
    const val LOADING = "Loading picture…"
    /** What a tap on a picture in the chat does, for TalkBack. */
    const val OPEN = "Open picture"

    /** The viewer's bar when there is more than one picture (F36.07, F36.08): which is in front, and of how many. */
    fun position(page: Int, of: Int): String = "$page of $of"
    const val RETRY = KargaFileCopy.RETRY

    /** F36.09 / download-failed. */
    const val FAILED = KargaFileCopy.FAILED

    /** F36.10 / unavailable. */
    const val NOT_THIS_CHAT = KargaFileCopy.NOT_THIS_CHAT
}

/** Test handle on a received picture's block, in the chat and in the viewer. */
const val KARGA_PICTURE_TAG = "karga-picture"

/** A block's size in dp. */
internal data class PictureSize(val width: Dp, val height: Dp)

/** F36.01, F36.09, F36.10: the block before the picture's bounds are known. */
internal val PICTURE_PLACEHOLDER = PictureSize(380.dp, 220.dp)

/** F36.06: how high a tall picture's block is. */
internal val PICTURE_TALL_HEIGHT = 192.dp

/** F36.02, F36.06: the space between the prose and the first block, and between blocks. */
internal val PICTURE_GAP = 14.dp

/**
 * The block a picture of [width] x [height] pixels takes in a column [contentWidth] dp wide (F36.02, F36.06; A2).
 * Until its bounds are known it is [PICTURE_PLACEHOLDER], kept to the column. Then a wide or square picture (the
 * width not less than the height) fills the column at its own ratio, and a tall one is [PICTURE_TALL_HEIGHT] high at
 * its own ratio, on the left.
 */
internal fun pictureSize(width: Int, height: Int, contentWidth: Dp): PictureSize = when {
    width <= 0 || height <= 0 -> PictureSize(minOf(PICTURE_PLACEHOLDER.width, contentWidth), PICTURE_PLACEHOLDER.height)
    width >= height -> PictureSize(contentWidth, Dp(contentWidth.value * height / width))
    else -> PictureSize(minOf(Dp(PICTURE_TALL_HEIGHT.value * width / height), contentWidth), PICTURE_TALL_HEIGHT)
}

/** Hermes counts svg and tiff as images; no platform decoder here opens them, so they stay file cards (task 7). */
private val NOT_INLINE = setOf("svg", "tiff")

/**
 * Whether a `MEDIA:` path is drawn as a picture block: an image by extension, which is also how the server names the
 * claim's kind, and one a platform decoder opens. Anything with no bounds falls back to the card when it is decoded.
 */
internal fun showsAsPicture(path: String): Boolean =
    MediaKindDispatch.of(path) == MediaKind.IMAGE && path.substringAfterLast('.', "").lowercase() !in NOT_INLINE

/** The two places the library's `Media / Received picture` is drawn. */
internal enum class KargaPicturePresentation { Inline, Viewer }

/** What the block shows for one received picture. */
internal sealed interface KargaPictureState {
    /** F36.01 / loading. */
    data object Loading : KargaPictureState

    /** F36.02 / inline-picture: the picture itself, upright. */
    data class Inline(val bitmap: Bitmap) : KargaPictureState

    /** F36.09 / download-failed: the caption and a ghost Retry. */
    data object Retry : KargaPictureState

    /** F36.10 / unavailable: the caption, no button. */
    data object Unavailable : KargaPictureState

    /** The bytes are no picture a platform opens: the file card, as before. */
    data object File : KargaPictureState
}

/**
 * The presentation for a delivery state and its decode (tasks 6 and 7). Claiming, Ready, Downloading and Loaded
 * all show Loading: a loaded picture is decoded before it is shown, and says so meanwhile. A failure a tap can fix
 * offers Retry; one it cannot, and a server without the media route, say the picture is not available here.
 */
internal fun pictureState(entry: MediaEntry?, decode: PictureDecode?): KargaPictureState = when {
    decode is PictureDecode.NotAPicture -> KargaPictureState.File
    decode is PictureDecode.Failed -> KargaPictureState.Retry
    decode is PictureDecode.Decoded -> KargaPictureState.Inline(decode.bitmap)
    entry is MediaEntry.Failed -> if (entry.retryable) KargaPictureState.Retry else KargaPictureState.Unavailable
    entry is MediaEntry.Unavailable -> KargaPictureState.Unavailable
    else -> KargaPictureState.Loading
}

/** One received picture as the chat and the viewer see it: its presentation, its delivery, and the tap that asks again. */
internal class PictureStateHolder(val state: KargaPictureState, val entry: MediaEntry?, val retry: () -> Unit)

/**
 * Follows one received picture. It is claimed on sight (images download on sight too, as before), and once its bytes
 * are in the cache they are decoded off the main thread into the box [target] gives them; null until the target is
 * known, and with its longer edge no more than [maxEdge] px. [PictureStateHolder.retry] asks for the decode again and
 * for the delivery's own retry at once, so one tap covers a read that failed and bytes that never arrived.
 */
@Composable
internal fun rememberPictureState(
    sessionId: String,
    path: String,
    media: MediaDelivery,
    scope: CoroutineScope,
    decoder: PictureDecoder,
    target: PictureTarget?,
    maxEdge: Int = Int.MAX_VALUE,
): PictureStateHolder {
    LaunchedEffect(sessionId, path) { scope.launch { media.onVisible(sessionId, path) } }
    val entries by media.entries.collectAsState()
    val entry = entries[MediaDelivery.Key(sessionId, path)]
    val file = (entry as? MediaEntry.Loaded)?.file
    // a file that came short is known before it is opened: its tap fetches the bytes again
    val expected = (entry as? MediaEntry.Loaded)?.claim?.size
    var attempt by remember(path) { mutableIntStateOf(0) }
    val decode by produceState<PictureDecode?>(initialValue = null, file, expected, attempt, target, maxEdge) {
        val bytes = file
        val box = target
        if (bytes == null || box == null) return@produceState
        if (bytes.length() != expected) {
            value = PictureDecode.Failed("short file")
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            try {
                decoder.decode(bytes, box, maxEdge)
            } catch (oom: OutOfMemoryError) {
                PictureDecode.Failed("out of memory")
            } catch (fault: Exception) {
                PictureDecode.Failed(fault.message ?: fault.javaClass.simpleName)
            }
        }
        // decoded off the main thread, and handed over on it. This coroutine's context is the main one in the app,
        // and an unconfined one in a test, which would otherwise carry the state write, and the recomposition it
        // starts, on the I/O thread, where the view hierarchy may not be touched.
        withContext(Dispatchers.Main.immediate) { value = decoded }
    }
    val retry: () -> Unit = {
        attempt++
        scope.launch { media.onLoad(sessionId, path) }
    }
    return PictureStateHolder(pictureState(entry, decode), entry, retry)
}

/**
 * One picture Hermes sent, in the chat: the library's `Media / Received picture` in its Inline, Loading, Retry and
 * Unavailable presentations (Figma F36.02 / inline-picture, F36.01 / loading, F36.09 / download-failed, F36.10 /
 * unavailable). A wide or square picture fills [contentWidth] at its own ratio, a tall one is 192 dp high on the left.
 * A path whose bytes no platform decoder opens stays the file card it was (task 7). [onOpen] is the tap on the
 * picture; a block that waits or cannot is not a button.
 */
@Composable
internal fun KargaReceivedPicture(
    sessionId: String,
    path: String,
    media: MediaDelivery,
    scope: CoroutineScope,
    decoder: PictureDecoder,
    presentation: KargaPicturePresentation,
    modifier: Modifier = Modifier,
    /** The width of the column the block sits in (the 16 dp gutters of a 412 dp frame leave 380). */
    contentWidth: Dp = PICTURE_PLACEHOLDER.width,
    onOpen: (() -> Unit)? = null,
) {
    val density = LocalDensity.current.density
    val target = remember(contentWidth, density) {
        PictureTargets.inline((contentWidth.value * density).roundToInt(), (PICTURE_TALL_HEIGHT.value * density).roundToInt())
    }
    val holder = rememberPictureState(sessionId, path, media, scope, decoder, target)
    when (holder.state) {
        KargaPictureState.File -> KargaFileCard(sessionId, path, media, scope)
        else -> KargaPictureBlock(holder.state, presentation, modifier, contentWidth, onRetry = holder.retry, onOpen = onOpen)
    }
}

/**
 * The block itself, for a state the caller already holds (the viewer's pages, the captures). In the chat the picture
 * is clipped to `radius/md` over `bg/sunken`, so a drawing with transparency keeps it; in the viewer it is full bleed.
 * Loading, Retry and Unavailable keep the same footprint with one centred caption, and Retry adds the library's ghost
 * Button 4 dp under it (F36.09). The component asks that a change be announced once: the caption is a polite live
 * region, and it changes once per state.
 */
@Composable
internal fun KargaPictureBlock(
    state: KargaPictureState,
    presentation: KargaPicturePresentation,
    modifier: Modifier = Modifier,
    contentWidth: Dp = PICTURE_PLACEHOLDER.width,
    onRetry: (() -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
) {
    if (state is KargaPictureState.Inline) {
        val image = state.bitmap.asImageBitmap()
        if (presentation == KargaPicturePresentation.Viewer) {
            Image(bitmap = image, contentDescription = null, contentScale = ContentScale.Fit, modifier = modifier)
            return
        }
        val press = remember { MutableInteractionSource() }
        Layout(
            content = { Image(bitmap = image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) },
            modifier = modifier
                .kargaPopIn(0.96f)
                .kargaPress(press)
                .clip(KargaShapes.md)
                .background(KargaTokenColors.bgSunken, KargaShapes.md)
                .testTag(KARGA_PICTURE_TAG)
                .then(
                    if (onOpen != null) {
                        Modifier.clickable(interactionSource = press, indication = null, role = Role.Image, onClickLabel = KargaPictureCopy.OPEN, onClick = onOpen)
                    } else {
                        Modifier
                    },
                ),
        ) { measurables, constraints ->
            // the block's size follows the picture's own ratio, in the column the reply gives it
            val column = if (constraints.hasBoundedWidth) constraints.maxWidth.toDp() else contentWidth
            val size = pictureSize(state.bitmap.width, state.bitmap.height, column)
            val width = size.width.roundToPx()
            val height = size.height.roundToPx()
            val placeable = measurables.first().measure(Constraints.fixed(width, height))
            layout(width, height) { placeable.place(0, 0) }
        }
        return
    }
    val caption = when (state) {
        KargaPictureState.Retry -> KargaPictureCopy.FAILED
        KargaPictureState.Unavailable -> KargaPictureCopy.NOT_THIS_CHAT
        else -> KargaPictureCopy.LOADING
    }
    Column(
        modifier
            .width(minOf(PICTURE_PLACEHOLDER.width, contentWidth))
            .height(PICTURE_PLACEHOLDER.height)
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSunken, KargaShapes.md)
            .testTag(KARGA_PICTURE_TAG),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        BasicText(
            text = caption,
            style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (state == KargaPictureState.Retry && onRetry != null) {
            Spacer(Modifier.height(4.dp))
            KargaButton(label = KargaPictureCopy.RETRY, kind = KargaButtonKind.Ghost, onClick = onRetry, fillWidth = false)
        }
    }
}

/**
 * What a reply sends (`MEDIA:` tags), under its prose: a picture as its block, everything else as the file card it
 * was, in the order of the tags, 14 dp apart (F36.02, F36.06; it was 8). The column's width is read once, for the
 * blocks that fill it. [onOpenPicture] receives the reply's pictures, in order, and the one that was tapped.
 */
@Composable
internal fun KargaReplyFiles(
    text: String,
    sessionId: String,
    media: MediaDelivery,
    scope: CoroutineScope,
    decoder: PictureDecoder,
    onOpenPicture: (pictures: List<String>, index: Int) -> Unit,
) {
    val paths = remember(text) { MediaTags.values(text) }
    val pictures = remember(paths) { paths.filter { showsAsPicture(it) } }
    if (pictures.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(PICTURE_GAP)) {
            paths.forEach { path -> key(path) { KargaFileCard(sessionId, path, media, scope) } }
        }
        return
    }
    BoxWithConstraints {
        val contentWidth = maxWidth
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(PICTURE_GAP)) {
            paths.forEach { path ->
                key(path) {
                    if (showsAsPicture(path)) {
                        KargaReceivedPicture(
                            sessionId = sessionId, path = path, media = media, scope = scope, decoder = decoder,
                            presentation = KargaPicturePresentation.Inline, contentWidth = contentWidth,
                            onOpen = { onOpenPicture(pictures, pictures.indexOf(path)) },
                        )
                    } else {
                        KargaFileCard(sessionId, path, media, scope)
                    }
                }
            }
        }
    }
}
