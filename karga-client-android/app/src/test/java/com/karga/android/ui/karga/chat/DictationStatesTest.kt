package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/** Flow 07–08 dictated text: F07.05 / F08.01 refined draft, F08.02 review, F08.03 original, F07.06 / F08.04 sent. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DictationStatesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val refinedText = "Check why the nightly backup failed and tell me how much space we can free."
    private val rawText = "uh check why the the nightly backup failed and uh tell me how much space we can free"
    private val refined = PromptSource.Dictated(original = rawText, refinedText = refinedText, cleanup = DictationCleanup.Refined)
    private val original = PromptSource.Dictated(original = rawText, refinedText = refinedText, cleanup = DictationCleanup.Original)

    private class Taps {
        var chip = 0
        var useOriginal = 0
        var keepRefined = 0
        var close = 0
    }

    private fun screen(
        state: TypedChatState,
        taps: Taps = Taps(),
        dictationReview: Boolean = false,
    ) {
        compose.setContent {
            KargaChatScreenPreview(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga",
                dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                onDictationChip = { taps.chip++ },
                dictationReview = dictationReview,
                serverName = "studio",
                onUseOriginal = { taps.useOriginal++ },
                onKeepRefined = { taps.keepRefined++ },
                onReviewClose = { taps.close++ },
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

    private fun countText(text: String): Int {
        compose.waitForIdle()
        return compose.onAllNodesWithText(text).fetchSemanticsNodes().size
    }

    @Test
    fun `F07 05 draft from dictation shows the refined chip above the composer`() {
        screen(TypedChatState(draft = refinedText, draftSource = refined))
        compose.onNodeWithText(refinedText).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.REFINED).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaChatCopy.SEND).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaChatCopy.DICTATE).assertIsDisplayed()
        save("F07.05-draft")
    }

    @Test
    fun `the refined chip opens the review on tap`() {
        val taps = Taps()
        screen(TypedChatState(draft = refinedText, draftSource = refined), taps)
        compose.onNodeWithText(KargaChatCopy.REFINED).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.chip)
    }

    @Test
    fun `F08 02 review shows both versions and the two decisions`() {
        screen(TypedChatState(draft = refinedText, draftSource = refined), dictationReview = true)
        compose.onNodeWithText(KargaReviewCopy.TITLE).assertIsDisplayed()
        compose.onNodeWithText("Transcribed and refined on studio").assertIsDisplayed()
        compose.onNodeWithText(rawText).assertIsDisplayed()
        compose.onNodeWithText(KargaReviewCopy.NOTE).assertIsDisplayed()
        compose.onNodeWithText(KargaReviewCopy.USE_ORIGINAL).assertIsDisplayed()
        compose.onNodeWithText(KargaReviewCopy.KEEP_REFINED).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaReviewCopy.CLOSE).assertIsDisplayed()
        // the chip and the review's Refined block both say "Refined"
        assertEquals(2, countText(KargaChatCopy.REFINED))
        save("F08.02-review")
    }

    @Test
    fun `review decisions reach their callbacks`() {
        val taps = Taps()
        screen(TypedChatState(draft = refinedText, draftSource = refined), taps, dictationReview = true)
        compose.onNodeWithText(KargaReviewCopy.USE_ORIGINAL).performClick()
        compose.onNodeWithText(KargaReviewCopy.KEEP_REFINED).performClick()
        compose.onNodeWithContentDescription(KargaReviewCopy.CLOSE).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.useOriginal)
        assertEquals(1, taps.keepRefined)
        assertEquals(1, taps.close)
    }

    @Test
    fun `the review does not open for a typed draft`() {
        screen(TypedChatState(draft = refinedText), dictationReview = true)
        assertEquals(0, countText(KargaReviewCopy.USE_ORIGINAL))
    }

    @Test
    fun `F08 03 original shows the neutral original chip and the raw text`() {
        val taps = Taps()
        screen(TypedChatState(draft = rawText, draftSource = original), taps)
        compose.onNodeWithText(rawText).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.ORIGINAL).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.ORIGINAL).performClick()
        compose.waitForIdle()
        // the original chip reopens the review (F08.05)
        assertEquals(1, taps.chip)
        assertEquals(0, countText(KargaChatCopy.REFINED))
        save("F08.03-original")
    }

    @Test
    fun `F07 06 sent refined turn shows its provenance and the busy composer`() {
        val turn = TypedChatTurn(refinedText, status = TypedChatTurn.Status.Sending, source = refined)
        screen(TypedChatState(turns = listOf(turn)))
        compose.onNodeWithText(refinedText).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.DICTATED_REFINED).assertIsDisplayed()
        compose.onNodeWithContentDescription("Thinking").assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.QUEUE_A_MESSAGE).assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        assertEquals(0, countText(KargaChatCopy.REFINED))
        save("F07.06-sent")
    }

    @Test
    fun `F08 04 sent original turn names the original and drops the chip`() {
        val turn = TypedChatTurn(rawText, status = TypedChatTurn.Status.Sending, source = original)
        screen(TypedChatState(turns = listOf(turn)))
        compose.onNodeWithText(rawText).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.DICTATED_ORIGINAL).assertIsDisplayed()
        compose.onNodeWithContentDescription("Thinking").assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        assertEquals(0, countText(KargaChatCopy.ORIGINAL))
        save("F08.04-sent")
    }

    @Test
    fun `typed draft shows no chip and typed turn shows no provenance`() {
        screen(TypedChatState(draft = refinedText))
        compose.onNodeWithText(refinedText).assertIsDisplayed()
        assertEquals(0, countText(KargaChatCopy.REFINED))
        assertEquals(0, countText(KargaChatCopy.ORIGINAL))
        assertTrue(countText(KargaChatCopy.DICTATED_REFINED) == 0 && countText(KargaChatCopy.DICTATED_ORIGINAL) == 0)
    }
}
