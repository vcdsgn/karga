package com.karga.android.ui.karga.pairing

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaScrim

/** Copy from Figma F04.03 and F03.02. The server name falls back to "this server", as elsewhere. */
internal object KargaNoticeCopy {
    const val UNREACHABLE_BODY = "This phone and %s need to be on the same tailnet. Open Tailscale on this phone, check it's connected, then try again."
    const val UNREACHABLE_ADDRESS_BODY = "Check that this phone and the server are connected to your tailnet, then try again."
    const val UNREACHABLE_TITLE = "Can't reach %s"
    const val UNREACHABLE_TRY = "Try again"
    const val UNREACHABLE_OPEN = "Open Tailscale"
    const val EXPIRED_TITLE = "This code has expired"
    const val EXPIRED_BODY = "Run karga pair on %s again, then scan the new code."
    const val EXPIRED_SCAN_AGAIN = "Scan again"
    const val EXPIRED_PASTE = "Paste a link instead"
}

/**
 * F04.03/F04.12: the pairing progress underneath, dimmed, with the "Can't reach" notice sheet on top.
 * When only the pairing address is known, show it without treating it as a server name.
 * Try again repeats the join; Open Tailscale asks the platform to open the Tailscale app.
 */
@Composable
fun KargaUnreachableScreen(
    serverName: String?,
    onTryAgain: () -> Unit,
    onOpenTailscale: () -> Unit,
    modifier: Modifier = Modifier,
    address: String? = null,
) {
    val target = serverName ?: address
    val body = if (serverName == null && address != null) {
        KargaNoticeCopy.UNREACHABLE_ADDRESS_BODY
    } else {
        KargaNoticeCopy.UNREACHABLE_BODY.format(serverName ?: "this server")
    }
    Box(modifier.fillMaxSize()) {
        KargaPairingProgressScreen(serverName = target)
        KargaScrim()
        Column(Modifier.fillMaxSize(), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Bottom) {
            KargaNoticeSheet(
                icon = R.drawable.karga_icon_wifi_off,
                iconCircle = KargaTokenColors.bgDangerSoft,
                iconTint = KargaTokenColors.iconDanger,
                title = KargaNoticeCopy.UNREACHABLE_TITLE.format(target ?: "this server"),
                body = body,
                primaryLabel = KargaNoticeCopy.UNREACHABLE_TRY,
                onPrimary = onTryAgain,
                secondaryLabel = KargaNoticeCopy.UNREACHABLE_OPEN,
                onSecondary = onOpenTailscale,
            )
        }
    }
}

/**
 * F03.02: the expired-code notice over the scanner. Scan again returns to the scanner; the
 * paste fallback goes to F02.02. Nothing here decides *when* a code is expired.
 */
@Composable
fun KargaExpiredScreen(serverName: String?, onScanAgain: () -> Unit, onPasteLink: () -> Unit, modifier: Modifier = Modifier) {
    val name = serverName ?: "this server"
    Box(modifier.fillMaxSize()) {
        KargaScanScreen(onClose = {}, onPasteLink = onPasteLink)
        KargaScrim()
        Column(Modifier.fillMaxSize(), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Bottom) {
            KargaNoticeSheet(
                icon = R.drawable.karga_icon_clock_warning,
                iconCircle = KargaTokenColors.bgWarningSoft,
                iconTint = KargaTokenColors.iconWarning,
                title = KargaNoticeCopy.EXPIRED_TITLE,
                body = KargaNoticeCopy.EXPIRED_BODY.format(name),
                primaryLabel = KargaNoticeCopy.EXPIRED_SCAN_AGAIN,
                onPrimary = onScanAgain,
                secondaryLabel = KargaNoticeCopy.EXPIRED_PASTE,
                onSecondary = onPasteLink,
            )
        }
    }
}
