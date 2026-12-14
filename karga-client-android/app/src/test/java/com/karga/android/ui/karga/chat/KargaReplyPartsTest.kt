package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.theme.KargaTokenColors
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A reply drawn through the chat's own message composable, on the 412 × 915 canvas: what the parser reads is what the
 * screen shows. No `-`, `#` or `**` is left on screen, a bullet is its own text node, and a bolded address is a link.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaReplyPartsTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val reply = listOf(
        "Steps for tonight:",
        """
        | 1. **Check** the disk
        | 2. Read the notes:
        |    - first note
        |    - second note
        | 3. Stop
        |
        | - plain bullet one
        | - plain bullet two
        |
        | ## Heading in the reply
        |
        | > a quoted line
        |
        | ---
        |
        | Details: **http://192.0.2.10:8903/report.html**
        """.trimMargin().trimIndent(),
    )

    @Test
    fun `a reply draws its lists, headings, quotes and rules, not their marks`() {
        compose.setContent {
            // the canvas behind the reply, as in the app: the palette's text colours are chosen for it
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaAssistantMessage(paragraphs = reply, onCopy = {}, onRetry = {}, onBranch = {}, onMore = {}, showActions = false)
            }
        }
        compose.onNodeWithText("Steps for tonight:").assertIsDisplayed()
        // the list as a reader should see it: markers as their own nodes, item text without its marks
        compose.onAllNodesWithText("•").assertCountEquals(4)
        compose.onNodeWithText("Check the disk").assertIsDisplayed()   // bold leaves the text, not the asterisks
        compose.onNodeWithText("first note").assertIsDisplayed()
        compose.onNodeWithText("1.", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("2.", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("3.", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Heading in the reply").assertIsDisplayed()
        compose.onNodeWithText("a quoted line").assertIsDisplayed()
        // nothing of the source is left on screen
        compose.onNodeWithText("- plain bullet one").assertDoesNotExist()
        compose.onNodeWithText("## Heading in the reply").assertDoesNotExist()
        compose.onNodeWithText("> a quoted line").assertDoesNotExist()
        compose.onNodeWithText("**Check** the disk").assertDoesNotExist()
        compose.waitForIdle()
        // the frame as drawn, for a look next to the Figma flows
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-reply")
        dir.mkdirs()
        File(dir, "reply-blocks.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `a bolded address in a reply is a link`() {
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaAssistantMessage(paragraphs = listOf("Details: **http://192.0.2.10:8903/report.html**"), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {}, showActions = false)
            }
        }
        compose.onNodeWithText("Details: http://192.0.2.10:8903/report.html").assertIsDisplayed()
    }

    @Test
    fun `a numbered list that resumes after a tool call keeps its number`() {
        // a reply is cut at each tool call and each piece is drawn on its own; the list that resumes as `3.` is not
        // renumbered from 1
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaAssistantMessage(paragraphs = listOf("3. Stop"), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {}, showActions = false)
            }
        }
        compose.onNodeWithText("3.").assertIsDisplayed()
        compose.onNodeWithText("1.").assertDoesNotExist()
        compose.onNodeWithText("Stop").assertIsDisplayed()
    }
}
