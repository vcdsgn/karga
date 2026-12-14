package com.karga.android.ui.karga.chat

import android.os.Looper
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaTags
import com.karga.android.net.MediaClaim
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Flow 36, task 4, in the reply: a picture is its own block, every other path keeps its file card, both in the order
 * of the tags, 14 dp under the prose and 14 dp apart (the frames draw it so; it was 8), and the reply's action row
 * sits below them (A3).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaReplyPicturesTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What the relay answers per path; anything else is refused before the transcript is read. */
    private var served: Map<String, ByteArray> = emptyMap()

    private val relay = object : MediaDelivery.Gateway {
        var downloads = 0
        override suspend fun claim(sessionId: String, path: String): MediaClaim {
            val bytes = served[path] ?: throw MediaDelivery.TerminalException("not_found")
            val image = showsAsPicture(path)
            return MediaClaim(mediaId = path, kind = if (image) "image" else "document", mime = if (image) "image/png" else "application/octet-stream", size = bytes.size.toLong(), name = MediaTags.label(path), voice = false)
        }

        override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
            downloads++
            dest.writeBytes(served.getValue(mediaId))
            onProgress(dest.length())
        }
    }

    private fun delivery() = MediaDelivery(
        gateway = relay,
        cacheFile = { key -> File(File(compose.activity.cacheDir, "pictures-" + UUID.randomUUID()).apply { mkdirs() }, key) },
    )

    private var opened: Pair<List<String>, Int>? = null

    private fun show(reply: String, status: TypedChatTurn.Status = TypedChatTurn.Status.Complete) {
        val media = delivery()
        val decoder = KargaPictureDecoders.cached(KargaPictureDecoders.platform())
        compose.setContent {
            KargaChatScreen(
                state = TypedChatState(turns = listOf(TypedChatTurn("Make a landscape print of the valley.", reply, status))),
                model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = emptyList(), dictationOn = false,
                onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = {}, onSuggestion = {}, onAttach = {}, onDictate = {},
                media = media, mediaSession = { "s" }, mediaScope = scope, pictureDecoder = decoder,
                onOpenPicture = { _, pictures, index -> opened = pictures to index },
            )
        }
    }

    private val wide = "/home/user/karga/valley.png"
    private val tall = "/home/user/karga/river.png"
    private val pdf = "/home/user/karga/report.pdf"
    private val apk = "/home/user/karga/karga-demo.apk"

    private fun serve(vararg files: Pair<String, ByteArray>) {
        served = files.toMap()
    }

    /** Every block of the reply on screen, top to bottom. */
    private fun blocks() = listOf(KARGA_PICTURE_TAG, "karga-file-card").flatMap { tag -> compose.onAllNodesWithTag(tag).fetchSemanticsNodes() }
        .sortedBy { it.boundsInRoot.top }

    private fun gap(above: androidx.compose.ui.geometry.Rect, below: androidx.compose.ui.geometry.Rect) = with(compose.density) { (below.top - above.bottom) / density }

    /** Waits until no block still says it is loading. */
    private fun awaitPictures() = compose.waitUntil(10_000) { compose.onAllNodesWithText(KargaPictureCopy.LOADING).fetchSemanticsNodes().isEmpty() }

    @After
    fun nothingLeftServed() {
        served = emptyMap()
    }

    @org.junit.Before
    fun warmThePlatformDecoder() = PictureFixtures.warmPlatformDecoder()

    @Test
    fun `a picture and a PDF keep the order of the tags - picture first, then the card, 14 dp apart`() {
        serve(wide to PictureFixtures.wide(), pdf to ByteArray(182_400) { 0x25 })
        show("The valley at sundown.\n\nMEDIA:$wide\nMEDIA:$pdf")
        awaitPictures()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("report.pdf").fetchSemanticsNodes().isNotEmpty() }
        val picture = compose.onNodeWithTag(KARGA_PICTURE_TAG).fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithText("report.pdf").fetchSemanticsNode().boundsInRoot
        assertTrue("the picture comes first", picture.bottom < card.top)
        assertEquals(14f, gap(picture, card), 0.5f)
        // the card is the file card as it was: a name, a size and a type, and Download
        compose.onNodeWithText("182 KB · File").assertIsDisplayed()
        compose.onNodeWithText(KargaFileCopy.DOWNLOAD).assertIsDisplayed()
    }

    @Test
    fun `a PDF and then a picture keep the order of the tags too`() {
        serve(pdf to ByteArray(182_400) { 0x25 }, wide to PictureFixtures.wide())
        show("The report and the valley.\n\nMEDIA:$pdf\nMEDIA:$wide")
        awaitPictures()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("report.pdf").fetchSemanticsNodes().isNotEmpty() }
        val picture = compose.onNodeWithTag(KARGA_PICTURE_TAG).fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithText("report.pdf").fetchSemanticsNode().boundsInRoot
        assertTrue("the card comes first", card.bottom < picture.top)
        assertEquals(14f, gap(card, picture), 0.5f)
    }

    @Test
    fun `two pictures are 14 dp apart, the wide one full width and the tall one on the left`() {
        serve(wide to PictureFixtures.wide(), tall to PictureFixtures.tall())
        show("The wide view and the river detail.\n\nMEDIA:$wide\nMEDIA:$tall")
        awaitPictures()
        val (first, second) = blocks()
        with(compose.density) {
            assertEquals(380.dp.toPx(), first.boundsInRoot.width, 1f)
            assertEquals(220.dp.toPx(), first.boundsInRoot.height, 1f)
            assertEquals(120.dp.toPx(), second.boundsInRoot.width, 1f)
            assertEquals(192.dp.toPx(), second.boundsInRoot.height, 1f)
            assertEquals("both start at the text's left edge", first.boundsInRoot.left, second.boundsInRoot.left, 0.5f)
        }
        assertEquals(14f, gap(first.boundsInRoot, second.boundsInRoot), 0.5f)
    }

    @Test
    fun `the blocks sit 14 dp under the prose`() {
        serve(wide to PictureFixtures.wide())
        show("The valley at sundown.\n\nMEDIA:$wide")
        awaitPictures()
        val prose = compose.onNodeWithText("The valley at sundown.").fetchSemanticsNode().boundsInRoot
        assertEquals(14f, gap(prose, blocks().first().boundsInRoot), 0.5f)
    }

    @Test
    fun `a file card sits 14 dp under the prose too`() {
        serve(pdf to ByteArray(182_400) { 0x25 })
        show("The full report is attached.\n\nMEDIA:$pdf")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("report.pdf").fetchSemanticsNodes().isNotEmpty() }
        val prose = compose.onNodeWithText("The full report is attached.").fetchSemanticsNode().boundsInRoot
        assertEquals(14f, gap(prose, compose.onNodeWithText("report.pdf").fetchSemanticsNode().boundsInRoot), 0.5f)
    }

    @Test
    fun `the action row sits below the pictures`() {
        serve(wide to PictureFixtures.wide(), tall to PictureFixtures.tall())
        show("The wide view and the river detail.\n\nMEDIA:$wide\nMEDIA:$tall")
        awaitPictures()
        val last = blocks().last().boundsInRoot
        val copy = compose.onNodeWithContentDescription("Copy").fetchSemanticsNode().boundsInRoot
        val more = compose.onNodeWithContentDescription("More").fetchSemanticsNode().boundsInRoot
        assertTrue("Copy is under the last picture", copy.top > last.bottom)
        assertTrue("More is under the last picture", more.top > last.bottom)
    }

    @Test
    fun `a delivered APK keeps its card beside a picture`() {
        serve(wide to PictureFixtures.wide(), apk to ByteArray(1_048_576) { 0x41 })
        show("The valley, and a small app build.\n\nMEDIA:$wide\nMEDIA:$apk")
        awaitPictures()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(KargaFileCopy.DOWNLOAD).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("karga-demo.apk").assertIsDisplayed()
        compose.onNodeWithText("1.0 MB · Android app").assertIsDisplayed()
        val picture = compose.onNodeWithTag(KARGA_PICTURE_TAG).fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithText("karga-demo.apk").fetchSemanticsNode().boundsInRoot
        assertTrue("the picture comes first", picture.bottom < card.top)
    }

    @Test
    fun `a prose mention of the tag that is not a path draws no block`() {
        show("A reply that mentions `MEDIA:` in code and codes `another phrase` on the same line.")
        compose.waitForIdle()
        compose.onNodeWithText("A reply that mentions", substring = true).assertIsDisplayed()
        compose.onNodeWithText("another phrase", substring = true).assertExists()
        compose.onNodeWithTag(KARGA_PICTURE_TAG).assertDoesNotExist()
        compose.onAllNodesWithContentDescription(KargaFileCopy.OPEN).assertCountEquals(0)
        assertEquals("nothing was claimed", 0, relay.downloads)
    }

    @Test
    fun `a streaming tail shows no block until the reply is complete`() {
        serve(wide to PictureFixtures.wide())
        show("The valley at sundown.\n\nMEDIA:$wide", status = TypedChatTurn.Status.Sending)
        compose.waitForIdle()
        compose.onNodeWithTag(KARGA_PICTURE_TAG).assertDoesNotExist()
        assertEquals("nothing was claimed", 0, relay.downloads)
    }

    @Test
    fun `a tap on a picture opens the viewer on the reply's pictures, at that one`() {
        serve(wide to PictureFixtures.wide(), tall to PictureFixtures.tall())
        show("The wide view and the river detail.\n\nMEDIA:$wide\nMEDIA:$tall")
        awaitPictures()
        compose.onAllNodesWithTag(KARGA_PICTURE_TAG)[1].performClick()
        assertEquals(listOf(wide, tall) to 1, opened)
    }

    @Test
    fun `a decoded picture is handed to the composition on the main thread`() {
        // Compose may be written to from any thread, but a write is what starts a recomposition, and in a test that
        // starts where the write happens. A picture handed over on the I/O thread would recompose, and lay out,
        // there, which the view hierarchy refuses (ViewRootImpl: "Only the original thread that created a view
        // hierarchy can touch its views"). Without the hand-over on the main thread this fails in most runs, not
        // all: a test scheduler that happens to hold work queued sends the continuation to the main thread instead.
        val offMain = java.util.concurrent.CopyOnWriteArrayList<String>()
        // the apply observer runs where the global snapshot is advanced, which is the thread that wrote
        val writes = androidx.compose.runtime.snapshots.Snapshot.registerApplyObserver { _, _ ->
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) offMain += Thread.currentThread().name
        }
        try {
            serve(wide to PictureFixtures.wide(), tall to PictureFixtures.tall())
            show("The valley at sundown.\n\nMEDIA:$wide\nMEDIA:$tall")
            awaitPictures()
            compose.waitForIdle()
        } finally {
            writes.dispose()
        }
        assertTrue("no state of the composition is written from a worker thread, was: $offMain", offMain.isEmpty())
    }

    @Test
    fun `the reply decodes off the main thread`() {
        val threads = mutableListOf<Boolean>()
        val recording = PictureDecoder { file, target, maxEdge ->
            threads += (Looper.myLooper() == Looper.getMainLooper())
            KargaPictureDecoders.platform().decode(file, target, maxEdge)
        }
        serve(wide to PictureFixtures.wide())
        val media = delivery()
        compose.setContent {
            KargaChatScreen(
                state = TypedChatState(turns = listOf(TypedChatTurn("Make a landscape print of the valley.", "The valley at sundown.\n\nMEDIA:$wide", TypedChatTurn.Status.Complete))),
                model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = emptyList(), dictationOn = false,
                onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = {}, onSuggestion = {}, onAttach = {}, onDictate = {},
                media = media, mediaSession = { "s" }, mediaScope = scope, pictureDecoder = recording,
            )
        }
        awaitPictures()
        assertTrue("it decoded", threads.isNotEmpty())
        assertTrue("decoded on the main thread: $threads", threads.none { it })
    }
}
