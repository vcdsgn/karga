package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaNoticeSheet

/** Which dictation notice sheet is up (Figma Flow 09). */
enum class KargaDictationSheet {
    /** Recording kept, no text came back (F09.02). */
    TranscriptionFailed,
    /** Microphone turned off for Karga in Android settings (F09.03). */
    MicDenied,
}

/** Speech availability for the composer's mic (Figma F09.04, F09.06). Only [Ready] shows the mic. */
enum class KargaSpeech {
    /** Confirmed ready: the mic is the composer's primary action. */
    Ready,
    /** The endpoint did not answer (F09.04). Retry checks it again, on tap only. */
    Unavailable,
    /** A check is running after Retry (F09.06). No action; the mic stays hidden until it passes. */
    Checking,
    /**
     * The quiet check when the app opens (V, 2026-11-26: the banner greeted every launch until Retry). Drawn as
     * [Ready]: the mic is there, and only a check that fails brings the banner. It is a health read, no audio (K24).
     */
    Starting,
}

/** What the composer draws for [this]: the launch check looks like ready. */
internal val KargaSpeech.shownReady: Boolean get() = this == KargaSpeech.Ready || this == KargaSpeech.Starting

/**
 * The speech check, as state transitions (designer answer §16). Only an explicit Retry from
 * [KargaSpeech.Unavailable] starts a check; the mic comes back only when the check confirms readiness,
 * and a failed check returns to the banner (F09.04). Nothing else changes the speech state.
 */
internal fun KargaSpeech.retry(): KargaSpeech = if (this == KargaSpeech.Unavailable) KargaSpeech.Checking else this

/** The result of a running check: confirmed ready shows the mic (F09.06 → composer); otherwise the banner returns (F09.04). */
internal fun KargaSpeech.finishCheck(confirmedReady: Boolean): KargaSpeech = when {
    this != KargaSpeech.Checking -> this
    confirmedReady -> KargaSpeech.Ready
    else -> KargaSpeech.Unavailable
}

/** Copy from Figma F09.02 to F09.06; the transcription sheet's from F32.04, which supersedes F09.02's. */
internal object KargaTroubleCopy {
    const val TRANSCRIPTION_TITLE = "Couldn't transcribe"
    const val TRANSCRIPTION_BODY = "The full recording is still on this phone. Retry without recording again."
    const val RETRY_TRANSCRIPTION = "Retry transcription"
    const val RETRY = "Retry"
    const val DISCARD = "Discard recording"
    const val MIC_TITLE = "Microphone is off for Karga"
    const val MIC_BODY = "Allow the microphone in Android settings to dictate. Typing works as usual."
    const val OPEN_SETTINGS = "Open settings"
    const val NOT_NOW = "Not now"
    const val BANNER = "Dictation is unavailable: the speech endpoint on %s isn't responding."
    const val CHECKING = "Checking dictation…"
}

/**
 * The dictation notice sheet over the chat (Figma `Notice sheet`, 32:543). The caller draws the scrim.
 * Nothing here records, retries or opens settings by itself: each button reports a tap.
 */
@Composable
fun KargaDictationTroubleSheet(
    sheet: KargaDictationSheet,
    serverName: String?,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    onOpenSettings: () -> Unit,
    onNotNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (sheet) {
        KargaDictationSheet.TranscriptionFailed -> KargaNoticeSheet(
            icon = R.drawable.karga_sheet_mic_off_warning,
            iconCircle = KargaTokenColors.bgWarningSoft,
            iconTint = KargaTokenColors.iconWarning,
            title = KargaTroubleCopy.TRANSCRIPTION_TITLE,
            body = KargaTroubleCopy.TRANSCRIPTION_BODY,
            primaryLabel = KargaTroubleCopy.RETRY_TRANSCRIPTION,
            onPrimary = onRetry,
            secondaryLabel = KargaTroubleCopy.DISCARD,
            onSecondary = onDiscard,
            modifier = modifier,
        )
        KargaDictationSheet.MicDenied -> KargaNoticeSheet(
            icon = R.drawable.karga_sheet_mic_off,
            iconCircle = KargaTokenColors.bgSurface,
            title = KargaTroubleCopy.MIC_TITLE,
            body = KargaTroubleCopy.MIC_BODY,
            primaryLabel = KargaTroubleCopy.OPEN_SETTINGS,
            onPrimary = onOpenSettings,
            secondaryLabel = KargaTroubleCopy.NOT_NOW,
            onSecondary = onNotNow,
            modifier = modifier,
        )
    }
}

/**
 * The speech outage banner above the composer (Figma `Banner`, 27:248; F09.04). It names the problem and
 * the recovery. Retry re-checks the endpoint on an explicit tap only.
 */
@Composable
fun KargaSpeechBanner(serverName: String?, speech: KargaSpeech, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val checking = speech == KargaSpeech.Checking
    // no action while the check runs: the banner only reports it
    KargaWarningBanner(
        text = if (checking) KargaTroubleCopy.CHECKING else KargaTroubleCopy.BANNER.format(serverName ?: "this server"),
        modifier = modifier,
        actionLabel = if (checking) null else KargaTroubleCopy.RETRY,
        onAction = onRetry,
    )
}
