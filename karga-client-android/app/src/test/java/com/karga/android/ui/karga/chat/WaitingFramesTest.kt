package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import com.karga.android.debug.FrameHostActivity
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.StagedAttachment
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.WaitingMessage
import com.karga.android.ui.chat.KargaChatScreen
import java.io.File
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
 * Flow 44 (F44.01–F44.08), a message that waits, on the 412 × 915 canvas (karga-dev #24, #21): the waiting line and its
 * Edit button, two waiting, a waiting picture without its cross, Edit, the composer's line shown whole, and a failed
 * tile's line wrapping to a second line. The waiting itself is TypedChatWaitingTest's.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class WaitingFramesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val px: Float get() = compose.density.density

    private val question = "Why did the nightly backup fail?"
    private val queued = "Also check the photo sync job"
    private val running = TypedChatState(
        turns = listOf(TypedChatTurn(question, status = TypedChatTurn.Status.Sending)),
        waiting = listOf(WaitingMessage(queued)),
    )

    private fun screen(state: TypedChatState, onEditQueued: (Int) -> Unit = {}) {
        compose.setContent {
            KargaChatScreen(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = emptyList(),
                dictationOn = true, onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = {},
                onSuggestion = {}, onAttach = {}, onDictate = {}, onEditQueued = onEditQueued,
            )
        }
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    /** The node's text is laid out in [lines] lines, none of it cut. */
    private fun SemanticsNodeInteraction.shownWhole(lines: Int): TextLayoutResult {
        val result = layout(text())
        assertEquals("'${text()}' wraps to $lines line(s)", lines, result.lineCount)
        assertFalse("'${text()}' is shown whole", result.hasVisualOverflow)
        return result
    }

    /** The text a `onNodeWithText` interaction was made for. */
    private fun SemanticsNodeInteraction.text(): String {
        val node = fetchSemanticsNode()
        return node.config[androidx.compose.ui.semantics.SemanticsProperties.Text].first().text
    }

    private val edit: SemanticsNodeInteraction get() = compose.onNodeWithContentDescription(KargaChatCopy.EDIT_QUEUED_MESSAGE)

    @Test
    fun `F44 01 one waiting message is the paler bubble with the clock line and Edit, and the composer asks to queue`() {
        screen(running)
        compose.onNodeWithText(queued).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.QUEUED_LINE).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.EDIT_QUEUED).assertIsDisplayed()
        // the cross is gone, and so is the old line
        compose.onNodeWithContentDescription("Take the message back").assertDoesNotExist()
        compose.onNodeWithText("Sends when the bot can take it").assertDoesNotExist()
        // W2: the busy composer's hint
        compose.onNodeWithText(KargaChatCopy.QUEUE_A_MESSAGE).assertIsDisplayed()
        compose.onNodeWithText("Steer or queue a message").assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        save("F44.01-waiting")
    }

    @Test
    fun `F44 01 the line sits under the bubble, flush right, with a 48 dp Edit target at the bubble's edge`() {
        screen(running)
        val bubble = compose.onNodeWithText(queued).fetchSemanticsNode().boundsInRoot
        val line = compose.onNodeWithText(KargaChatCopy.QUEUED_LINE).fetchSemanticsNode().boundsInRoot
        val button = edit.fetchSemanticsNode().boundsInRoot
        // the bubble's node is its text: its fill reaches 10 dp below it and 16 dp to its right (Figma `Message / User`)
        // one row under the bubble, 6 below its fill, in a target 48 high: both middles are the fill's bottom + 30
        assertEquals("the row is 6 under the bubble, in a target 48 high", bubble.bottom + 40 * px, line.center.y, 1f)
        assertEquals(button.center.y, line.center.y, 0.5f)
        // flush right: the button's right edge is the bubble's, and the button is 48 high
        assertEquals(bubble.right + 16 * px, button.right, 0.5f)
        assertEquals(48f * px, button.height, 0.5f)
        // 12 after it the Edit button, whose target is 48 high
        assertEquals(line.right + 12 * px, button.left, 1f)
        // caption, text/secondary; the label is caption strong in text/primary
        assertEquals(KargaTokenColors.textSecondary, layout(KargaChatCopy.QUEUED_LINE).layoutInput.style.color)
        assertEquals(FontWeight.Medium, layout(KargaChatCopy.EDIT_QUEUED).layoutInput.style.fontWeight)
        assertEquals(KargaTokenColors.textPrimary, layout(KargaChatCopy.EDIT_QUEUED).layoutInput.style.color)
    }

    @Test
    fun `F44 02 two waiting messages stack, the oldest highest, each with its line and Edit`() {
        screen(running.copy(waiting = listOf(WaitingMessage("second"), WaitingMessage("third"))))
        val oldest = compose.onNodeWithText("second").fetchSemanticsNode().boundsInRoot
        val newest = compose.onNodeWithText("third").fetchSemanticsNode().boundsInRoot
        val bubble = compose.onNodeWithText(question).fetchSemanticsNode().boundsInRoot
        assertTrue("the oldest waits under the turn", bubble.bottom < oldest.top)
        assertTrue("the newest waits under the oldest", oldest.bottom < newest.top)
        compose.onAllNodesWithText(KargaChatCopy.QUEUED_LINE).assertCountEquals(2)
        compose.onAllNodesWithContentDescription(KargaChatCopy.EDIT_QUEUED_MESSAGE).assertCountEquals(2)
        save("F44.02-two-waiting")
    }

    @Test
    fun `F44 03 a waiting picture is the pill above the bubble, without its cross`() {
        val picture = KargaAttachment("rack.jpg", "2.4 MB", KargaAttachKind.Image, KargaAttachState.Ready)
        screen(running.copy(waiting = listOf(WaitingMessage("What's wrong with this rack?", staged = listOf(StagedAttachment(1, picture, ref = null))))))
        compose.onNodeWithText("rack.jpg").assertIsDisplayed()
        compose.onNodeWithText("2.4 MB").assertIsDisplayed()
        compose.onNodeWithTag(SENT_ATTACHMENT_TAG).assertIsDisplayed()
        val pill = compose.onNodeWithTag(SENT_ATTACHMENT_TAG).fetchSemanticsNode().boundsInRoot
        val bubble = compose.onNodeWithText("What's wrong with this rack?").fetchSemanticsNode().boundsInRoot
        assertTrue("the pill sits above the bubble", pill.bottom < bubble.top)
        assertEquals("flush right, as the bubble", bubble.right + 16 * px, pill.right, 0.5f)
        assertEquals("the pill is the sent attachment's: 58 high", 58f * px, pill.height, 1f)
        // a queued picture leaves with its message, so it has no cross of its own
        compose.onAllNodesWithContentDescription(KargaAttachCopy.REMOVE).assertCountEquals(0)
        compose.onNodeWithText(KargaChatCopy.QUEUED_LINE).assertIsDisplayed()
        save("F44.03-waiting-picture")
    }

    @Test
    fun `F44 06 Edit gives that waiting message back`() {
        val edited = mutableListOf<Int>()
        screen(running.copy(waiting = listOf(WaitingMessage("second"), WaitingMessage("third"))), onEditQueued = { edited += it })
        val buttons = compose.onAllNodesWithContentDescription(KargaChatCopy.EDIT_QUEUED_MESSAGE)
        buttons[0].performClick()
        buttons[1].performClick()
        // one button per waiting message, each naming its own
        assertEquals(2, edited.size)
        assertEquals(setOf(0, 1), edited.toSet())
        save("F44.06-edit")
    }

    @Test
    fun `F44 07 the line about the composer is the plain notice, shown whole`() {
        val turn = TypedChatTurn(question, reply = "The backup disk is full.", status = TypedChatTurn.Status.Complete)
        screen(TypedChatState(turns = listOf(turn), draft = "What's wrong with this rack?", composerNote = KargaChatCopy.ATTACH_FAILED_NOTE))
        compose.onNodeWithText(KargaChatCopy.ATTACH_FAILED_NOTE).assertIsDisplayed().shownWhole(lines = 2)
        // nothing to open: it is not Hermes' notice with a chevron, and not a warning
        compose.onNodeWithText(KargaChatCopy.ATTACH_FAILED_NOTE).assertHasNoClickAction()
        assertEquals(KargaTokenColors.textSecondary, layout(KargaChatCopy.ATTACH_FAILED_NOTE).layoutInput.style.color)
        // under the last turn, over the composer's draft
        val notice = compose.onNodeWithText(KargaChatCopy.ATTACH_FAILED_NOTE).fetchSemanticsNode().boundsInRoot
        val reply = compose.onNodeWithText("The backup disk is full.").fetchSemanticsNode().boundsInRoot
        val draft = compose.onNodeWithText("What's wrong with this rack?").fetchSemanticsNode().boundsInRoot
        assertTrue(reply.bottom < notice.top && notice.bottom < draft.top)
        save("F44.07-attach-failed")
    }

    @Test
    fun `F44 08 a failed picture's line wraps to a second line instead of being cut`() {
        val failed = KargaAttachment("rack.jpg", "2.4 MB", KargaAttachKind.Image, KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN))
        screen(TypedChatState(draft = "What's wrong with this rack?", staged = listOf(StagedAttachment(1, failed, ref = null))))
        compose.onNodeWithText(KargaChatCopy.ATTACH_AGAIN).assertIsDisplayed()
        val line = compose.onNodeWithText(KargaChatCopy.ATTACH_AGAIN).shownWhole(lines = 2)
        // the frame's break: "... Attach it again, or" and then "remove it."
        assertEquals("remove it.", line.layoutInput.text.text.substring(line.getLineStart(1), line.getLineEnd(1)))
        compose.onNodeWithText("What's wrong with this rack?").assertIsDisplayed()
        save("F44.08-picture-not-sent")
    }

    @Test
    fun `a waiting message without an Edit handler shows the line and no button`() {
        compose.setContent { KargaUserMessage(text = queued, waits = true) }
        compose.onNodeWithText(KargaChatCopy.QUEUED_LINE).assertIsDisplayed()
        compose.onAllNodesWithContentDescription(KargaChatCopy.EDIT_QUEUED_MESSAGE).assertCountEquals(0)
    }
}
