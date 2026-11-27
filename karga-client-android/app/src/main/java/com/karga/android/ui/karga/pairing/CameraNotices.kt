package com.karga.android.ui.karga.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaScrim

/** Copy from Figma F01.10. */
internal object KargaCameraBlockedCopy {
    const val TITLE = "Camera access is off"
    const val BODY = "Allow camera access in Android settings to scan, or paste the same pairing code."
    const val SCAN_AGAIN = "Scan again"
    const val PASTE = "Paste a link instead"
}

/**
 * F01.10: the camera is refused, so the scanner stands empty behind a notice. Scan again is the
 * caller's decision (ask again, or open settings when Android will not ask); paste always stays available.
 */
@Composable
fun KargaCameraBlockedScreen(
    onClose: () -> Unit,
    onScanAgain: () -> Unit,
    onPasteLink: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        KargaScanScreen(onClose = onClose, onPasteLink = onPasteLink)
        KargaScrim()
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            KargaNoticeSheet(
                icon = R.drawable.karga_icon_scan_blocked,
                iconCircle = KargaTokenColors.bgWarningSoft,
                iconTint = KargaTokenColors.iconWarning,
                title = KargaCameraBlockedCopy.TITLE,
                body = KargaCameraBlockedCopy.BODY,
                primaryLabel = KargaCameraBlockedCopy.SCAN_AGAIN,
                onPrimary = onScanAgain,
                secondaryLabel = KargaCameraBlockedCopy.PASTE,
                onSecondary = onPasteLink,
            )
        }
    }
}
