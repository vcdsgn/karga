package com.karga.android.ui.karga.pairing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.pairing.Refusal
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSpinner
import com.karga.android.ui.karga.kit.rememberKargaMetrics

/** Copy from Figma F04.06–F04.09. The backdrop reads as drawn in those frames. */
internal object KargaRefusalCopy {
    const val BACKDROP_TITLE = "Pair this phone"
    const val BACKDROP_BODY = "Checking the pairing code."
    const val TRY_AGAIN = "Try again"
}

/** One refused join as its notice reads. */
data class KargaRefusalNotice(val title: String, val body: String)

/**
 * The notice for a join the server refused, or null when that refusal has its own screen:
 * an expired code is F03.02 and an already-paired phone stays on the confirm screen.
 */
fun kargaRefusalNotice(reason: Refusal): KargaRefusalNotice? = when (reason) {
    Refusal.SignatureRejected -> KargaRefusalNotice(
        "Phone key not verified",
        "The server couldn\u2019t verify this phone\u2019s key. Start again with a fresh code.",
    )
    Refusal.NoSession -> KargaRefusalNotice(
        "Code is no longer active",
        "Run karga pair on your server, then scan the new code.",
    )
    Refusal.BadRequest -> KargaRefusalNotice(
        "Pairing request refused",
        "Get a new pairing code from the server for this phone.",
    )
    Refusal.RateLimited -> KargaRefusalNotice(
        "Too many attempts",
        "Wait before trying to pair again.",
    )
    Refusal.Expired, Refusal.AlreadyPaired -> null
}

/**
 * F04.06–F04.09: the pairing backdrop, dimmed, with one refusal notice on top. Its only action,
 * Try again, returns the caller to where the code came from.
 */
@Composable
fun KargaRefusalScreen(reason: Refusal, onTryAgain: () -> Unit, modifier: Modifier = Modifier) {
    val notice = kargaRefusalNotice(reason) ?: return
    Box(modifier.fillMaxSize()) {
        KargaRefusalBackdrop()
        KargaScrim()
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            KargaNoticeSheet(
                icon = R.drawable.karga_icon_clock_danger,
                iconCircle = KargaTokenColors.bgDangerSoft,
                iconTint = KargaTokenColors.iconDanger,
                title = notice.title,
                body = notice.body,
                primaryLabel = KargaRefusalCopy.TRY_AGAIN,
                onPrimary = onTryAgain,
            )
        }
    }
}

@Composable
private fun KargaRefusalBackdrop() {
    Column(
        Modifier
            .fillMaxSize()
            .background(KargaTokenColors.canvas)
            .windowInsetsPadding(WindowInsets.systemBars)
            .padding(horizontal = rememberKargaMetrics().gutter(16.dp), vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KargaSpinner()
        Spacer(Modifier.height(16.dp))
        BasicText(
            KargaRefusalCopy.BACKDROP_TITLE,
            style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center),
        )
        Spacer(Modifier.height(16.dp))
        BasicText(
            KargaRefusalCopy.BACKDROP_BODY,
            style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
        )
    }
}
