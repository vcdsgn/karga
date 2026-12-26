package com.karga.android.ui.karga.chat

import com.karga.android.stt.SttController
import com.karga.android.stt.SttFailureReason
import com.karga.android.ui.chat.TypedChatController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * What the composer shows for speech: the voice state (F07.03–F07.04), the notice sheet over it (F09.02,
 * F09.03), the microphone permission request (F07.02) and the speech availability (F09.04, F09.06).
 */
internal data class KargaDictationUi(
    val voice: KargaVoiceState = KargaVoiceState.Idle,
    val sheet: KargaDictationSheet? = null,
    val micPermission: Boolean = false,
    val speech: KargaSpeech = KargaSpeech.Ready,
    /** F32.02 / F32.03: the banner above the composer for a take recorded through a lost connection. */
    val takeNotice: KargaTakeNotice? = null,
)

/**
 * Maps the speech controller's state to the Karga composer. Pure, so every state the recorder can be in has a
 * test. A microphone that Android refused, or a capture that could not start for it ([SttFailureReason.Mic]), is
 * the microphone-off notice (F09.03). An endpoint that never answered ([SttFailureReason.Connect]) makes speech
 * unavailable (F09.04): the host records that in its availability, and only a confirmed Retry clears it. Every other
 * failure is a transcription failure with Retry (F09.02), and the composer stays inactive behind the notice.
 */
internal fun SttController.VoiceState.toKargaDictationUi(currentSpeech: KargaSpeech): KargaDictationUi = when (this) {
    SttController.VoiceState.Idle, SttController.VoiceState.Done -> KargaDictationUi(speech = currentSpeech)
    SttController.VoiceState.NeedsPermission -> KargaDictationUi(micPermission = true, speech = currentSpeech)
    is SttController.VoiceState.Recording -> KargaDictationUi(
        voice = KargaVoiceState.Recording(clock(elapsedMs), levels),
        speech = currentSpeech,
        takeNotice = if (offline) KargaTakeNotice.StillRecording else null,
    )
    is SttController.VoiceState.Transcribing -> KargaDictationUi(
        voice = KargaVoiceState.Transcribing,
        speech = currentSpeech,
        takeNotice = if (savedTake) KargaTakeNotice.UsingSavedTake else null,
    )
    is SttController.VoiceState.Failed -> when (reason) {
        SttFailureReason.Mic -> KargaDictationUi(sheet = KargaDictationSheet.MicDenied, speech = currentSpeech)
        // the host records this failure in its speech availability; the mapping keeps whatever the check decided
        SttFailureReason.Connect -> KargaDictationUi(speech = currentSpeech)
        else -> KargaDictationUi(
            voice = KargaVoiceState.Transcribing,
            sheet = KargaDictationSheet.TranscriptionFailed,
            speech = currentSpeech,
        )
    }
}

