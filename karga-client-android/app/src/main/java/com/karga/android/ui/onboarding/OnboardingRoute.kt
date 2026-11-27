package com.karga.android.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.karga.android.ClientRuntime
import com.karga.android.pairing.KargaPairingUri
import com.karga.android.pairing.PairingClient
import com.karga.android.pairing.Refusal
import com.karga.android.pairing.PairingOffer
import com.karga.android.pairing.PairingResult
import com.karga.android.pairing.userMessage
import com.karga.android.ui.karga.pairing.KargaConfirmScreen
import com.karga.android.ui.karga.pairing.KargaExpiredScreen
import com.karga.android.ui.karga.pairing.KargaRefusalScreen
import com.karga.android.ui.karga.pairing.KargaPasteError
import com.karga.android.ui.karga.pairing.KargaPasteLinkScreen
import com.karga.android.ui.karga.pairing.KargaPairedScreen
import com.karga.android.ui.karga.pairing.KargaPairingProgressScreen
import com.karga.android.ui.karga.pairing.KargaUnreachableScreen
import com.karga.android.net.ConnectionConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First-run onboarding (A19): Connection → (Camera scan | Paste a link) → Paired; "Start chatting" saves the
 * server and connects, and the app gate flips to the chat (F01.07) at once. (The F00.01 splash that once came
 * first is the app gate's now, shown on every cold start, K47.) The chat carries its own connection notice
 * (flow 26) until the first connection is up: the design has no loading screen between F01.06 and F01.07.
 * Returning users never enter this flow (the caller shows the chat directly when a config exists).
 *
 * [onTryDemo] is the demo's way in (K58), offered by the caller only while no server is paired. [start] is the stage the
 * flow opens at: the welcome, or the camera (F01.03) or the paste screen (F02.02) when the demo's sheet sent the user here.
 */
@Composable
fun OnboardingRoute(
    runtime: ClientRuntime,
    sttBaseUrl: String = "",
    sttToken: String = "",
    onConnected: () -> Unit,
    start: OnboardingFlow.Stage = OnboardingFlow.Stage.CONNECTION,
    onTryDemo: (() -> Unit)? = null,
) {
    val flow = remember(start) { OnboardingFlow(start) }
    var stage by remember(start) { mutableStateOf(start) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val pairClient = remember { PairingClient() }
    var cameraMessage by remember { mutableStateOf<String?>(null) }
    /** The scanned Karga offer, held from the confirm step until the user starts chatting. */
    var offer by remember { mutableStateOf<PairingOffer?>(null) }
    var confirmError by remember { mutableStateOf<String?>(null) }
    /** The pasted link as typed (F02.02), and why it is in error (F02.05 malformed, F02.06 used or expired). */
    var pasteValue by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf<KargaPasteError?>(null) }
    /** True when the held offer came from a pasted link, so a refusal returns to the paste screen (F02.06). */
    var offerFromPaste by remember { mutableStateOf(false) }
    /** The refusal behind the F04.06–F04.09 notice, set just before the stage moves to REFUSED. */
    var refusal by remember { mutableStateOf<Refusal?>(null) }

    /** Set by the first "Start chatting": the paired screen stays until the config is saved, and one tap is enough. */
    var starting by remember { mutableStateOf(false) }

    /**
     * "Start chatting" (F01.06): save the server and connect. It runs in the runtime's scope, not this route's:
     * the saved config flips the app gate to the chat (F01.07) at once, which ends this route and cancels its
     * scope, and the connect must outlive it. The callback returns to the main thread because it writes UI state.
     */
    val startChatting: (String, Int, String, String, String) -> Unit =
        { host, port, name, sttBase, sttTok ->
            runtime.backgroundScope.launch {
                runtime.configStore.save(host, port, name, sttBase, sttTok)
                runtime.applyConfig(ConnectionConfig(host = host, port = port, deviceName = name))
                withContext(Dispatchers.Main.immediate) { onConnected() }
            }
        }

    /** A decoded QR from the camera stage: a valid offer moves to the confirm screen; nothing is sent yet. */
    val onQrScanned: (String) -> Unit = { contents ->
        // A repeated decode can arrive after the first accepted code; ignore it rather than move stages twice.
        if (stage == OnboardingFlow.Stage.CAMERA) {
            when (val scan = classifyQr(contents)) {
                QrScanResult.InvalidPairingCode -> cameraMessage = "Not a supported pairing QR — try again"
                is QrScanResult.Valid -> {
                    cameraMessage = null
                    confirmError = null
                    offer = scan.payload
                    offerFromPaste = false
                    stage = flow.scanned()
                }
            }
        }
    }

    /** Joins [current] off the main thread and moves the stage on the result. */
    val joinOffer: (PairingOffer) -> Unit = { current ->
        scope.launch {
            val result = runCatching { pairClient.join(current, runtime.deviceSigner) }
                .getOrElse { PairingResult.Failed }
            when (result) {
                is PairingResult.Paired -> {
                    confirmError = null
                    stage = flow.pairingSucceeded()
                }
                // F04.03: the server was not reached at all
                PairingResult.Failed -> stage = flow.pairingUnreachable()
                is PairingResult.Refused -> when {
                    // a pasted link the server refuses as used or expired goes back to the paste screen (F02.06)
                    offerFromPaste && (result.reason == Refusal.NoSession || result.reason == Refusal.Expired) -> {
                        pasteError = KargaPasteError.UsedOrExpired
                        stage = flow.pairingRefusedFromPaste()
                    }
                    // F03.02: a scanned code the server reports expired
                    result.reason == Refusal.Expired -> {
                        stage = flow.pairingExpired()
                    }
                    // already paired keeps its message on the confirm screen (no frame yet; requests DG5)
                    result.reason == Refusal.AlreadyPaired -> {
                        confirmError = result.userMessage()
                        stage = flow.pairingRefused()
                    }
                    // F04.06–F04.09: a notice that explains the refusal and offers Try again
                    else -> {
                        refusal = result.reason
                        stage = flow.pairingRefusedNotice()
                    }
                }
            }
        }
    }

    /** F01.04 "Pair with …": start the join from the confirm screen. */
    val onPair: () -> Unit = {
        val current = offer
        if (current != null && stage == OnboardingFlow.Stage.CONFIRM) {
            stage = flow.startPairing()
            joinOffer(current)
        }
    }

    when (stage) {
        // F01.01 welcome: the approved Karga screen. Its two actions open the camera (F01.02–F01.03) and the
        // paste screen (F02).
        OnboardingFlow.Stage.CONNECTION -> com.karga.android.ui.karga.KargaWelcomeScreen(
            onScanCode = {
                cameraMessage = null
                stage = flow.chooseScan()
            },
            onPasteLink = {
                pasteError = null
                stage = flow.choosePaste()
            },
            onTryDemo = onTryDemo,
        )

        // F01.02 permission, F01.03 scanner (the live zxing preview sits inside the approved viewfinder)
        OnboardingFlow.Stage.CAMERA -> KargaCameraStage(
            message = cameraMessage,
            onScanned = onQrScanned,
            onBack = { stage = flow.backToConnection() },
            onPasteLink = {
                pasteError = null
                stage = flow.choosePaste()
            },
        )

        // F02.02 paste a pairing link: parsed on Continue; malformed stays here (F02.05), a refused link returns here (F02.06)
        OnboardingFlow.Stage.PASTE -> KargaPasteLinkScreen(
            value = pasteValue,
            error = pasteError,
            onValueChange = {
                pasteValue = it
                pasteError = null
            },
            onBack = { stage = flow.backToConnection() },
            onContinue = {
                KargaPairingUri.parse(pasteValue.trim()).fold(
                    onSuccess = { parsed ->
                        pasteError = null
                        confirmError = null
                        offer = parsed
                        offerFromPaste = true
                        stage = flow.pasteAccepted()
                    },
                    onFailure = { pasteError = KargaPasteError.Malformed },
                )
            },
        )

        // F01.04 confirm: the server facts this pairing contract does not carry read "Not shared"
        OnboardingFlow.Stage.CONFIRM -> offer?.let { current ->
            KargaConfirmScreen(
                serverName = null,
                address = "${current.host}:${current.port}",
                profile = null,
                dictation = null,
                expiresIn = null,
                deviceName = current.deviceName,
                onDeviceName = {},
                nameEditable = false,
                error = confirmError,
                onPair = onPair,
                onCancel = {
                    offer = null
                    confirmError = null
                    stage = flow.backToConnection()
                },
            )
        }

        // F01.05 progress
        OnboardingFlow.Stage.PAIRING -> KargaPairingProgressScreen(serverName = null)

        // F04.12: the offer carries an address, not a verified name. Try again repeats the join.
        OnboardingFlow.Stage.UNREACHABLE -> offer?.let { current ->
            KargaUnreachableScreen(
                serverName = null,
                address = "${current.host}:${current.port}",
                onTryAgain = {
                    stage = flow.tryAgain()
                    joinOffer(current)
                },
                onOpenTailscale = {
                    context.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE)
                        ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        ?.let(context::startActivity)
                },
            )
        }

        // F01.06 paired: nothing is saved or connected until the user starts chatting
        OnboardingFlow.Stage.PAIRED -> offer?.let { current ->
            KargaPairedScreen(
                serverName = null,
                profile = null,
                dictation = null,
                model = null,
                device = current.deviceName,
                onStart = {
                    if (!starting) {
                        starting = true
                        startChatting(current.host, current.port, current.deviceName, sttBaseUrl, sttToken)
                    }
                },
            )
        }

        // F04.06–F04.09: pairing progress with one refusal notice; Try again returns to the code's source
        OnboardingFlow.Stage.REFUSED -> refusal?.let { reason ->
            KargaRefusalScreen(
                reason = reason,
                onTryAgain = {
                    offer = null
                    confirmError = null
                    pasteError = null
                    stage = flow.refusedTryAgain(fromPaste = offerFromPaste)
                },
            )
        }

        // F03.02: a scanned code the server reports expired
        OnboardingFlow.Stage.EXPIRED -> KargaExpiredScreen(
            serverName = null,
            onScanAgain = {
                offer = null
                stage = flow.expiredScanAgain()
            },
            onPasteLink = {
                offer = null
                pasteError = null
                stage = flow.expiredPaste()
            },
        )
    }
}

private const val TAILSCALE_PACKAGE = "com.tailscale.ipn"
