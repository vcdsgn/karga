package com.karga.android.stt

import com.karga.android.net.SttSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Per-utterance engine selection (A6b): [HttpSttEngine] against the B9
 * karga-whisper contract (served through karga-core, K50) when the stored
 * settings carry an endpoint+token.
 *
 * B0: there is NO silent stub in production anymore. When STT is
 * unconfigured the engine reports not-ready ([isReady]) and any session it
 * is forced to open immediately errors — the recording UI shows an error
 * state instead of pretending to record. `StubEngine` stays tests-only.
 */
class SettingsBackedEngine(private val settings: () -> SttSettings) : SttEngine {

    override fun isReady(): Boolean = settings().isEnabled

    override fun start(): SttSession = session("")

    /** ST4-4: every real take opens with its id, so the service can log by it. */
    override fun startTake(takeId: String): SttSession = session(takeId)

    private fun session(takeId: String): SttSession {
        val current = settings()
        return if (current.isEnabled) {
            HttpSttEngine(current.baseUrl, current.token, current.language).startTake(takeId)
        } else {
            UnconfiguredSession()
        }
    }

    /**
     * ST4-4: a configured engine can always replay a saved take; an unconfigured
     * one cannot, and says so by answering null (the controller then offers no Retry).
     */
    override fun wholeFile(): WholeFileStt? {
        val current = settings()
        return if (current.isEnabled) HttpSttEngine(current.baseUrl, current.token, current.language).wholeFile() else null
    }

    /** Always errors — a defensive backstop; the controller blocks begin() earlier. */
    private class UnconfiguredSession : SttSession {
        override val results: Flow<SttResult> = flowOf(SttResult.Error(STT_NOT_CONFIGURED_MESSAGE))
        override fun feed(pcm: ByteArray) = Unit
        override fun stop() = Unit
        override fun cancel() = Unit
    }
}
