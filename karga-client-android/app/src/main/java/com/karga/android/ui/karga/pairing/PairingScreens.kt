package com.karga.android.ui.karga.pairing

import com.karga.android.ui.karga.kit.rememberKargaMetrics
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenSpace
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.KargaWelcomeScreen
import com.karga.android.ui.karga.brand.KargaAppIcon
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaIconButton
import com.karga.android.ui.karga.kit.KargaOutlinedPill
import com.karga.android.ui.karga.kit.KargaPermissionOverlay
import com.karga.android.ui.karga.kit.KargaScannerScene
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSpinner
import com.karga.android.ui.karga.kit.KargaSummaryCard
import com.karga.android.ui.karga.kit.KargaTextField
import com.karga.android.ui.karga.kit.KargaTopBar

/** Copy from Figma Flow 01. Changing a string here is a design change. */
internal object KargaPairingCopy {
    const val PERMISSION_TITLE = "Allow Karga to take pictures and record video?"
    const val PERMISSION_BODY = "Used only to scan the pairing code."
    const val PERMISSION_DENY = "Don't allow"
    const val PERMISSION_ALLOW = "While using the app"
    const val SCAN_INSTRUCTION = "Scan the code from karga pair"
    const val SCAN_EXPIRY = "Codes expire after 5 minutes"
    const val SCAN_PASTE = "Paste a pairing link instead"
    /** F01.08 starting and F01.09 no feed. */
    const val SCAN_STARTING = "Starting camera…"
    const val SCAN_STARTING_HINT = "Keep the code in view."
    const val SCAN_NO_FEED = "The camera isn’t showing anything"
    const val SCAN_NO_FEED_HINT = "Paste the pairing code instead, or close the scanner."
    const val SCAN_PASTE_CODE = "Paste pairing code"
    const val CONFIRM_TITLE = "Pair this phone"
    const val CONFIRM_HEADLINE = "Connect to %s?"
    const val CONFIRM_HEADLINE_UNKNOWN = "Connect to this server?"
    const val CONFIRM_BODY = "Make sure this is your server before you pair."
    const val CONFIRM_NAME_LABEL = "Name this phone"
    const val CONFIRM_NAME_HELPER = "Shown on the server in karga devices."
    const val CONFIRM_PAIR = "Pair with %s"
    const val CONFIRM_PAIR_UNKNOWN = "Pair with this server"
    const val CANCEL = "Cancel"
    const val PAIRING_TITLE = "Pairing with %s…"
    const val PAIRING_TITLE_UNKNOWN = "Pairing…"
    const val PAIRING_BODY = "Making a key for this phone and checking in with Hermes."
    const val PAIRED_HEADLINE = "You’re in"
    const val PAIRED_BODY = "This phone now talks to Hermes on %s. Dictation is ready too; Karga asks for the microphone the first time you use it."
    /** Dictation state not shared by the pairing contract yet: no readiness claim and no setup nag (handoff row 13). */
    const val PAIRED_BODY_UNKNOWN = "This phone now talks to Hermes on %s. Karga asks for the microphone the first time you use it."
    /** F05.02: the server has no dictation set up. Copy from the frame; the command is printed as shown. */
    const val PAIRED_BODY_NO_DICTATION = "This phone now talks to Hermes on %s. Want to dictate as well? Run karga setup dictation there, any time."
    const val PAIRED_START = "Start chatting"
}

/** F01.02: camera permission dialog over the welcome screen. */
@Composable
fun KargaPermissionScreen(onAllow: () -> Unit, onDeny: () -> Unit, modifier: Modifier = Modifier) {
    KargaPermissionOverlay(
        title = KargaPairingCopy.PERMISSION_TITLE,
        body = KargaPairingCopy.PERMISSION_BODY,
        onAllow = onAllow,
        onDeny = onDeny,
        topOffset = 330.dp,
        modifier = modifier,
    ) {
        KargaWelcomeScreen(onScanCode = {}, onPasteLink = {})
    }
}

/**
 * F01.03 live scanner, F01.08 starting and F01.09 no feed, chosen by [feed]. [preview] is the live camera.
 * Copy comes from [scanCopy], so the three states differ only in text and the paste label.
 */
@Composable
fun KargaScanScreen(
    onClose: () -> Unit,
    onPasteLink: () -> Unit,
    modifier: Modifier = Modifier,
    message: String? = null,
    feed: CameraFeed = CameraFeed.LIVE,
    preview: @Composable () -> Unit = {},
) {
    val copy = scanCopy(feed)
    Column(modifier.fillMaxSize().background(KargaTokenColors.bgBrand).windowInsetsPadding(WindowInsets.systemBars)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp)) {
            KargaIconButton(icon = R.drawable.karga_icon_close, label = "Close", onClick = onClose, tint = KargaTokenColors.gray0)
        }
        KargaScannerScene(
            instruction = copy.title,
            expiry = copy.hint,
            modifier = Modifier.weight(1f),
            preview = preview,
        )
        if (message != null) {
            BasicText(
                message,
                modifier = Modifier.fillMaxWidth().padding(horizontal = rememberKargaMetrics().gutter(24.dp)),
                style = KargaTokenType.caption.copy(color = KargaTokenColors.gray0, textAlign = TextAlign.Center),
            )
        }
        Box(Modifier.fillMaxWidth().padding(start = rememberKargaMetrics().gutter(24.dp), end = rememberKargaMetrics().gutter(24.dp), top = 16.dp, bottom = 8.dp)) {
            KargaOutlinedPill(label = copy.paste, onClick = onPasteLink)
        }
    }
}

