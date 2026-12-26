package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.onNodeWithTag
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.AttachFlowScene
import com.karga.android.debug.AttachFrame
import com.karga.android.debug.CONTRACT_FILE
import com.karga.android.debug.CONTRACT_QUESTION
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.RACK_PHOTO
import com.karga.android.debug.RACK_QUESTION
import com.karga.android.debug.RACK_REPLY
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 19 (F19.01–F19.06) on the 412 × 915 canvas: the frames, the attach menu's callbacks, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class AttachFramesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F19 01 the empty chat shows the greeting and the composer`() {
        compose.setContent { AttachFlowScene(AttachFrame.Home) }
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertIsDisplayed()
        // F05.04: the starters are gone from the empty chat
        listOf("Check my server", "Summarize my inbox", "Continue the NAS plan", "What runs tonight?").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        save("F19.01-home")
    }

    @Test
    fun `F19 02 the attach menu lists Camera, Photos and Files over a scrim`() {
        compose.setContent { AttachFlowScene(AttachFrame.Sheet) }
        compose.onNodeWithText("Add to message").assertIsDisplayed()
        compose.onNodeWithText("Camera").assertIsDisplayed()
        compose.onNodeWithText("Photos").assertIsDisplayed()
        compose.onNodeWithText("Files").assertIsDisplayed()
        save("F19.02-attach-sheet")
    }

    @Test
    fun `each attach menu row sends its own answer`() {
        var camera = 0
        var photos = 0
        var files = 0
        compose.setContent {
            KargaAttachSheet(onCamera = { camera++ }, onPhotos = { photos++ }, onFiles = { files++ }, onClose = {})
        }
        compose.onNodeWithText("Camera").performClick()
        compose.onNodeWithText("Photos").performClick()
        compose.onNodeWithText("Files").performClick()
        assertEquals(listOf(1, 1, 1), listOf(camera, photos, files))
    }

    @Test
    fun `F19 03 an upload shows its progress and the draft stays editable`() {
        compose.setContent { AttachFlowScene(AttachFrame.Uploading) }
        compose.onNodeWithText("rack.jpg").assertIsDisplayed()
        compose.onNodeWithText("Uploading · 62%").assertIsDisplayed()
        compose.onNodeWithText(RACK_QUESTION).assertIsDisplayed()
        save("F19.03-uploading")
    }

    @Test
    fun `F19 04 a ready attachment shows its size next to the text`() {
        compose.setContent { AttachFlowScene(AttachFrame.Ready) }
        compose.onNodeWithText("rack.jpg").assertIsDisplayed()
        compose.onNodeWithText("2.4 MB").assertIsDisplayed()
        compose.onNodeWithText(RACK_QUESTION).assertIsDisplayed()
        save("F19.04-ready")
    }

    @Test
    fun `F19 05 the sent turn shows the attachment, the question and the reply`() {
        compose.setContent { AttachFlowScene(AttachFrame.Sent) }
        compose.onNodeWithText("rack.jpg").assertIsDisplayed()
        compose.onNodeWithText("2.4 MB").assertIsDisplayed()
        compose.onNodeWithText(RACK_QUESTION).assertIsDisplayed()
        compose.onNodeWithText(RACK_REPLY).assertIsDisplayed()
        // on the user's side: the pill and the bubble share the right gutter, one row gap apart (Figma F19.05).
        // BasicText keeps its semantics on the text run, so the bubble's edge is the run's plus its 16 dp padding.
        val px = compose.density.density
        val pill = compose.onNodeWithTag(SENT_ATTACHMENT_TAG).fetchSemanticsNode().boundsInRoot
        val run = compose.onNodeWithText(RACK_QUESTION).fetchSemanticsNode().boundsInRoot
        assertEquals(run.right + 16 * px, pill.right, 1f)
        assertEquals(14f * px, run.top - 10 * px - pill.bottom, 1f)
        assertEquals(58f * px, pill.height, 1f)
        save("F19.05-sent")
    }

    @Test
    fun `F19 06 a refused file says why, and its text is still there to send`() {
        compose.setContent { AttachFlowScene(AttachFrame.Failed) }
        compose.onNodeWithText("lease-2026.pdf").assertIsDisplayed()
        compose.onNodeWithText("Too large · 48 MB of 25 MB").assertIsDisplayed()
        compose.onNodeWithText(CONTRACT_QUESTION).assertIsDisplayed()
        save("F19.06-upload-failed")
    }

    @Test
    fun `the remove control on a draft attachment says what it removes`() {
        var removed = 0
        compose.setContent {
            KargaAttachmentStrip(attachment = CONTRACT_FILE, onRemove = { removed++ })
        }
        compose.onNodeWithContentDescription("Remove attachment").performClick()
        assertEquals(1, removed)
    }
}

/** Flow 19 at 360 × 740 dp: the upload strip and its remove control stay on screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class AttachFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the upload strip keeps its name, status and remove control`() {
        compose.setContent { AttachFlowScene(AttachFrame.Uploading) }
        compose.onNodeWithText("rack.jpg").assertIsDisplayed()
        compose.onNodeWithText("Uploading · 62%").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove attachment").assertIsDisplayed()
    }
}
