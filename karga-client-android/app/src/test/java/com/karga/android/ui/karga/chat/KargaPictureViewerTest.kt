package com.karga.android.ui.karga.chat

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaTags
import com.karga.android.net.MediaClaim
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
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
import org.robolectric.shadows.ShadowDialog
import com.karga.android.debug.KargaChatScreenPreview

/**
 * The viewer (Flow 36: F36.03 fit, F36.04 immersive, F36.05 zoomed, F36.07 and F36.08 first and second of two; A1 a
 * tap toggles the chrome, A4 pinch to 5x): a dialog over the chat, one picture per page, fitted whole and centred
 * under the bar (or in the whole screen once the bar is away), turned by a swipe, zoomed by a double-tap or a pinch,
 * panned by one finger once zoomed, closed by Back from any state, with the chat where it was underneath.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaPictureViewerTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    /** The server's relay: a wide landscape, a tall river, and the ways either can fail or stall. */
    private class Relay : MediaDelivery.Gateway {
        var downloads = 0
        var refuseClaim = false
        var failFirstDownloads = 0
        var stall = false
        var bytes: (String) -> ByteArray = { path -> if (path.endsWith("river.png")) PictureFixtures.tall() else PictureFixtures.banded() }

        override suspend fun claim(sessionId: String, path: String): MediaClaim {
            if (refuseClaim) throw MediaDelivery.TerminalException("not_found")
            return MediaClaim(mediaId = path, kind = "image", mime = "image/png", size = bytes(path).size.toLong(), name = MediaTags.label(path), voice = false)
        }

        override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
            downloads++
            if (stall) awaitCancellation()
            if (downloads <= failFirstDownloads) throw IOException("media request failed (HTTP 502)")
            dest.writeBytes(bytes(mediaId))
            onProgress(dest.length())
        }
    }

    /** A decoder that notes the thread it ran on and the size it was asked for. */
    private class Recording : PictureDecoder {
        val onMain = mutableListOf<Boolean>()
        val boxes = mutableListOf<PictureBox>()
        val edges = mutableListOf<Int>()

        override fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode {
            onMain += (Looper.myLooper() == Looper.getMainLooper())
            boxes += target.box(380, 220)
            edges += maxEdge
            return KargaPictureDecoders.platform().decode(file, target, maxEdge)
        }
    }

    /** The window's bars, as a log of what was asked of them. */
    private class Bars : KargaSystemBars {
        val log = mutableListOf<String>()
        override fun show() {
            log += "show"
        }

        override fun hide() {
            log += "hide"
        }
    }

    private class Shown(val relay: Relay, val bars: Bars)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var dismissed = 0

    private val valley = "/home/user/karga/valley.png"
    private val river = "/home/user/karga/river.png"

    private fun viewer() = compose.onNodeWithTag(KARGA_VIEWER_TAG)

    /** The picture as drawn: a block with the tag that says its name (the captioned blocks carry the tag and no name). */
    private val shownPicture = hasTestTag(KARGA_PICTURE_TAG) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)
    private fun picture() = compose.onNode(shownPicture)
    private fun back() = compose.onNodeWithContentDescription("Back")

    /**
     * The engine over a cache of this test's own. The folder is taken from the activity before anything is composed: a
     * dialog composes its content inside its first measure, and asking the rule for its activity from in there drains
     * the main looper into that measure again.
     */
    private fun delivery(relay: Relay): MediaDelivery {
        val cache = File(compose.activity.cacheDir, "viewer-" + UUID.randomUUID()).apply { mkdirs() }
        return MediaDelivery(gateway = relay, cacheFile = { key -> File(cache, key) })
    }

    /** The viewer as the stage opens it: a dialog over the content, with bars this test can count. */
    private fun show(paths: List<String> = listOf(valley), index: Int = 0, relay: Relay = Relay(), decoder: PictureDecoder = KargaPictureDecoders.platform()): Shown {
        val media = delivery(relay)
        val bars = Bars()
        compose.setContent {
            // as the stage hosts it: the dialog leaves when its dismiss is answered
            var open by remember { mutableStateOf(true) }
            Box(Modifier.fillMaxSize())
            if (open) KargaPictureViewerDialog(KargaViewerOpen("s", paths, index), media, scope, decoder = decoder, onDismiss = { dismissed++; open = false }, systemBars = bars)
        }
        return Shown(relay, bars)
    }

    private fun dp(px: Float) = with(compose.density) { px.toDp() }.value
    private fun SemanticsNodeInteraction.rect(): Rect = fetchSemanticsNode().boundsInRoot

    /** Pixels of [amount] dp on this screen, for touch injection. */
    private fun androidx.compose.ui.test.TouchInjectionScope.px(amount: Int) = amount.dp.toPx()

    private fun shownPictures() = compose.onAllNodes(shownPicture).fetchSemanticsNodes()
    private fun blocks() = compose.onAllNodesWithTag(KARGA_PICTURE_TAG).fetchSemanticsNodes()
    private fun awaitPicture() {
        compose.waitUntil(15_000) { shownPictures().isNotEmpty() }
        // the dialog's first measure is not its last: geometry is read once everything has settled
        compose.waitForIdle()
    }
    private fun awaitText(text: String) = compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitNoText(text: String) = compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }
    private fun awaitNoBack() = compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isEmpty() }
    private fun awaitBack() = compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isNotEmpty() }

    /** The zoom the picture reports ("200%"), or null at fit. */
    private fun zoom(): String? {
        val config = runCatching { picture().fetchSemanticsNode().config }.getOrNull() ?: return null
        return if (config.contains(SemanticsProperties.StateDescription)) config[SemanticsProperties.StateDescription] else null
    }
    private fun awaitZoom(percent: String?) = compose.waitUntil(15_000) { zoom() == percent }

    /** A single tap is confirmed once the double-tap window has passed: let that time run. */
    private fun settleTaps() {
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
    }

    /** What the page draws along its middle row and its middle column: the picture's extent, and where its red bands are (px, inclusive). */
    private data class Drawn(val width: Int, val height: Int, val rows: IntRange?, val redColumns: IntRange?)

    private fun red(c: Color) = c.red > 0.5f && c.green < 0.5f && c.blue < 0.5f
    private fun pictured(c: Color) = red(c) || (c.blue > 0.5f && c.red < 0.5f)

    /** Semantics bounds ignore a layer's scale and translation: what zoom and pan did is read from the page's pixels. */
    private fun drawn(): Drawn {
        val pm = viewer().captureToImage().toPixelMap()
        val cx = pm.width / 2
        val cy = pm.height / 2
        val rows = (0 until pm.height).filter { pictured(pm[cx, it]) }
        val reds = (0 until pm.width).filter { red(pm[it, cy]) }
        return Drawn(pm.width, pm.height, rows.takeIf { it.isNotEmpty() }?.let { it.first()..it.last() }, reds.takeIf { it.isNotEmpty() }?.let { it.first()..it.last() })
    }

    private fun px(dp: Int) = with(compose.density) { dp.dp.toPx() }

    private fun pressBack() {
        val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
    }

    @org.junit.Before
    fun warmThePlatformDecoder() = PictureFixtures.warmPlatformDecoder()

    @Test
    fun `one picture is shown at fit - it fills the width, centred under a bar with Back and no count`() {
        show()
        awaitPicture()
        val page = viewer().rect()
        val shot = picture().rect()
        assertEquals("fills the width", dp(page.width), dp(shot.width), 0.5f)
        assertEquals("at its own ratio", dp(page.width) * 220f / 380f, dp(shot.height), 0.5f)
        back().assertIsDisplayed().assertLeftPositionInRootIsEqualTo(4.dp).assertWidthIsEqualTo(48.dp)
        val bar = back().rect()
        // the frames' Content: between the bar and the bottom of the page (412 x 915 gives 96..891)
        // the page is the frames' Content: it starts under the 56 dp bar, and the picture is centred in it
        assertEquals(56f, dp(page.top), 0.5f)
        assertEquals("centred under the bar", (dp(page.top) + dp(page.bottom)) / 2f, dp(shot.center.y), 0.5f)
        assertEquals(dp(page.center.x), dp(shot.center.x), 0.5f)
        compose.onAllNodesWithText("1 of 1").assertCountEquals(0)
        assertEquals("the picture says its name", listOf("valley.png"), picture().fetchSemanticsNode().config[SemanticsProperties.ContentDescription])
    }

    @Test
    fun `a tall picture fills the width of the viewer too - F36_08`() {
        show(listOf(river))
        awaitPicture()
        val page = viewer().rect()
        val shot = picture().rect()
        assertEquals(dp(page.width), dp(shot.width), 0.5f)
        assertEquals(dp(page.width) * 192f / 120f, dp(shot.height), 0.5f)
    }

    @Test
    fun `with two pictures the bar says which is in front, and a swipe turns to the other`() {
        show(listOf(valley, river))
        awaitPicture()
        val count = compose.onNodeWithText("1 of 2")
        count.assertIsDisplayed()
        val button = back().rect()
        assertEquals("left-aligned, 4 dp after Back", dp(button.right) + 4f, dp(count.rect().left), 0.5f)
        assertEquals("centred in the bar", dp(button.center.y), dp(count.rect().center.y), 0.5f)
        viewer().performTouchInput { swipeLeft() }
        awaitText("2 of 2")
        compose.waitUntil(15_000) { compose.onAllNodesWithText("1 of 2").fetchSemanticsNodes().isEmpty() }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(KARGA_PICTURE_TAG).fetchSemanticsNodes().size == 1 }
        assertEquals("the second picture, tall, is in front", dp(viewer().rect().width) * 192f / 120f, dp(picture().rect().height), 0.5f)
        viewer().performTouchInput { swipeRight() }
        awaitText("1 of 2")
    }

    @Test
    fun `the viewer opens on the picture that was tapped`() {
        show(listOf(valley, river), index = 1)
        awaitPicture()
        compose.onNodeWithText("2 of 2").assertIsDisplayed()
        assertEquals(dp(viewer().rect().width) * 192f / 120f, dp(picture().rect().height), 0.5f)
    }

    @Test
    fun `a tap hides the chrome and the system bars, and the picture centres in the whole screen - a second tap brings them back`() {
        val s = show()
        awaitPicture()
        viewer().performTouchInput { click(center) }
        awaitNoBack()
        settleTaps()
        assertEquals(listOf("show", "hide"), s.bars.log)
        val page = viewer().rect()
        assertEquals("centred in the whole screen (F36.04)", dp(page.center.y), dp(picture().rect().center.y), 0.5f)
        viewer().performTouchInput { click(center) }
        awaitBack()
        settleTaps()
        back().assertIsDisplayed()
        assertEquals(listOf("show", "hide", "show"), s.bars.log)
    }

    @Test
    fun `Back closes the viewer, also while zoomed, and the system bars come back`() {
        val s = show()
        awaitPicture()
        viewer().performTouchInput { doubleClick() }
        awaitZoom("200%")
        pressBack()
        viewer().assertDoesNotExist()
        compose.waitForIdle()
        assertEquals(1, dismissed)
        assertEquals("bars restored with the dialog, and never hidden while the chrome stayed", listOf("show", "show"), s.bars.log)
    }

    @Test
    fun `a double-tap zooms to 2x about the centre of the page - F36_05`() {
        show()
        awaitPicture()
        val fit = drawn()
        val fitHeight = fit.rows!!.last() - fit.rows.first + 1f
        assertEquals("the picture's height on the page", px((dp(viewer().rect().width) * 220f / 380f).toInt()), fitHeight, 4f)
        viewer().performTouchInput { doubleClick() }
        awaitZoom("200%")
        compose.waitForIdle()
        val zoomed = drawn()
        assertEquals("twice as high", 2 * fitHeight, zoomed.rows!!.last() - zoomed.rows.first + 1f, 1f)
        assertEquals("about the centre of the page", (fit.rows.first + fit.rows.last) / 2f, (zoomed.rows.first + zoomed.rows.last) / 2f, 1f)
        assertEquals("the picture is twice the page's width: its bands, a quarter in from each side, are off the page", null, zoomed.redColumns)
    }

    @Test
    fun `zoomed, one finger pans the picture, but never off the page`() {
        show()
        awaitPicture()
        viewer().performTouchInput { doubleClick() }
        awaitZoom("200%")
        compose.waitForIdle()
        assertEquals(null, drawn().redColumns)
        viewer().performTouchInput { swipe(center, center + Offset(px(300), 0f)) }
        compose.waitForIdle()
        val panned = drawn()
        // the drag went as far as the picture's edge: its left band, a quarter of 824 dp, is now the left 206 dp of the page
        assertEquals(0f, panned.redColumns!!.first.toFloat(), 1f)
        assertEquals(px(206), panned.redColumns.last().toFloat(), 2f)
        val top = panned.rows!!.first
        viewer().performTouchInput { swipe(center, center - Offset(0f, px(200))) }
        compose.waitForIdle()
        // a picture twice 238 dp high still leaves room top and bottom on a 859 dp page: no pan up or down
        assertEquals(top.toFloat(), drawn().rows!!.first.toFloat(), 1f)
    }

    @Test
    fun `a double-tap while zoomed returns to fit`() {
        show()
        awaitPicture()
        viewer().performTouchInput { doubleClick() }
        awaitZoom("200%")
        compose.waitForIdle()
        viewer().performTouchInput { doubleClick() }
        awaitZoom(null)
        compose.waitForIdle()
        assertEquals(dp(viewer().rect().width), dp(picture().rect().width), 0.5f)
    }

    @Test
    fun `a pinch zooms, never below fit and never above 5x`() {
        show()
        awaitPicture()
        viewer().performTouchInput { pinch(center - Offset(px(60), 0f), center - Offset(px(120), 0f), center + Offset(px(60), 0f), center + Offset(px(120), 0f)) }
        awaitZoom("200%")
        viewer().performTouchInput { pinch(center - Offset(px(120), 0f), center - Offset(px(30), 0f), center + Offset(px(120), 0f), center + Offset(px(30), 0f)) }
        awaitZoom(null)
        viewer().performTouchInput { pinch(center - Offset(px(10), 0f), center - Offset(px(100), 0f), center + Offset(px(10), 0f), center + Offset(px(100), 0f)) }
        compose.waitForIdle()
        assertEquals("capped", "500%", zoom())
    }

    @Test
    fun `zoomed, a swipe pans instead of turning the page`() {
        show(listOf(valley, river))
        awaitPicture()
        viewer().performTouchInput { doubleClick() }
        awaitZoom("200%")
        compose.waitForIdle()
        viewer().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithText("1 of 2").assertIsDisplayed()
        compose.onAllNodesWithText("2 of 2").assertCountEquals(0)
        // dragged left, the picture went left as far as its edge: its right band is now the right 206 dp of the page
        val page = viewer().rect()
        val after = drawn().redColumns
        assertTrue("the swipe moved the picture: $after", after != null && after.first >= px(206) - 2f && after.last == page.width.toInt() - 1)
    }

    @Test
    fun `a zoomed page is not turned by a swipe - a double-tap returns it to fit, and then the swipe turns it`() {
        show(listOf(valley, river))
        awaitPicture()
        viewer().performTouchInput { doubleClick() }
        awaitZoom("200%")
        compose.waitForIdle()
        viewer().performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithText("1 of 2").assertIsDisplayed()
        compose.onAllNodesWithText("2 of 2").assertCountEquals(0)
        viewer().performTouchInput { doubleClick() }
        awaitZoom(null)
        compose.waitForIdle()
        viewer().performTouchInput { swipeLeft() }
        awaitText("2 of 2")
        compose.waitUntil(15_000) { shownPictures().size == 1 }
        assertEquals("the other page is at fit", null, zoom())
    }

    @Test
    fun `a picture still loading says so, centred, in the same footprint - F36_01 in the viewer`() {
        show(relay = Relay().apply { stall = true })
        awaitText(KargaPictureCopy.LOADING)
        val page = viewer().rect()
        val block = compose.onNodeWithTag(KARGA_PICTURE_TAG).rect()
        assertEquals(380f, dp(block.width), 0.5f)
        assertEquals(220f, dp(block.height), 0.5f)
        back().assertIsDisplayed()
        assertEquals((dp(page.top) + dp(page.bottom)) / 2f, dp(block.center.y), 0.5f)
        compose.onAllNodesWithText(KargaPictureCopy.RETRY).assertCountEquals(0)
    }

    @Test
    fun `a refused claim says the picture is not available here, with no Retry - F36_10 in the viewer`() {
        show(relay = Relay().apply { refuseClaim = true })
        awaitText(KargaPictureCopy.NOT_THIS_CHAT)
        compose.onAllNodesWithText(KargaPictureCopy.RETRY).assertCountEquals(0)
        back().assertIsDisplayed()
    }

    @Test
    fun `a failed download offers Retry, and Retry shows the picture - F36_09 in the viewer`() {
        show(relay = Relay().apply { failFirstDownloads = 1 })
        awaitText(KargaPictureCopy.FAILED)
        compose.onNodeWithText(KargaPictureCopy.RETRY).performClick()
        awaitPicture()
        awaitNoText(KargaPictureCopy.FAILED)
        compose.onAllNodesWithText("1 of 1").assertCountEquals(0)
    }

    @Test
    fun `a path whose bytes are no picture shows the file card in the viewer`() {
        show(relay = Relay().apply { bytes = { "size,name\n12 KB,notes.txt\n".toByteArray() } })
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(KARGA_FILE_CARD_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(KARGA_FILE_CARD_TAG).assertIsDisplayed().assertWidthIsEqualTo(380.dp)
        compose.onAllNodesWithTag(KARGA_PICTURE_TAG).assertCountEquals(0)
    }

    @Test
    fun `the viewer decodes at twice the page, capped at 2560 px, off the main thread`() {
        val recording = Recording()
        show(decoder = recording)
        awaitPicture()
        val page = viewer().rect()
        val ask = recording.boxes.last()
        // twice the window, not twice the page: immersive is the largest a picture ever gets, and the window is the
        // page with the bar's 56 dp above it
        assertEquals((page.width * 2).toInt(), ask.width)
        assertEquals(((page.height + page.top) * 2).toInt(), ask.height)
        assertEquals(KargaPictureDecoders.VIEWER_MAX_EDGE, recording.edges.last())
        assertFalse("not on the main thread", recording.onMain.any { it })
    }

    @Test
    fun `from the chat - a tap opens the viewer, and Back returns to the chat where it was`() {
        val relay = Relay()
        val media = delivery(relay)
        val decoder = KargaPictureDecoders.cached(KargaPictureDecoders.platform())
        val bars = Bars()
        compose.setContent {
            val viewerState = rememberKargaViewer()
            Box(Modifier.fillMaxSize()) {
                KargaChatScreenPreview(
                    state = TypedChatState(turns = (1..12).map { TypedChatTurn("Note $it", "Seen $it.", TypedChatTurn.Status.Complete) } +
                        TypedChatTurn("Make a landscape print of the valley.", "The valley at sundown.\n\nMEDIA:$valley", TypedChatTurn.Status.Complete)),
                    model = "Sonnet 4.5", subtitle = "studio · karga", dictationOn = false,
                    onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {}, onDictate = {},
                    media = media, mediaSession = { "s" }, mediaScope = scope, pictureDecoder = decoder,
                    onOpenPicture = viewerState::show,
                )
                viewerState.open?.let { KargaPictureViewerDialog(it, media, scope, decoder = decoder, onDismiss = viewerState::close, systemBars = bars) }
            }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithText(KargaPictureCopy.LOADING).fetchSemanticsNodes().isEmpty() && blocks().isNotEmpty() }
        val before = compose.onNodeWithTag(KARGA_PICTURE_TAG).rect()
        compose.onNodeWithTag(KARGA_PICTURE_TAG).performClick()
        viewer().assertIsDisplayed()
        awaitPicture()
        compose.waitUntil(15_000) { blocks().size == 2 }
        pressBack()
        viewer().assertDoesNotExist()
        compose.waitForIdle()
        assertEquals("the chat's block is where it was", before, compose.onNodeWithTag(KARGA_PICTURE_TAG).rect())
        assertEquals("show", bars.log.last())
    }

    @Test
    fun `the palette is read the way MainActivity reads it - unknown night mode is Dark`() {
        compose.setContent { Box(Modifier.fillMaxSize()) }
        val configuration = compose.activity.resources.configuration
        val night = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val expected = night == Configuration.UI_MODE_NIGHT_NO
        var read: Boolean? = null
        compose.runOnIdle { read = paletteIsLight(configuration) }
        assertEquals(expected, read)
    }
}
