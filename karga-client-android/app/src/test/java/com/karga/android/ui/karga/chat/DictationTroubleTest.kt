package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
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
import com.karga.android.ui.karga.chat.KargaVoiceState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/** Flow 09 when dictation has trouble: F09.01 not refined, F09.02 transcription failed, F09.03 mic off, F09.04 speech outage. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DictationTroubleTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val raw = "uh check why the the nightly backup failed and uh tell me how much space we can free"

    private class Taps {
        var retryRefinement = 0
        var retrySpeech = 0
        var retry = 0
        var discard = 0
        var settings = 0
        var notNow = 0
    }

    private fun screen(
        state: TypedChatState,
        taps: Taps = Taps(),
        voice: KargaVoiceState = KargaVoiceState.Idle,
        sheet: KargaDictationSheet? = null,
        speech: KargaSpeech = KargaSpeech.Ready,
    ) {
        compose.setContent {
            KargaChatScreenPreview(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga",
                dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                voice = voice,
                serverName = "studio",
                onRetryRefinement = { taps.retryRefinement++ },
                speech = speech,
                onRetrySpeech = { taps.retrySpeech++ },
                dictationSheet = sheet,
                onDictationRetry = { taps.retry++ },
                onDictationDiscard = { taps.discard++ },
                onOpenSettings = { taps.settings++ },
                onNotNow = { taps.notNow++ },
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

    /** The mic and send controls are named by content description, not text. */
    private fun countDescribed(description: String): Int {
        compose.waitForIdle()
        return compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().size
    }

    @Test
    fun `F09 01 not refined draft shows the warning chip and keeps the raw text`() {
        val taps = Taps()
        screen(TypedChatState(draft = raw, draftSource = PromptSource.Dictated(raw, null, DictationCleanup.NotRefined)), taps)
        compose.onNodeWithText(raw).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.NOT_REFINED_RETRY).assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, taps.retryRefinement)
        assertEquals(0, countText(KargaChatCopy.REFINED))
        assertEquals(0, countText(KargaChatCopy.ORIGINAL))
        save("F09.01-not-refined")
    }

    @Test
    fun `F09 02 transcription failed shows the notice over the transcribing composer`() {
        val taps = Taps()
        screen(
            TypedChatState(),
            taps,
            voice = KargaVoiceState.Transcribing,
            sheet = KargaDictationSheet.TranscriptionFailed,
        )
        compose.onNodeWithText(KargaVoiceCopy.TRANSCRIBING).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.TRANSCRIPTION_TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.TRANSCRIPTION_BODY).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.RETRY_TRANSCRIPTION).performClick()
        compose.onNodeWithText(KargaTroubleCopy.DISCARD).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.retry)
        assertEquals(1, taps.discard)
        save("F09.02-transcription-failed")
    }

    @Test
    fun `F09 03 mic off shows the settings notice and Not now dismisses it without opening settings`() {
        val taps = Taps()
        screen(TypedChatState(), taps, sheet = KargaDictationSheet.MicDenied)
        compose.onNodeWithText(KargaTroubleCopy.MIC_TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.MIC_BODY).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.OPEN_SETTINGS).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.NOT_NOW).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.notNow)
        assertEquals(0, taps.settings)
        save("F09.03-mic-denied")
    }

    @Test
    fun `F09 04 speech outage shows the banner and an unmicked composer`() {
        val taps = Taps()
        screen(TypedChatState(), taps, speech = KargaSpeech.Unavailable)
        compose.onNodeWithText("Dictation is unavailable: the speech endpoint on studio isn't responding.").assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.RETRY).performClick()
        compose.waitForIdle()
        assertEquals(1, taps.retrySpeech)
        // no dictate control while speech is unavailable; send is shown but disabled on an empty draft
        assertEquals(0, countDescribed(KargaChatCopy.DICTATE))
        compose.onNodeWithContentDescription(KargaChatCopy.SEND).assertIsDisplayed()
        save("F09.04-speech-outage")
    }

    @Test
    fun `without a flag no trouble UI shows`() {
        screen(TypedChatState())
        assertEquals(0, countText(KargaTroubleCopy.TRANSCRIPTION_TITLE))
        assertEquals(0, countText(KargaTroubleCopy.MIC_TITLE))
        assertEquals(0, countText(KargaChatCopy.NOT_REFINED_RETRY))
        assertEquals(1, countDescribed(KargaChatCopy.DICTATE))
    }
}
