package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.karga.android.debug.CLARIFY_ANSWER
import com.karga.android.debug.CLARIFY_OPTIONS
import com.karga.android.debug.CLARIFY_QUESTION
import com.karga.android.debug.ClarifyFlowScene
import com.karga.android.debug.ClarifyFrame
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 12 (F12.01–F12.03) on the 412 × 915 canvas: the frames, the selection rules, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ClarifyFramesTest {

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
    fun `F12 01 the question shows its options, the hint and both actions`() {
        compose.setContent { ClarifyFlowScene(ClarifyFrame.Question) }
        compose.onNodeWithText("Hermes has a question").assertIsDisplayed()
        compose.onNodeWithText("1 of 1").assertIsDisplayed()
        compose.onNodeWithText(CLARIFY_QUESTION).assertIsDisplayed()
        compose.onNodeWithText("Pick one").assertIsDisplayed()
        CLARIFY_OPTIONS.forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Other (type your answer)").assertIsDisplayed()
        compose.onNodeWithText("Skip").assertIsDisplayed()
        compose.onNodeWithText("Confirm and continue").assertIsDisplayed()
        save("F12.01-clarify-question")
    }

    /** F16.04 is the question that a notification opens: the same frame as F12.01, so it reuses that scene. */
    @Test
    fun `F16 04 the question a notification opens is the F12 01 frame`() {
        compose.setContent { ClarifyFlowScene(ClarifyFrame.Question) }
        compose.onNodeWithText("Hermes has a question").assertIsDisplayed()
        compose.onNodeWithText(CLARIFY_QUESTION).assertIsDisplayed()
        save("F16.04-opens-question")
    }

    @Test
    fun `F12 02 own answer shows the typed answer in the Other row`() {
        compose.setContent { ClarifyFlowScene(ClarifyFrame.OwnAnswer) }
        compose.onNodeWithText(CLARIFY_ANSWER).assertIsDisplayed()
        compose.onNodeWithText("Confirm and continue").assertIsDisplayed()
        save("F12.02-clarify-own-answer")
    }

    @Test
    fun `F12 03 answered shows the answer and the tool that ran, with no buttons`() {
        compose.setContent { ClarifyFlowScene(ClarifyFrame.Answered) }
        compose.onNodeWithText("Answered").assertIsDisplayed()
        compose.onNodeWithText(CLARIFY_ANSWER).assertIsDisplayed()
        compose.onNodeWithText("Editing file").assertIsDisplayed()
        compose.onNodeWithText("/etc/restic/retention.conf").assertIsDisplayed()
        compose.onAllNodesWithText("Confirm and continue").assertCountEquals(0)
        save("F12.03-clarify-answered")
    }

    @Test
    fun `Confirm does nothing until a choice is made, then sends it`() {
        val selection = mutableStateOf<KargaClarifySelection?>(null)
        var confirmed = 0
        var skipped = 0
        compose.setContent {
            KargaClarifyCard(
                question = CLARIFY_QUESTION,
                options = CLARIFY_OPTIONS,
                selection = selection.value,
                otherText = "",
                onSelect = { selection.value = it },
                onOtherText = {},
                onSkip = { skipped++ },
                onConfirm = { confirmed++ },
            )
        }
        compose.onNodeWithText("Confirm and continue").performClick()
        assertEquals(0, confirmed)
        compose.onNodeWithText("Keep the last 30 daily").performClick()
        assertEquals(KargaClarifySelection.Option(1), selection.value)
        compose.onNodeWithText("Confirm and continue").performClick()
        compose.onNodeWithText("Skip").performClick()
        assertEquals(1 to 1, confirmed to skipped)
    }

    @Test
    fun `the own answer needs text before Confirm sends it`() {
        val selection = mutableStateOf<KargaClarifySelection?>(null)
        val other = mutableStateOf("")
        var confirmed = 0
        compose.setContent {
            KargaClarifyCard(
                question = CLARIFY_QUESTION,
                options = CLARIFY_OPTIONS,
                selection = selection.value,
                otherText = other.value,
                onSelect = { selection.value = it },
                onOtherText = { other.value = it },
                onSkip = {},
                onConfirm = { confirmed++ },
            )
        }
        compose.onNodeWithText("Other (type your answer)").performClick()
        assertEquals(KargaClarifySelection.Other, selection.value)
        compose.onNodeWithText("Confirm and continue").performClick()
        assertEquals(0, confirmed)
        compose.onNodeWithTag(OTHER_FIELD_TAG).performTextInput(CLARIFY_ANSWER)
        assertEquals(CLARIFY_ANSWER, other.value)
        compose.onNodeWithText("Confirm and continue").performClick()
        assertEquals(1, confirmed)
    }

    @Test
    fun `a long option grows its row instead of running into the next one`() {
        // V, 2026-12-02: a choice that ran past one line was drawn over the next one, every row held at 56 dp
        val long = "Everything I can do from here: the sent picture's pill when a chat is reopened, the setup banner " +
            "pushed off a 24-row terminal, and the installer on clean machines; then comment on and close all six issues"
        val short = "Keep the last 30 daily"
        val selection = mutableStateOf<KargaClarifySelection?>(null)
        compose.setContent {
            KargaClarifyCard(
                question = CLARIFY_QUESTION,
                options = listOf(long, short),
                selection = selection.value,
                otherText = "",
                onSelect = { selection.value = it },
                onOtherText = {},
                onSkip = {},
                onConfirm = {},
            )
        }
        val grown = compose.onNodeWithText(long).getBoundsInRoot()
        val next = compose.onNodeWithText(short).getBoundsInRoot()
        val grownHeight = grown.bottom - grown.top
        // 16 dp of air, two or more lines of 24, 16 dp of air: the frame's one-line geometry, one line taller
        assertTrue("a wrapped option grows its row ($grownHeight)", grownHeight >= 80.dp)
        assertTrue("the next option starts below the grown row (${next.top} < ${grown.bottom})", next.top >= grown.bottom)
        compose.onNodeWithText(short).assertHeightIsEqualTo(56.dp)
        compose.onNodeWithText(long).performClick()
        assertEquals(KargaClarifySelection.Option(0), selection.value)
        save("F12.01-clarify-long-option")
    }
}

/** Flow 12 at 360 × 740 dp: the actions stay on screen beside each other. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class ClarifyFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the question keeps Skip and Confirm on screen`() {
        compose.setContent { ClarifyFlowScene(ClarifyFrame.Question) }
        compose.onNodeWithText("Skip").assertIsDisplayed()
        compose.onNodeWithText("Confirm and continue").assertIsDisplayed()
    }
}
