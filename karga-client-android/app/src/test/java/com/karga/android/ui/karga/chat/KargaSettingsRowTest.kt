package com.karga.android.ui.karga.chat

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.debug.FrameHostActivity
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
 * The settings row on a narrow phone (360 dp, the width of the smallest phone Karga is tried on): a value gives way
 * before the label does (karga-dev #27). With a bot's model as the value, the label `Default model` was broken to one
 * character a line.
 */
@RunWith(RobolectricTestRunner::class)
// native graphics: the texts are measured with the app's font, as on a phone
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h800dp-xxxhdpi")
class KargaSettingsRowTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun row(label: String, value: String, detail: String? = null) {
        compose.setContent {
            KargaSettingsRow(icon = R.drawable.karga_chat_newchat, label = label, end = KargaSettingEnd.Value(value), detail = detail)
        }
    }

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    /**
     * The node's text is drawn whole on one line: its own line fits the node. (`maxLines = 1` hides a wrap, and
     * `hasVisualOverflow` compares the node with the box it was given, not with its text; so the text is measured.)
     */
    private fun assertWholeOnOneLine(text: String) {
        val result = layout(text)
        val line = result.multiParagraph.maxIntrinsicWidth
        assertEquals("'$text' is one line", 1, result.lineCount)
        assertFalse("'$text' is not cut", result.isLineEllipsized(0))
        assertTrue("'$text' is drawn whole: its line is ${line}px in a ${result.size.width}px node", line <= result.size.width + 1f)
    }

    /** The node's text keeps its one line and is the one cut, with an ellipsis at its end. */
    private fun assertCutWithAnEllipsis(text: String) {
        val result = layout(text)
        assertEquals("'$text' keeps its line", 1, result.lineCount)
        assertTrue("'$text' ends in an ellipsis", result.isLineEllipsized(0))
    }

    /** The node ends at the row's end: the root's right edge less the row's 16 dp padding. */
    private fun assertEndsAtTheRow(text: String) {
        val root = compose.onRoot().getBoundsInRoot()
        val end = root.right - 16.dp
        assertEquals("'$text' ends at the row's end", end.value, compose.onNodeWithText(text, useUnmergedTree = true).getBoundsInRoot().right.value, 1f)
    }

    @Test
    fun `a value as long as a bot's model is cut with an ellipsis, and the label keeps its line`() {
        row("Default model", "halogen-qwen3.8-flash-next · High")
        compose.onNodeWithText("Default model").assertIsDisplayed()
        assertWholeOnOneLine("Default model")
        assertCutWithAnEllipsis("halogen-qwen3.8-flash-next · High")
        assertEndsAtTheRow("halogen-qwen3.8-flash-next · High")
    }

    @Test
    fun `a value that fits is drawn whole, as the frames have it`() {
        row("Default model", "glm-5.3 · Medium")
        assertWholeOnOneLine("Default model")
        assertWholeOnOneLine("glm-5.3 · Medium")
        assertEndsAtTheRow("glm-5.3 · Medium")
    }

    @Test
    fun `the version's value, label and value both long, is drawn whole while it fits`() {
        row("About Karga", "0.1.13 (33621fc)")
        assertWholeOnOneLine("About Karga")
        assertWholeOnOneLine("0.1.13 (33621fc)")
        assertEndsAtTheRow("0.1.13 (33621fc)")
    }

    @Test
    fun `a value gives way to the label above a detail as well`() {
        row("Approval mode", "halogen-qwen3.8-flash-next · High", detail = "When a command looks dangerous on studio")
        assertWholeOnOneLine("Approval mode")
        assertCutWithAnEllipsis("halogen-qwen3.8-flash-next · High")
        // the detail wraps under the label, within what the value left
        assertTrue(layout("When a command looks dangerous on studio").lineCount >= 1)
        assertEndsAtTheRow("halogen-qwen3.8-flash-next · High")
    }
}
