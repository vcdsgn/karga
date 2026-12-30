package com.karga.android.ui.karga.chat

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.karga.android.debug.FrameHostActivity
import com.karga.android.golden.GoldenCaptures
import com.karga.android.golden.FrameHostApp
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/**
 * Flow 36 render check (Dark): captures the app's screen for a Figma flow frame at 412 x 915 so it can be compared
 * with the frame, on the pattern of ui/karga/F46FramesCaptureTest.kt. Writes only when roborazzi record is on:
 *   ./gradlew :app:testGithubDebugUnitTest --tests '*F36FramesCaptureTest*' -Precord
 * Output: testdata/design/impl/F36/<frame>.png. The Figma side is the frame's screenshot, kept beside it as
 * figma-<frame>.png. A plain run records nothing, and still holds each frame's own measure.
 *
 * The conversation is the frames' own: "Make a landscape print of the valley.", answered "The valley at sundown."
 * with the pictures attached. The pictures are PictureFixtures' synthetic landscapes, at the frames' ratios.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    qualifiers = "w412dp-h915dp-xxhdpi",
    application = FrameHostApp::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class F36FramesCaptureTest {

    companion object {
        init {
            GoldenCaptures.initRecordMode()
        }
    }

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val valley = "/home/user/karga/valley.png"
    private val river = "/home/user/karga/river.png"
    private val reply = "The valley at sundown.\n\nMEDIA:$valley"

    /** What the relay does with a picture: hands it over, holds it, drops it, or says this side cannot serve it. */
    private enum class Fate { SHOWN, LOADING, DROPPED, UNSERVED }

    private var fate = Fate.SHOWN
    private var served: Map<String, ByteArray> = emptyMap()

    private val relay = object : MediaDelivery.Gateway {
        override suspend fun claim(sessionId: String, path: String): MediaClaim {
            if (fate == Fate.UNSERVED) throw MediaDelivery.RouteMissingException(KargaPictureCopy.NOT_THIS_CHAT)
            val bytes = served[path] ?: PictureFixtures.valley()
            val image = showsAsPicture(path)
            return MediaClaim(
                mediaId = path, kind = if (image) "image" else "document", mime = if (image) "image/png" else "application/octet-stream",
                size = bytes.size.toLong(), name = MediaTags.label(path), voice = false,
            )
        }

        override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
            when (fate) {
                Fate.SHOWN -> {
                    dest.parentFile?.mkdirs()
                    dest.writeBytes(served.getValue(mediaId))
                    onProgress(dest.length())
                }
                Fate.LOADING -> awaitCancellation()
                Fate.DROPPED -> throw IOException("media request failed (HTTP 502)")
                Fate.UNSERVED -> throw MediaDelivery.RouteMissingException(KargaPictureCopy.NOT_THIS_CHAT)
            }
        }
    }

    private fun delivery() = MediaDelivery(
        gateway = relay,
        cacheFile = { key -> File(File(compose.activity.cacheDir, "f36-" + UUID.randomUUID()).apply { mkdirs() }, key) },
    )

    private fun write(frame: String) {
        compose.onRoot().captureRoboImage(GoldenCaptures.implDir("F36").resolve("$frame.png").absolutePath)
    }

    /** The chat over a frame's conversation, as the stage draws it: dictation on, the model and the server of the frames. */
    private fun chat(answer: String = reply, prompt: String = "Make a landscape print of the valley.") {
        compose.setContent {
            KargaChatScreenPreview(
                state = TypedChatState(turns = listOf(TypedChatTurn(prompt, answer, TypedChatTurn.Status.Complete))),
                model = "Sonnet 4.5", subtitle = "studio · karga", dictationOn = true,
                onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {}, onDictate = {},
                media = delivery(), mediaSession = { "s" }, mediaScope = scope,
                pictureDecoder = KargaPictureDecoders.cached(KargaPictureDecoders.platform()),
                onOpenPicture = { _, _, _ -> },
            )
        }
    }

    /** The viewer's body, as its dialog hosts it (F36.03, F36.07). */
    private fun viewer(paths: List<String>, index: Int = 0) {
        val media = delivery()
        compose.setContent {
            KargaPictureViewer(open = KargaViewerOpen("s", paths, index), media = media, scope = scope, decoder = KargaPictureDecoders.platform(), onDismiss = {})
        }
    }

    /** A picture as drawn in a reply: the block with the tag that takes a tap (the captioned blocks carry the tag and take none). */
    private val inlinePicture = hasTestTag(KARGA_PICTURE_TAG) and hasClickAction()

    /** A picture as drawn in the viewer: a page with the tag that says its name. */
    private val pagePicture = hasTestTag(KARGA_PICTURE_TAG) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)

    private fun block() = compose.onNodeWithTag(KARGA_PICTURE_TAG)

    private fun shown(matcher: SemanticsMatcher = inlinePicture) = compose.onAllNodes(matcher).fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }

    private fun awaitText(text: String) = compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitPictures(count: Int, matcher: SemanticsMatcher = inlinePicture) = compose.waitUntil(15_000) { shown(matcher).size == count }

    private fun dp(px: Float) = with(compose.density) { px.toDp() }.value

    @org.junit.Before
    fun warmThePlatformDecoder() = PictureFixtures.warmPlatformDecoder()

    @Test
    fun `F36_01 loading`() {
        fate = Fate.LOADING
        chat()
        awaitText(KargaPictureCopy.LOADING)
        // a block 380 x 220 with one caption, and no ring
        block().assertWidthIsEqualTo(380.dp).assertIsDisplayed()
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertDoesNotExist()
        write("F36.01-loading")
    }

    @Test
    fun `F36_02 inline picture`() {
        serve(valley to PictureFixtures.valley())
        chat()
        awaitPictures(1)
        // the picture fills the block, 14 dp under the prose
        val picture = shown().single()
        compose.onNode(hasText("The valley at sundown.")).fetchSemanticsNode().let { prose ->
            assertEquals(14f, dp(picture.boundsInRoot.top - prose.boundsInRoot.bottom), 0.5f)
        }
        assertEquals(380f, dp(picture.size.width.toFloat()), 0.5f)
        assertEquals(220f, dp(picture.size.height.toFloat()), 0.5f)
        write("F36.02-inline-picture")
    }

    @Test
    fun `F36_03 viewer fit`() {
        serve(valley to PictureFixtures.valley())
        viewer(listOf(valley))
        awaitPictures(1, pagePicture)
        compose.onNodeWithTag(KARGA_VIEWER_TAG).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        // one picture: no counter beside Back
        compose.onAllNodesWithText("1 of 1").assertCountEquals(0)
        compose.onAllNodesWithText("of 2").assertCountEquals(0)
        // fit: the width of the screen, 412 x 239, centred both ways in the page under the bar
        val picture = shown(pagePicture).single()
        assertEquals(412f, dp(picture.size.width.toFloat()), 0.5f)
        assertEquals(239f, dp(picture.size.height.toFloat()), 0.5f)
        write("F36.03-viewer-fit")
    }

    @Test
    fun `F36_06 picture set`() {
        served = mapOf(valley to PictureFixtures.valley(), river to PictureFixtures.river())
        chat(
            answer = "The wide view and the river detail.\n\nMEDIA:$valley\nMEDIA:$river",
            prompt = "Show me both landscape prints.",
        )
        awaitPictures(2)
        val (first, second) = shown()
        compose.onNodeWithText("The wide view and the river detail.").assertIsDisplayed()
        assertEquals(14f, dp(first.boundsInRoot.top - compose.onNode(hasText("The wide view and the river detail.")).fetchSemanticsNode().boundsInRoot.bottom), 0.5f)
        // a wide picture 380 x 220, then 14 dp below it a tall one 120 x 192 on the left
        assertEquals(380f, dp(first.size.width.toFloat()), 0.5f)
        assertEquals(220f, dp(first.size.height.toFloat()), 0.5f)
        assertEquals(14f, dp(second.boundsInRoot.top - first.boundsInRoot.bottom), 0.5f)
        assertEquals(120f, dp(second.size.width.toFloat()), 0.5f)
        assertEquals(192f, dp(second.size.height.toFloat()), 0.5f)
        assertEquals(16f, dp(second.boundsInRoot.left), 0.5f)
        write("F36.06-picture-set")
    }

    @Test
    fun `F36_07 viewer first of two`() {
        served = mapOf(valley to PictureFixtures.valley(), river to PictureFixtures.river())
        viewer(listOf(valley, river))
        awaitPictures(1, pagePicture)
        compose.onNodeWithText("1 of 2").assertIsDisplayed()
        write("F36.07-viewer-first-of-two")
    }

    @Test
    fun `F36_09 download failed`() {
        fate = Fate.DROPPED
        chat()
        awaitText(KargaPictureCopy.FAILED)
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertIsDisplayed()
        // the block keeps the loading footprint, 380 x 220
        block().assertWidthIsEqualTo(380.dp)
        write("F36.09-download-failed")
    }

    @Test
    fun `F36_10 unavailable`() {
        fate = Fate.UNSERVED
        chat()
        awaitText(KargaPictureCopy.NOT_THIS_CHAT)
        compose.onNodeWithText(KargaPictureCopy.RETRY).assertDoesNotExist()
        block().assertWidthIsEqualTo(380.dp)
        write("F36.10-unavailable")
    }

    private fun serve(vararg files: Pair<String, ByteArray>) {
        served = files.toMap()
    }
}
