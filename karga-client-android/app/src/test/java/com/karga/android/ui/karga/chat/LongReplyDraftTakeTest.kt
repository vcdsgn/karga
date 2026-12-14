package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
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

/** Flow 31 (read a long reply), Flow 32 (recover a dictation take) and Flow 33 (full-screen composer). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class LongReplyDraftTakeTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val longDraft = "Review the nightly backup and photo sync before the next run. Start with a dry run and don't delete " +
        "any snapshots.\n\nCheck free space on the backup disk and tell me which folders were skipped. If something " +
        "couldn't be copied, explain what to check next.\n\nPut the checks I can run safely first."

    private var sends = 0

    private fun screen(
        initial: TypedChatState,
        voice: KargaVoiceState = KargaVoiceState.Idle,
        notice: KargaTakeNotice? = null,
        sheet: KargaDictationSheet? = null,
    ) {
        var state by mutableStateOf(initial)
        current = { state }
        replace = { state = it }
        compose.setContent {
            KargaChatScreen(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = emptyList(),
                dictationOn = true, onDraftChange = { state = state.copy(draft = it) }, onSend = { sends++ },
                onNewChat = {}, onMenu = {}, onModel = {}, onSuggestion = {}, onAttach = {}, onDictate = {},
                voice = voice, takeNotice = notice, dictationSheet = sheet, serverName = "studio",
                greeting = "What should Hermes do?",
            )
        }
    }

    private var current: () -> TypedChatState = { TypedChatState() }
    private var replace: (TypedChatState) -> Unit = {}

    private fun shown(text: String): Boolean {
        compose.waitForIdle()
        return compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f31-33")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F33 01 a long draft offers Expand draft and a short one does not`() {
        screen(TypedChatState(draft = "Check the backup"))
        assertFalse(shown(KargaLongDraftCopy.EXPAND_DRAFT))
        replace(TypedChatState(draft = longDraft))
        assertTrue(shown(KargaLongDraftCopy.EXPAND_DRAFT))
        save("F33.01-expand-inline-draft")
    }

    @Test
    fun `F33 02 and 03 the full-screen editor edits the same draft and Back keeps it without sending`() {
        screen(TypedChatState(draft = longDraft))
        compose.onNodeWithText(KargaLongDraftCopy.EXPAND_DRAFT).performClick()
        compose.onNodeWithText(KargaLongDraftCopy.EDIT_DRAFT).assertIsDisplayed()
        compose.onNodeWithText(KargaLongDraftCopy.MESSAGE).assertIsDisplayed()
        compose.onNodeWithText(KargaLongDraftCopy.SEND).assertIsDisplayed()
        save("F33.02-edit-full-screen")

        compose.onNodeWithContentDescription(KargaLongDraftCopy.BACK_TO_CHAT).performClick()
        assertFalse("back returns to the chat", shown(KargaLongDraftCopy.EDIT_DRAFT))
        assertEquals("the draft is kept", longDraft, current().draft)
        assertEquals("nothing was sent", 0, sends)
        assertTrue(shown(KargaLongDraftCopy.EXPAND_DRAFT))
    }

    @Test
    fun `F33 02 Send in the editor sends once and returns to the chat`() {
        screen(TypedChatState(draft = longDraft))
        compose.onNodeWithText(KargaLongDraftCopy.EXPAND_DRAFT).performClick()
        compose.onNodeWithText(KargaLongDraftCopy.SEND).performClick()
        assertEquals(1, sends)
        assertFalse(shown(KargaLongDraftCopy.EDIT_DRAFT))
    }

    @Test
    fun `F32 the recorder's offline and saved-take states map to their banners`() {
        val offline = com.karga.android.stt.SttController.VoiceState.Recording(offline = true).toKargaDictationUi(KargaSpeech.Ready)
        assertEquals(KargaTakeNotice.StillRecording, offline.takeNotice)
        val saved = com.karga.android.stt.SttController.VoiceState.Transcribing("", savedTake = true).toKargaDictationUi(KargaSpeech.Ready)
        assertEquals(KargaTakeNotice.UsingSavedTake, saved.takeNotice)
        val live = com.karga.android.stt.SttController.VoiceState.Recording().toKargaDictationUi(KargaSpeech.Ready)
        assertEquals(null, live.takeNotice)
        assertTrue(offersExpandDraft(EXPAND_DRAFT_AT_LINES))
        assertFalse(offersExpandDraft(EXPAND_DRAFT_AT_LINES - 1))
    }

    @Test
    fun `F32 02 a take recording through a lost connection says the recording is safe`() {
        screen(
            TypedChatState(),
            voice = KargaVoiceState.Recording("0:34", List(32) { 0.5f }),
            notice = KargaTakeNotice.StillRecording,
        )
        compose.onNodeWithText("Connection lost. Still recording on this phone.").assertIsDisplayed()
        save("F32.02-recording-offline")
    }

    @Test
    fun `F32 03 the saved take is being transcribed`() {
        screen(TypedChatState(), voice = KargaVoiceState.Transcribing, notice = KargaTakeNotice.UsingSavedTake)
        compose.onNodeWithText("Using the full recording from this phone.").assertIsDisplayed()
        save("F32.03-transcribing-saved-take")
    }

    @Test
    fun `F32 04 the failure sheet retries the same recording`() {
        screen(TypedChatState(), voice = KargaVoiceState.Transcribing, sheet = KargaDictationSheet.TranscriptionFailed)
        compose.onNodeWithText(KargaTroubleCopy.TRANSCRIPTION_TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.TRANSCRIPTION_BODY).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.RETRY_TRANSCRIPTION).assertIsDisplayed()
        compose.onNodeWithText(KargaTroubleCopy.DISCARD).assertIsDisplayed()
        save("F32.04-retry-saved-take")
    }

    @Test
    fun `F31 reading above a running reply offers Jump to latest, which follows it again`() {
        val reply = (1..60).joinToString("\n\n") { "Paragraph $it of a long answer about the nightly backup." }
        screen(TypedChatState(turns = listOf(TypedChatTurn("Why did the nightly backup fail?", reply = reply))))
        assertFalse("at the latest edge there is nothing to jump to", shown(KargaLongDraftCopy.JUMP_TO_LATEST))

        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        assertTrue("reading above the newest line", shown(KargaLongDraftCopy.JUMP_TO_LATEST))
        save("F31.02-reading-above")

        compose.onNodeWithText(KargaLongDraftCopy.JUMP_TO_LATEST).performClick()
        compose.mainClock.advanceTimeBy(2_000)
        assertFalse("back at the latest edge", shown(KargaLongDraftCopy.JUMP_TO_LATEST))
    }

    @Test
    fun `F31 02 text the reader is looking at stays where it is while the reply grows below it`() {
        fun reply(n: Int) = (1..n).joinToString("\n\n") { "Paragraph $it of a long answer about the nightly backup." }
        screen(TypedChatState(turns = listOf(TypedChatTurn("Why did the nightly backup fail?", reply = reply(60)))))
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        val watched = "Paragraph 40 of a long answer about the nightly backup."
        val before = compose.onAllNodesWithText(watched).fetchSemanticsNodes().single().boundsInRoot.top
        replace(TypedChatState(turns = listOf(TypedChatTurn("Why did the nightly backup fail?", reply = reply(80)))))
        compose.waitForIdle()
        val after = compose.onAllNodesWithText(watched).fetchSemanticsNodes().single().boundsInRoot.top
        assertEquals("the paragraph being read did not move", before, after, 2f)
    }

    @Test
    fun `F31 04 a complete reply shows no Jump to latest`() {
        val reply = (1..60).joinToString("\n\n") { "Paragraph $it." }
        screen(TypedChatState(turns = listOf(TypedChatTurn("Q", reply = reply, status = TypedChatTurn.Status.Complete))))
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        assertFalse(shown(KargaLongDraftCopy.JUMP_TO_LATEST))
    }

    @Test
    fun `F34 a fenced block in a reply is a code block whose copy button turns into a check`() {
        val reply = "Install it:\n\n```bash\nrex server install --user\n```\n\nSee https://example.com/docs for more."
        screen(TypedChatState(turns = listOf(TypedChatTurn("How do I install it?", reply = reply, status = TypedChatTurn.Status.Complete))))
        assertTrue("the backticks are not shown", !shown("```bash"))
        compose.onNodeWithContentDescription(KargaCodeCopy.COPY).performClick()
        compose.onNodeWithContentDescription(KargaCodeCopy.COPIED).assertExists()
        save("F34.02-code-copied")
    }

    @Test
    fun `F33 04 and 05 the editor offers the mic, and a take replaces its actions with the recording bar`() {
        var dictate = 0
        var voice by mutableStateOf<KargaVoiceState>(KargaVoiceState.Idle)
        var state by mutableStateOf(TypedChatState(draft = longDraft))
        compose.setContent {
            KargaChatScreen(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = emptyList(),
                dictationOn = true, onDraftChange = { state = state.copy(draft = it) }, onSend = {},
                onNewChat = {}, onMenu = {}, onModel = {}, onSuggestion = {}, onAttach = {}, onDictate = { dictate++ },
                voice = voice, serverName = "studio", greeting = "What should Hermes do?",
            )
        }
        compose.onNodeWithText(KargaLongDraftCopy.EXPAND_DRAFT).performClick()
        compose.onAllNodesWithContentDescription(KargaLongDraftCopy.DICTATE).onLast().performClick()
        assertEquals(1, dictate)
        save("F33.04-editor-mic")
        voice = KargaVoiceState.Recording("0:07", List(32) { 0.4f })
        compose.waitForIdle()
        assertTrue("still the editor", shown(KargaLongDraftCopy.EDIT_DRAFT))
        assertFalse("Send gives way to the recording bar", shown(KargaLongDraftCopy.SEND))
        save("F33.05-editor-dictating")
    }
}
