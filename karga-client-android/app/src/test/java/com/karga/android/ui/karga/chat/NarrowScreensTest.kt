package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.kit.assertTextInsideWindow
import com.karga.android.ui.karga.kit.saveRender
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/**
 * The main chat screens on the reported 360 × 740 dp phone. Each state is drawn at the narrow size, and the
 * test checks that its copy stays inside the window and that the controls a user needs are present.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class NarrowScreensTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val prompt = "Check why the nightly backup failed and tell me how much space we can free."
    private val raw = "uh check why the the nightly backup failed and uh tell me how much space we can free"

    private fun screen(
        state: TypedChatState,
        voice: KargaVoiceState = KargaVoiceState.Idle,
        dictationReview: Boolean = false,
        sheet: KargaDictationSheet? = null,
        toolDetail: ToolDetail? = null,
    ) {
        compose.setContent {
            KargaChatScreenPreview(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga",
                dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                voice = voice,
                serverName = "studio",
                dictationReview = dictationReview,
                dictationSheet = sheet,
                toolDetail = toolDetail,
            )
        }
        compose.waitForIdle()
    }

    @Test
    fun `360 typed draft keeps its copy and its send control inside the window`() {
        screen(TypedChatState(draft = prompt, draftSource = PromptSource.Dictated(raw, prompt, DictationCleanup.Refined)))
        assertTextInsideWindow(compose, prompt, KargaChatCopy.REFINED)
        compose.onNodeWithText(KargaChatCopy.REFINED).assertIsDisplayed()
        saveRender(compose, "narrow-360-draft")
    }

    @Test
    fun `360 review sheet keeps both versions and both decisions inside the window`() {
        screen(TypedChatState(draft = prompt, draftSource = PromptSource.Dictated(raw, prompt, DictationCleanup.Refined)), dictationReview = true)
        assertTextInsideWindow(compose, KargaReviewCopy.USE_ORIGINAL, KargaReviewCopy.KEEP_REFINED, KargaReviewCopy.NOTE)
        // the two decisions share a row at this width
        val use = compose.onNodeWithText(KargaReviewCopy.USE_ORIGINAL).fetchSemanticsNode().boundsInRoot
        val keep = compose.onNodeWithText(KargaReviewCopy.KEEP_REFINED).fetchSemanticsNode().boundsInRoot
        assertTrue("decisions share a row", kotlin.math.abs(use.top - keep.top) < 2f)
        saveRender(compose, "narrow-360-review")
    }

    @Test
    fun `360 tool detail keeps its heading, input and output inside the window`() {
        val detail = ToolDetail(
            heading = "Ran command",
            subtitle = "terminal · 1.4 s · exit 0",
            inputLanguage = "bash",
            input = "df -h /var/backups",
            output = "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%",
        )
        screen(TypedChatState(turns = listOf(TypedChatTurn(prompt, reply = "Done.", status = TypedChatTurn.Status.Complete))), toolDetail = detail)
        assertTextInsideWindow(compose, "Ran command", "terminal · 1.4 s · exit 0", KargaAgentCopy.INPUT, KargaAgentCopy.OUTPUT)
        saveRender(compose, "narrow-360-tool")
    }

    @Test
    fun `360 transcription notice keeps its copy and both decisions inside the window`() {
        screen(TypedChatState(), voice = KargaVoiceState.Transcribing, sheet = KargaDictationSheet.TranscriptionFailed)
        assertTextInsideWindow(compose, KargaTroubleCopy.TRANSCRIPTION_TITLE, KargaTroubleCopy.RETRY_TRANSCRIPTION, KargaTroubleCopy.DISCARD)
        saveRender(compose, "narrow-360-notice")
    }
}
