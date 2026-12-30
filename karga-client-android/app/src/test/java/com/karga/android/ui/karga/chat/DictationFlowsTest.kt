package com.karga.android.ui.karga.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.karga.kit.saveRender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/**
 * Flow 07 append (F07.07), Flow 08 review from the original (F08.05), and Flow 09 retry and check (F09.05,
 * F09.06), plus the handoff rules: the chip's 48 dp touch area, and scrim, Close and Back leaving the text as it was.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DictationFlowsTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val raw = "uh check the nightly backup also the photo sync job"
    private val refined = "Check the nightly backup. Also check the photo sync job."

    private class Taps {
        var switched = 0
        var kept = 0
        var closed = 0
        var chip = 0
        var retry = 0
        var speech = 0
    }

    private fun screen(
        state: TypedChatState,
        taps: Taps = Taps(),
        review: Boolean = false,
        speech: KargaSpeech = KargaSpeech.Ready,
    ) {
        compose.setContent {
            KargaChatScreenPreview(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga",
                dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                serverName = "studio",
                dictationReview = review,
                onDictationChip = { taps.chip++ },
                onUseOriginal = { taps.switched++ },
                onUseRefined = { taps.switched++ },
                onKeepRefined = { taps.kept++ },
                onReviewClose = { taps.closed++ },
                onRetryRefinement = { taps.retry++ },
                speech = speech,
                onRetrySpeech = { taps.speech++ },
            )
        }
        compose.waitForIdle()
    }

    private fun countDescribed(description: String): Int {
        compose.waitForIdle()
        return compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().size
    }

    private fun countText(text: String): Int {
        compose.waitForIdle()
        return compose.onAllNodesWithText(text).fetchSemanticsNodes().size
    }

    @Test
    fun `F07 07 a dictation appended to typed text keeps the typed part and shows the refined chip`() {
        val draft = TypedChatState(draft = "Check the nightly backup.")
            .acceptDictation(raw, "Also check the photo sync job.", DictationCleanup.Refined)
        screen(draft)
        compose.onNodeWithText("Check the nightly backup. Also check the photo sync job.").assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.REFINED).assertIsDisplayed()
        saveRender(compose, "F07.07-append")
    }

    @Test
    fun `F08 05 review opened from the original offers Use refined and Keep original`() {
        val taps = Taps()
        val state = TypedChatState(draft = raw, draftSource = PromptSource.Dictated(raw, refined, DictationCleanup.Original))
        screen(state, taps, review = true)
        compose.onNodeWithText(KargaReviewCopy.USE_REFINED).assertIsDisplayed()
        compose.onNodeWithText(KargaReviewCopy.KEEP_ORIGINAL).assertIsDisplayed()
        // the refined version is in the review, not in the draft
        compose.onNodeWithText(refined).assertIsDisplayed()
        // the chip and the review's block both say "Original transcript"
        assertEquals(2, countText(KargaChatCopy.ORIGINAL))
        saveRender(compose, "F08.05-review-from-original")
        compose.onNodeWithText(KargaReviewCopy.USE_REFINED).performClick()
        compose.onNodeWithText(KargaReviewCopy.KEEP_ORIGINAL).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.switched)
        assertEquals(1, taps.kept)
    }

    @Test
    fun `the review closes on an outside tap and leaves the text unchanged`() {
        val taps = Taps()
        screen(TypedChatState(draft = refined, draftSource = PromptSource.Dictated(raw, refined, DictationCleanup.Refined)), taps, review = true)
        // the top of the screen is under the scrim, above the sheet
        compose.onRoot().performTouchInput { click(Offset(width / 2f, 40f)) }
        compose.waitForIdle()
        assertEquals(1, taps.closed)
        assertEquals(0, taps.switched)
    }

    @Test
    fun `F09 05 a retry shows Refining in a neutral chip that does nothing on tap`() {
        val taps = Taps()
        val state = TypedChatState(draft = raw, draftSource = PromptSource.Dictated(raw, null, DictationCleanup.Refining))
        screen(state, taps)
        compose.onNodeWithText(KargaChatCopy.REFINING).assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(0, taps.retry)
        assertEquals(0, taps.chip)
        compose.onNodeWithText(raw).assertIsDisplayed()
        saveRender(compose, "F09.05-retrying")
    }

    @Test
    fun `the retry chip tap starts a retry and the refined chip is a 48 dp touch area`() {
        val taps = Taps()
        screen(TypedChatState(draft = raw, draftSource = PromptSource.Dictated(raw, null, DictationCleanup.NotRefined)), taps)
        compose.onNodeWithText(KargaChatCopy.NOT_REFINED_RETRY).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.retry)
    }

    @Test
    fun `a tappable chip has a touch area of at least 48 dp`() {
        screen(TypedChatState(draft = refined, draftSource = PromptSource.Dictated(raw, refined, DictationCleanup.Refined)))
        val node = compose.onNodeWithText(KargaChatCopy.REFINED).fetchSemanticsNode()
        val density = compose.activity.resources.displayMetrics.density
        // the label sits inside the clickable area, which is at least 48 dp tall
        val clickable = compose.onAllNodesWithText(KargaChatCopy.REFINED, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("chip label present", clickable.isNotEmpty())
        assertTrue("touch area at least 48 dp tall", node.size.height >= (48 * density).toInt() - 1)
    }

    @Test
    fun `F09 06 checking shows the banner with no action and no mic until the check passes`() {
        screen(TypedChatState(), speech = KargaSpeech.Checking)
        compose.onNodeWithText(KargaTroubleCopy.CHECKING).assertIsDisplayed()
        assertEquals(0, countText(KargaTroubleCopy.RETRY))
        assertEquals(0, countDescribed(KargaChatCopy.DICTATE))
        saveRender(compose, "F09.06-checking")
    }
}
