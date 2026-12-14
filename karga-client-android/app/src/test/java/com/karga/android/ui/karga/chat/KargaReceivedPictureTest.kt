package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaDelivery.MediaEntry
import com.karga.android.domain.MediaTags
import com.karga.android.net.MediaClaim
import com.karga.android.theme.KargaTokenColors
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The library's `Media / Received picture` in the chat (Flow 36: F36.01 loading, F36.02 inline-picture, F36.06
 * picture-set, F36.09 download-failed, F36.10 unavailable): one block, sized by the picture's ratio, one centred
 * caption while it waits or cannot, Retry for what a tap can fix, and the file card where no platform decoder opens
 * the bytes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaReceivedPictureTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    /** The server's relay as the engine sees it: what a claim answers, what a download writes, and how either can fail. */
    private class Relay : MediaDelivery.Gateway {
        var claims = 0
        var downloads = 0
        var refuseClaim: Exception? = null
        /** The first this many downloads fail with a transport error. */
        var failFirstDownloads = 0
        /** The first this many downloads arrive cut in half, as over a connection that dropped. */
        var shortDownloads = 0
        /** Downloads never answer, as over a connection that stalls. */
        var stall = false
        var bytes: (String) -> ByteArray = { PictureFixtures.wide() }

        override suspend fun claim(sessionId: String, path: String): MediaClaim {
            claims++
            refuseClaim?.let { throw it }
            return MediaClaim(mediaId = path, kind = "image", mime = "image/png", size = bytes(path).size.toLong(), name = MediaTags.label(path), voice = false)
        }

        override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
            downloads++
            if (stall) awaitCancellation()
            if (downloads <= failFirstDownloads) throw IOException("media request failed (HTTP 502)")
            val data = bytes(mediaId)
            if (downloads <= shortDownloads) {
                dest.writeBytes(data.copyOf(data.size / 2))
                onProgress(dest.length())
                return
            }
            dest.writeBytes(data)
            onProgress(data.size.toLong())
        }
    }

    /** A decoder that notes which thread it ran on and can fail before it answers. */
    private class Recording(private val inner: PictureDecoder = KargaPictureDecoders.platform()) : PictureDecoder {
        val onMain = mutableListOf<Boolean>()
        var failFirst = 0
        var calls = 0

        override fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode {
            calls++
            onMain += (Looper.myLooper() == Looper.getMainLooper())
            if (calls <= failFirst) return PictureDecode.Failed("interrupted")
            return inner.decode(file, target, maxEdge)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var opened = 0

    /** One block in a column of [contentWidth] (the 16 dp gutters of a 412 dp frame leave 380), on the canvas. */
    private fun show(
        path: String,
        relay: Relay = Relay(),
        decoder: PictureDecoder = KargaPictureDecoders.cached(KargaPictureDecoders.platform()),
        contentWidth: Dp = 380.dp,
    ): Relay {
        // a cache of this test's own: another test's file must not answer this one's claim
        val media = MediaDelivery(
            gateway = relay,
            cacheFile = { key -> File(File(compose.activity.cacheDir, "pictures-" + UUID.randomUUID()).apply { mkdirs() }, key) },
        )
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaReceivedPicture(
                    sessionId = "s", path = path, media = media, scope = scope, decoder = decoder,
                    presentation = KargaPicturePresentation.Inline, contentWidth = contentWidth, onOpen = { opened++ },
                )
            }
        }
        return relay
    }

    private fun block() = compose.onNodeWithTag(KARGA_PICTURE_TAG)

    /** The block shows no caption: its picture arrived, or it turned into a file card. */
    private fun awaitCaptionGone() = compose.waitUntil(10_000) { compose.onAllNodesWithText(KargaPictureCopy.LOADING).fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithText(KargaPictureCopy.FAILED).fetchSemanticsNodes().isEmpty() }

    private fun awaitText(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun px(dp: Float): Int = with(compose.density) { (dp * density).toInt() }

    // ── the rule for the block's size (task 5, A2) ───────────────────────────────────────────────────────────────

    @org.junit.Before
    fun warmThePlatformDecoder() = PictureFixtures.warmPlatformDecoder()

    @Test
    fun `the size of a block follows the picture's ratio`() {
        // F36.01, F36.09, F36.10: until the bounds are known, 380 x 220
        assertEquals(PictureSize(380.dp, 220.dp), pictureSize(0, 0, 380.dp))
        // F36.02: a wide picture fills the content width at its own ratio
        assertEquals(PictureSize(380.dp, 220.dp), pictureSize(190, 110, 380.dp))
        assertEquals(PictureSize(380.dp, 190.dp), pictureSize(200, 100, 380.dp))
        // A2: a square picture fills the width
        assertEquals(PictureSize(380.dp, 380.dp), pictureSize(600, 600, 380.dp))
        // F36.06: a tall one is 192 dp high at its own ratio
        assertEquals(PictureSize(120.dp, 192.dp), pictureSize(50, 80, 380.dp))
        // a 360 dp phone leaves 328 dp of content
        assertEquals(PictureSize(328.dp, 328.dp), pictureSize(600, 600, 328.dp))
        assertEquals(PictureSize(328.dp, 220.dp), pictureSize(0, 0, 328.dp))
    }

    // ── which paths are pictures (task 7) ────────────────────────────────────────────────────────────────────────

    @Test
    fun `a path shows as a picture where a platform decoder opens it`() {
        for (path in listOf("a.png", "a.PNG", "a.jpg", "a.jpeg", "a.webp", "a.gif", "a.bmp", "/home/user/karga/valley.png")) {
            assertTrue(path, showsAsPicture(path))
        }
        for (path in listOf("a.svg", "a.tiff", "a.pdf", "a.apk", "a.mp4", "a.mp3", "a.png.txt", "png", "")) {
            assertFalse(path, showsAsPicture(path))
        }
    }

    // ── each delivery state has its presentation (task 6) ────────────────────────────────────────────────────────

    @Test
    fun `each delivery state has its presentation`() {
        val claim = MediaClaim(mediaId = "m", kind = "image", mime = "image/png", size = 10, name = "a.png", voice = false)
        val file = File("/home/user/karga/a.png")
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        fun state(entry: MediaEntry?, decode: PictureDecode? = null) = pictureState(entry, decode)
        assertEquals(KargaPictureState.Loading, state(null))
        assertEquals(KargaPictureState.Loading, state(MediaEntry.Claiming))
        assertEquals(KargaPictureState.Loading, state(MediaEntry.Ready(claim)))
        assertEquals(KargaPictureState.Loading, state(MediaEntry.Downloading(claim, 5)))
        assertEquals("loaded, its bytes still being decoded", KargaPictureState.Loading, state(MediaEntry.Loaded(claim, file)))
        assertEquals(KargaPictureState.Inline(bitmap), state(MediaEntry.Loaded(claim, file), PictureDecode.Decoded(bitmap)))
        assertEquals(KargaPictureState.Retry, state(MediaEntry.Failed("download failed", retryable = true)))
        assertEquals("a picture that fails to decode", KargaPictureState.Retry, state(MediaEntry.Loaded(claim, file), PictureDecode.Failed("io")))
        assertEquals(KargaPictureState.Unavailable, state(MediaEntry.Failed("not this chat's media", retryable = false)))
        assertEquals(KargaPictureState.Unavailable, state(MediaEntry.Unavailable("media unavailable on this sidecar")))
        assertEquals("bytes that are no picture keep the card", KargaPictureState.File, state(MediaEntry.Loaded(claim, file), PictureDecode.NotAPicture))
    }

    // ── F36.01 / loading ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `before the picture is there the block is 380 by 220 with the caption alone`() {
        show("/home/user/karga/valley.png", Relay().apply { stall = true })
        compose.onNodeWithText(KargaPictureCopy.LOADING).assertIsDisplayed()
        block().assertWidthIsEqualTo(380.dp).assertHeightIsEqualTo(220.dp)
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertDoesNotExist()
        compose.onNodeWithText("valley.png").assertDoesNotExist()
        // the sunken fill inside a 14 dp corner: the corner is cut back to the canvas, the top edge is the block
        val pixels = block().captureToImage().toPixelMap()
        assertEquals(KargaTokenColors.canvas.toArgb(), pixels[0, 0].toArgb())
        assertEquals(KargaTokenColors.bgSunken.toArgb(), pixels[px(190f), 0].toArgb())
    }

    @Test
    fun `a narrow column keeps the waiting block to its width`() {
        show("/home/user/karga/valley.png", Relay().apply { stall = true }, contentWidth = 328.dp)
        block().assertWidthIsEqualTo(328.dp).assertHeightIsEqualTo(220.dp)
    }

    // ── F36.02 / inline-picture and F36.06 / picture-set ──────────────────────────────────────────────────────────

    @Test
    fun `a wide picture fills the column at its own ratio, with no name, no size and no caption`() {
        show("/home/user/karga/valley.png", Relay().apply { bytes = { PictureFixtures.wide() } })
        awaitCaptionGone()
        block().assertWidthIsEqualTo(380.dp).assertHeightIsEqualTo(220.dp)
        compose.onNodeWithText("valley.png").assertDoesNotExist()
        compose.onNodeWithText(KargaFileCopy.DOWNLOAD).assertDoesNotExist()
        compose.onNodeWithText(KargaFileCopy.OPEN).assertDoesNotExist()
        compose.onNodeWithText(KargaPictureCopy.LOADING).assertDoesNotExist()
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertDoesNotExist()
        val pixels = block().captureToImage().toPixelMap()
        val seen = pixels[px(190f), px(110f)]
        assertTrue("the picture is drawn, not a glyph: $seen", seen.red in 0.15f..0.30f && seen.green in 0.35f..0.50f && seen.blue in 0.70f..0.85f)
        // clipped to radius 14: the corner of the block shows the canvas behind it
        assertEquals(KargaTokenColors.canvas.toArgb(), pixels[0, 0].toArgb())
    }

    @Test
    fun `a tall picture is 192 dp high on the left, at its own ratio`() {
        show("/home/user/karga/river.png", Relay().apply { bytes = { PictureFixtures.tall() } })
        awaitCaptionGone()
        block().assertWidthIsEqualTo(120.dp).assertHeightIsEqualTo(192.dp)
        assertEquals("on the left of the column", px(16f).toFloat(), block().fetchSemanticsNode().boundsInRoot.left, 1f)
    }

    @Test
    fun `a square picture fills the width`() {
        show("/home/user/karga/crop.png", Relay().apply { bytes = { PictureFixtures.square() } })
        awaitCaptionGone()
        block().assertWidthIsEqualTo(380.dp).assertHeightIsEqualTo(380.dp)
    }

    @Test
    fun `a tap on the picture opens it`() {
        show("/home/user/karga/valley.png")
        awaitCaptionGone()
        block().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `the picture is decoded off the main thread`() {
        val recording = Recording()
        show("/home/user/karga/valley.png", decoder = recording)
        awaitCaptionGone()
        assertTrue("it decoded", recording.onMain.isNotEmpty())
        assertTrue("decoded on the main thread: ${recording.onMain}", recording.onMain.none { it })
    }

    // ── F36.09 / download-failed ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a failed download says so, and its Retry loads the picture`() {
        val relay = show("/home/user/karga/valley.png", Relay().apply { failFirstDownloads = 1 })
        awaitText(KargaPictureCopy.FAILED)
        compose.onNodeWithText(KargaPictureCopy.FAILED).assertIsDisplayed()
        block().assertWidthIsEqualTo(380.dp).assertHeightIsEqualTo(220.dp)
        // the ghost Retry sits 4 dp under the caption
        val caption = compose.onNodeWithText(KargaPictureCopy.FAILED).fetchSemanticsNode().boundsInRoot
        val retry = compose.onNodeWithText(KargaPictureCopy.RETRY).fetchSemanticsNode().boundsInRoot
        assertEquals(with(compose.density) { 4.dp.toPx() }, retry.top - caption.bottom, 1.5f)
        compose.onNodeWithText(KargaPictureCopy.RETRY).performClick()
        awaitCaptionGone()
        assertEquals("claimed and fetched again", 2, relay.claims)
        assertEquals(2, relay.downloads)
    }

    @Test
    fun `a picture that fails to decode offers Retry, and Retry decodes it again`() {
        val recording = Recording().apply { failFirst = 1 }
        val relay = show("/home/user/karga/valley.png", Relay(), decoder = recording)
        awaitText(KargaPictureCopy.FAILED)
        compose.onNodeWithText(KargaPictureCopy.RETRY).performClick()
        awaitCaptionGone()
        assertEquals("decoded a second time", 2, recording.calls)
        assertEquals("the bytes were never fetched a second time", 1, relay.downloads)
    }

    @Test
    fun `bytes that came short are not opened at all - Retry fetches them whole`() {
        val relay = show("/home/user/karga/valley.png", Relay().apply { shortDownloads = 1 })
        awaitText(KargaPictureCopy.FAILED)
        compose.onNodeWithText(KargaPictureCopy.RETRY).performClick()
        awaitCaptionGone()
        assertEquals("fetched again, whole", 2, relay.downloads)
        block().assertWidthIsEqualTo(380.dp)
    }

    // ── F36.10 / unavailable ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a claim refused for this chat says so and offers no Retry`() {
        show("/home/user/karga/valley.png", Relay().apply { refuseClaim = MediaDelivery.ClaimRejectedException("not this chat's media") })
        awaitText(KargaPictureCopy.NOT_THIS_CHAT)
        compose.onNodeWithText(KargaPictureCopy.NOT_THIS_CHAT).assertIsDisplayed()
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertDoesNotExist()
        block().assertWidthIsEqualTo(380.dp).assertHeightIsEqualTo(220.dp)
    }

    @Test
    fun `a server without the media route shows the same line`() {
        show("/home/user/karga/valley.png", Relay().apply { refuseClaim = MediaDelivery.RouteMissingException("media unavailable on this sidecar") })
        awaitText(KargaPictureCopy.NOT_THIS_CHAT)
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertDoesNotExist()
    }

    // ── what stays a file card (task 7) ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `bytes that are no picture stay the file card, as before`() {
        show("/home/user/karga/notes.png", Relay().apply { bytes = { "size,name\n12 KB,notes.txt\n".toByteArray() } })
        awaitText(KargaFileCopy.OPEN)
        compose.onNodeWithText("notes.png").assertIsDisplayed()
        compose.onNodeWithText(KargaFileCopy.OPEN).assertIsDisplayed()
        compose.onNodeWithTag(KARGA_PICTURE_TAG).assertDoesNotExist()
    }

    @Test
    fun `svg and tiff are never drawn as pictures - they keep their card`() {
        show("/home/user/karga/logo.svg", Relay().apply { bytes = { "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray() } })
        awaitText(KargaFileCopy.OPEN)
        compose.onNodeWithText("logo.svg").assertIsDisplayed()
        compose.onNodeWithTag(KARGA_PICTURE_TAG).assertDoesNotExist()
    }
}