/** F01.04: confirm the server before pairing. Unknown server facts read "Not shared". */
@Composable
fun KargaConfirmScreen(
    serverName: String?,
    address: String?,
    profile: String?,
    dictation: String?,
    expiresIn: String?,
    deviceName: String,
    onDeviceName: (String) -> Unit,
    onPair: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    /** The server names the phone in the code it shows; the name is not editable here (see review note). */
    nameEditable: Boolean = false,
    /** A fixed message after a refused or failed pairing attempt. */
    error: String? = null,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas).windowInsetsPadding(WindowInsets.systemBars)) {
        KargaTopBar(title = KargaPairingCopy.CONFIRM_TITLE, onBack = onCancel)
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(start = rememberKargaMetrics().gutter(16.dp), end = rememberKargaMetrics().gutter(16.dp), top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(
                    if (serverName != null) KargaPairingCopy.CONFIRM_HEADLINE.format(serverName) else KargaPairingCopy.CONFIRM_HEADLINE_UNKNOWN,
                    style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary),
                )
                BasicText(KargaPairingCopy.CONFIRM_BODY, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
            }
            KargaSummaryCard(
                title = serverName ?: "Server",
                icon = R.drawable.karga_icon_server,
                rows = listOf(
                    "Hermes profile" to profile,
                    "Address" to address,
                    "Dictation" to dictation,
                    "Code expires" to expiresIn,
                ),
            )
            KargaTextField(
                label = KargaPairingCopy.CONFIRM_NAME_LABEL,
                value = deviceName,
                onValueChange = onDeviceName,
                helper = KargaPairingCopy.CONFIRM_NAME_HELPER,
                readOnly = !nameEditable,
            )
            if (error != null) {
                BasicText(error, style = KargaTokenType.caption.copy(color = KargaTokenColors.textPrimary))
            }
        }
        Column(Modifier.fillMaxWidth().padding(start = rememberKargaMetrics().gutter(24.dp), end = rememberKargaMetrics().gutter(24.dp), bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            KargaButton(
                label = if (serverName != null) KargaPairingCopy.CONFIRM_PAIR.format(serverName) else KargaPairingCopy.CONFIRM_PAIR_UNKNOWN,
                kind = KargaButtonKind.Primary,
                onClick = onPair,
            )
            KargaButton(label = KargaPairingCopy.CANCEL, kind = KargaButtonKind.Secondary, onClick = onCancel)
        }
    }
}

/** F01.05: progress while the phone pairs. The spinner is the only motion. */
@Composable
fun KargaPairingProgressScreen(serverName: String?, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().background(KargaTokenColors.canvas).windowInsetsPadding(WindowInsets.systemBars).padding(horizontal = rememberKargaMetrics().gutter(16.dp), vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KargaSpinner()
        Spacer(Modifier.height(16.dp))
        BasicText(
            if (serverName != null) KargaPairingCopy.PAIRING_TITLE.format(serverName) else KargaPairingCopy.PAIRING_TITLE_UNKNOWN,
            style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center),
        )
        Spacer(Modifier.height(16.dp))
        BasicText(KargaPairingCopy.PAIRING_BODY, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center))
    }
}

/**
 * F01.06 (dictation ready) and F05.02 (no dictation on the server, [dictationReady] = false).
 * Shows only facts the server has confirmed; unknown facts read "Not shared".
 */
@Composable
fun KargaPairedScreen(
    serverName: String?,
    profile: String?,
    dictation: String?,
    model: String?,
    device: String?,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
    /** null while the server does not share its dictation state; true or false only when it does. */
    dictationReady: Boolean? = null,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas).windowInsetsPadding(WindowInsets.systemBars)) {
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = rememberKargaMetrics().gutter(24.dp), vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                KargaAppIcon(Modifier.size(KargaTokenSpace.heroIcon))
                BasicText(KargaPairingCopy.PAIRED_HEADLINE, style = KargaTokenType.display.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center))
                BasicText(
                    when (dictationReady) {
                        true -> KargaPairingCopy.PAIRED_BODY
                        false -> KargaPairingCopy.PAIRED_BODY_NO_DICTATION
                        null -> KargaPairingCopy.PAIRED_BODY_UNKNOWN
                    }
                        .format(serverName ?: "this server"),
                    style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
                )
            }
            KargaSummaryCard(
                title = serverName ?: "Server",
                icon = R.drawable.karga_icon_server,
                badge = "Paired",
                rows = listOf(
                    "Hermes profile" to profile,
                    "Dictation" to dictation,
                    "Model" to model,
                    "This phone" to device,
                ),
            )
        }
        Box(Modifier.fillMaxWidth().padding(start = rememberKargaMetrics().gutter(24.dp), end = rememberKargaMetrics().gutter(24.dp), bottom = 8.dp)) {
            KargaButton(label = KargaPairingCopy.PAIRED_START, kind = KargaButtonKind.Primary, onClick = onStart)
        }
    }
}
