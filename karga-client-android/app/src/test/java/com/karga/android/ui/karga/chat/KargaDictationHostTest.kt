package com.karga.android.ui.karga.chat

import com.karga.android.stt.SttController
import com.karga.android.stt.SttFailureReason
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The chat host's dictation wiring (todo #80): the speech controller's states reach the composer, a settled
 * transcription fills the draft, and the speech check runs only on Retry. A fake speech source stands in for the
 * recorder, so no audio hardware is needed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KargaDictationHostTest {

    private class FakeSpeech : DictationSpeechSource {
        override val voice = MutableStateFlow<SttController.VoiceState>(SttController.VoiceState.Idle)
        override val events: SharedFlow<SttController.Event> get() = eventFlow
        private val eventFlow = MutableSharedFlow<SttController.Event>(extraBufferCapacity = 16)
        var begins = 0
        var finishes = 0
        var cancels = 0
        var permission: Boolean? = null
        var retries = 0
        var discards = 0
        var declines = 0
        var rechecks = 0
        override fun begin() {
            begins++
        }
        override fun finish() {
            finishes++
        }
        override fun cancel() {
            cancels++
        }
        override fun permissionAnswered(granted: Boolean) {
            permission = granted
        }
        override fun retry() {
            retries++
        }
        override fun discardFailure() {
            discards++
        }
        override fun declinePermission() {
            declines++
        }
        override fun recheckPermission() {
            rechecks++
        }
        suspend fun settle(text: String) = eventFlow.emit(SttController.Event.FinalText(text))
    }

    /** Updates run at once on the test clock, so each assertion sees the state the change produced. */
    private fun TestScope.setUp(probe: SpeechProbe = SpeechProbe { true }): Triple<FakeSpeech, TypedChatController, KargaDictationHost> {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val speech = FakeSpeech()
        val chat = TypedChatController(TypedChatPort { emptyFlow() }, scope)
        return Triple(speech, chat, KargaDictationHost(speech, chat, probe, scope))
    }

    @Test
    fun `a recording shows the timer, and the transcribing state shows the transcribing composer`() = runTest {
        val (speech, _, host) = setUp()
        speech.voice.value = SttController.VoiceState.Recording(elapsedMs = 7_000)
        advanceUntilIdle()
        assertEquals(KargaVoiceState.Recording("0:07", SttController.VoiceState.Recording().levels), host.ui.value.voice)
        speech.voice.value = SttController.VoiceState.Transcribing(partial = "")
        advanceUntilIdle()
        assertEquals(KargaVoiceState.Transcribing, host.ui.value.voice)
        assertNull(host.ui.value.sheet)
    }

    @Test
    fun `the timer reads minutes and seconds`() {
        assertEquals("0:00", clock(0))
        assertEquals("1:05", clock(65_900))
        assertEquals("12:30", clock(750_000))
    }

    @Test
    fun `the microphone is started and stopped through the speech source, and the answers go back`() = runTest {
        val (speech, _, host) = setUp()
        host.micTapped()
        host.finishRecording()
        host.cancelRecording()
        assertEquals(1, speech.begins)
        assertEquals(1, speech.finishes)
        assertEquals(1, speech.cancels)
        speech.voice.value = SttController.VoiceState.NeedsPermission
        advanceUntilIdle()
        assertTrue(host.ui.value.micPermission)
        host.microphonePermissionAnswered(granted = true)
        assertEquals(true, speech.permission)
    }

    @Test
    fun `Android's no over the microphone is the microphone-off notice, and the question is gone with it`() = runTest {
        // BL-23: the notice (F09.03) is drawn for a failure of the microphone, whichever way it came
        val (speech, _, host) = setUp()
        speech.voice.value = SttController.VoiceState.NeedsPermission
        advanceUntilIdle()
        assertTrue(host.ui.value.micPermission)
        speech.voice.value = SttController.VoiceState.Failed("the microphone was refused", reason = SttFailureReason.Mic, canRetry = false)
        advanceUntilIdle()
        assertEquals(KargaDictationSheet.MicDenied, host.ui.value.sheet)
        assertFalse("the question is not left up under the notice", host.ui.value.micPermission)
    }

    @Test
    fun `Don't allow on our own question and a return to the app reach the speech source`() = runTest {
        val (speech, _, host) = setUp()
        host.microphonePermissionDeclined()
        host.recheckMicrophonePermission()
        assertEquals(1, speech.declines)
        assertEquals(1, speech.rechecks)
    }

    @Test
    fun `a settled transcription fills the draft after the typed text and never sends a turn`() = runTest {
        val (speech, chat, host) = setUp()
        chat.edit("Check the backup")
        advanceUntilIdle()
        speech.settle("and the photo sync job")
        advanceUntilIdle()
        val state = chat.state.value
        assertEquals("Check the backup and the photo sync job", state.draft)
        assertTrue(state.turns.isEmpty())
        val source = state.draftSource as PromptSource.Dictated
        assertEquals(DictationCleanup.NotRefined, source.cleanup)
        assertEquals("Check the backup ", source.typedPrefix)
        assertFalse(state.busy)
    }

    @Test
    fun `a transcription failure shows its notice over the transcribing composer, and Discard keeps the draft`() = runTest {
        val (speech, chat, host) = setUp()
        chat.edit("Keep this draft")
        advanceUntilIdle()
        speech.voice.value = SttController.VoiceState.Failed("the server did not answer", reason = SttFailureReason.Timeout)
        advanceUntilIdle()
        assertEquals(KargaDictationSheet.TranscriptionFailed, host.ui.value.sheet)
        assertEquals(KargaVoiceState.Transcribing, host.ui.value.voice)
        host.retryTranscription()
        assertEquals(1, speech.retries)
        host.discardTranscription()
        assertEquals(1, speech.discards)
        assertEquals("Keep this draft", chat.state.value.draft)
    }

    @Test
    fun `a capture failure shows the microphone-off notice`() = runTest {
        val (speech, _, host) = setUp()
        speech.voice.value = SttController.VoiceState.Failed("capture stopped", reason = SttFailureReason.Mic, canRetry = false)
        advanceUntilIdle()
        assertEquals(KargaDictationSheet.MicDenied, host.ui.value.sheet)
    }

    @Test
    fun `an endpoint that never answered shows the unavailable banner and hides the mic`() = runTest {
        val (speech, _, host) = setUp()
        speech.voice.value = SttController.VoiceState.Failed("no endpoint", reason = SttFailureReason.Connect, canRetry = false)
        advanceUntilIdle()
        assertEquals(KargaSpeech.Unavailable, host.ui.value.speech)
        assertNull(host.ui.value.sheet)
    }

    @Test
    fun `Retry on the banner checks once, and the mic returns only when the probe confirms`() = runTest {
        val (speech, _, host) = setUp(probe = SpeechProbe { true })
        speech.voice.value = SttController.VoiceState.Failed("no endpoint", reason = SttFailureReason.Connect, canRetry = false)
        advanceUntilIdle()
        host.retrySpeech()
        advanceUntilIdle()
        assertEquals(KargaSpeech.Ready, host.ui.value.speech)
    }

    @Test
    fun `a failed speech check returns to the banner`() = runTest {
        val (speech, _, host) = setUp(probe = SpeechProbe { false })
        speech.voice.value = SttController.VoiceState.Failed("no endpoint", reason = SttFailureReason.Connect, canRetry = false)
        advanceUntilIdle()
        host.retrySpeech()
        advanceUntilIdle()
        assertEquals(KargaSpeech.Unavailable, host.ui.value.speech)
    }

    @Test
    fun `the app checks speech once at launch, quietly, and the mic stays until a check fails`() = runTest {
        var probes = 0
        val (_, _, host) = setUp(probe = SpeechProbe {
            probes++
            true
        })
        // V, 2026-11-26: no banner on every launch; the launch check is drawn as ready
        assertTrue(host.ui.value.speech.shownReady)
        advanceUntilIdle()
        assertEquals(1, probes)
        assertEquals(KargaSpeech.Ready, host.ui.value.speech)
    }

    @Test
    fun `a launch check that keeps failing brings the banner after a few tries, not on the first miss`() = runTest {
        var probes = 0
        val (_, _, host) = setUp(probe = SpeechProbe {
            probes++
            false
        })
        advanceUntilIdle()
        assertEquals(4, probes)
        assertEquals(KargaSpeech.Unavailable, host.ui.value.speech)
        host.retrySpeech()
        advanceUntilIdle()
        assertEquals(5, probes)
    }

    @Test
    fun `the launch check waits for the speech settings instead of failing without them`() = runTest {
        // karga-dev #19: a phone paired a moment ago receives its settings seconds after its first chat opens, and
        // four misses without them used to label an endpoint nobody had asked as down
        val settings = CompletableDeferred<Unit>()
        var probes = 0
        val (_, _, host) = setUp(
            probe = object : SpeechProbe {
                override suspend fun awaitSettings() = settings.await()
                override suspend fun confirmReady(): Boolean {
                    probes++
                    return true
                }
            },
        )
        advanceTimeBy(10_000)
        advanceUntilIdle()
        assertEquals(0, probes)
        assertEquals(KargaSpeech.Starting, host.ui.value.speech)
        settings.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, probes)
        assertEquals(KargaSpeech.Ready, host.ui.value.speech)
    }

    @Test
    fun `a server without dictation gets no banner from the launch check, because it never asks`() = runTest {
        // the settings never come: the check stays waiting, at no cost, and the chat shows the typed composer alone
        var probes = 0
        val (_, _, host) = setUp(
            probe = object : SpeechProbe {
                override suspend fun awaitSettings() = awaitCancellation()
                override suspend fun confirmReady(): Boolean {
                    probes++
                    return false
                }
            },
        )
        advanceTimeBy(120_000)
        advanceUntilIdle()
        assertEquals(0, probes)
        assertEquals(KargaSpeech.Starting, host.ui.value.speech)
    }
}
