package com.karga.android.stt

import com.karga.android.net.SttSettings
import java.util.Locale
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
 *
 * K75: [languageHint] is asked for the phone's locale on every take, and sent
 * only while the dictation language is Auto (a fixed language needs no hint).
 * It comes first so that `SettingsBackedEngine { … }` keeps binding its
 * trailing lambda to the settings.
 */
class SettingsBackedEngine(
    private val languageHint: () -> String? = { null },
    private val settings: () -> SttSettings,
) : SttEngine {

    override fun isReady(): Boolean = settings().isEnabled

    override fun start(): SttSession = session("")

    /** ST4-4: every real take opens with its id, so the service can log by it. */
    override fun startTake(takeId: String): SttSession = session(takeId)

    private fun session(takeId: String): SttSession {
        val current = settings()
        return if (current.isEnabled) {
            engineFor(current).startTake(takeId)
        } else {
            UnconfiguredSession()
        }
    }

    private fun engineFor(current: SttSettings): HttpSttEngine = HttpSttEngine(
        baseUrl = current.baseUrl,
        token = current.token,
        language = current.language,
        languageHint = if (current.language == SttSettings.LANGUAGE_AUTO) languageHint() else null,
    )

    /**
     * ST4-4: a configured engine can always replay a saved take; an unconfigured
     * one cannot, and says so by answering null (the controller then offers no Retry).
     */
    override fun wholeFile(): WholeFileStt? {
        val current = settings()
        return if (current.isEnabled) engineFor(current).wholeFile() else null
    }

    /** Always errors — a defensive backstop; the controller blocks begin() earlier. */
    private class UnconfiguredSession : SttSession {
        override val results: Flow<SttResult> = flowOf(SttResult.Error(STT_NOT_CONFIGURED_MESSAGE))
        override fun feed(pcm: ByteArray) = Unit
        override fun stop() = Unit
        override fun cancel() = Unit
    }
}

/** The three ISO 639-1 codes Java still reports for Hebrew, Indonesian and Yiddish. */
private val MODERN_ISO_CODES = mapOf("iw" to "he", "in" to "id", "ji" to "yi")

/**
 * K75: the phone's locale as a Whisper language code ("en", "de", "tr", "yue"), or null when
 * the locale says nothing useful. A hint, not a setting: it is sent only while the dictation
 * language is Auto, and karga-whisper acts on it only when its own detection is unsure.
 */
fun systemLanguageHint(locale: Locale = Locale.getDefault()): String? {
    val code = locale.language.lowercase()
    val modern = MODERN_ISO_CODES[code] ?: code
    return modern.takeIf { it.length in 2..3 && it.all { c -> c in 'a'..'z' } }
}