/** The recorder's elapsed time as the composer's timer reads it (F07.03): "0:07". */
internal fun clock(elapsedMs: Long): String {
    val seconds = (elapsedMs / 1000).coerceAtLeast(0L)
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

/**
 * The speech seam the host drives. [SttController] is adapted to it by [SttDictationSource]; tests use a fake, so
 * the host never needs audio hardware.
 */
internal interface DictationSpeechSource {
    val voice: StateFlow<SttController.VoiceState>
    val events: SharedFlow<SttController.Event>
    fun begin()
    fun finish()
    fun cancel()
    /** Android's answer to its own dialog (F07.02). */
    fun permissionAnswered(granted: Boolean)
    /** "Don't allow" or Back on Karga's own question (F07.02): not Android's refusal. */
    fun declinePermission()
    /** The app is back (ON_RESUME): the microphone is looked at again. */
    fun recheckPermission()
    fun retry()
    fun discardFailure()
}

/** Delegates to a real [SttController]; the controller keeps all the recording and retry rules. */
internal class SttDictationSource(private val stt: SttController) : DictationSpeechSource {
    override val voice: StateFlow<SttController.VoiceState> get() = stt.state
    override val events: SharedFlow<SttController.Event> get() = stt.events
    override fun begin() = stt.begin()
    override fun finish() = stt.end()
    override fun cancel() = stt.cancel()
    override fun permissionAnswered(granted: Boolean) = stt.onPermissionResult(granted)
    override fun declinePermission() = stt.declinePermission()
    override fun recheckPermission() = stt.recheckPermission()
    override fun retry() = stt.retry()
    override fun discardFailure() = stt.dismissFailure()
}

/**
 * Confirms that speech is ready on an explicit Retry (F09.06). It is required and has no default: a probe that
 * answers yes by default would show the mic for an endpoint nobody checked.
 */
internal fun interface SpeechProbe {
    suspend fun confirmReady(): Boolean

    /**
     * Returns once the probe has what it needs to ask: this phone's speech settings. The launch check waits for it
     * (karga-dev #19): a phone paired a moment ago receives its settings seconds after its first chat opens, and a
     * miss without them says nothing about the endpoint. At once for a probe with nothing to wait for.
     */
    suspend fun awaitSettings() {}
}

/**
 * The Karga chat host's dictation part. The speech source drives the composer ([ui]); each settled transcription
 * ([SttController.Event.FinalText]) joins the draft after any typed text (F07.07). Nothing here sends a turn.
 */
internal class KargaDictationHost(
    private val speech: DictationSpeechSource,
    private val chat: TypedChatController,
    private val probe: SpeechProbe,
    private val scope: CoroutineScope,
) {
    /** Checked quietly once at launch ([KargaSpeech.Starting]); after that only Retry checks again (brief K24). */
    private val availability = MutableStateFlow(KargaSpeech.Starting)

    /** The composer's dictation state, combined from the recorder and the speech availability. */
    val ui: StateFlow<KargaDictationUi> = combine(speech.voice, availability) { voice, current ->
        voice.toKargaDictationUi(current)
    }.stateIn(scope, SharingStarted.Eagerly, KargaDictationUi())

    init {
        // the launch check: a health read, no audio. It starts once the probe has this phone's speech settings: a
        // phone paired a moment ago receives them seconds after its first chat opens (the config is the last of the
        // first-connect reads), and four misses without them used to label an endpoint nobody had asked as down
        // (karga-dev #19). The tunnel can take a moment too, so a real miss is tried again before the banner says
        // anything.
        scope.launch {
            probe.awaitSettings()
            var ready = false
            for (attempt in 0 until LAUNCH_CHECKS) {
                if (availability.value != KargaSpeech.Starting) return@launch
                ready = probe.confirmReady()
                if (ready) break
                kotlinx.coroutines.delay(LAUNCH_CHECK_GAP_MS)
            }
            if (availability.value == KargaSpeech.Starting) availability.value = if (ready) KargaSpeech.Ready else KargaSpeech.Unavailable
        }
        scope.launch {
            speech.events.collect { event ->
                if (event is SttController.Event.FinalText) chat.acceptDictation(event.text)
            }
        }
        // an endpoint that never answered is unavailable until a Retry on the banner confirms it (F09.04)
        scope.launch {
            speech.voice.collect { state ->
                if (state is SttController.VoiceState.Failed && state.reason == SttFailureReason.Connect) {
                    availability.value = KargaSpeech.Unavailable
                }
            }
        }
    }

    fun micTapped() = speech.begin()

    fun finishRecording() = speech.finish()

    fun cancelRecording() = speech.cancel()

    fun microphonePermissionAnswered(granted: Boolean) = speech.permissionAnswered(granted)

    /** "Don't allow" or Back on Karga's own question (F07.02): the question goes away, and no notice comes. */
    fun microphonePermissionDeclined() = speech.declinePermission()

    /**
     * The app is back (ON_RESUME), as from Android's settings: a microphone allowed meanwhile closes the microphone-off
     * notice (F09.03). Nothing records by itself.
     */
    fun recheckMicrophonePermission() = speech.recheckPermission()

    fun retryTranscription() = speech.retry()

    fun discardTranscription() = speech.discardFailure()

    /** F09.04 Retry: the check runs on this tap only (brief K24), and the mic returns only if it confirms readiness. */
    private companion object {
        const val LAUNCH_CHECKS = 4
        const val LAUNCH_CHECK_GAP_MS = 2_000L
    }

    fun retrySpeech() {
        availability.value = availability.value.retry()
        if (availability.value != KargaSpeech.Checking) return
        scope.launch { availability.value = availability.value.finishCheck(probe.confirmReady()) }
    }
}
