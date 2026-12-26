package com.karga.android.ui.karga.kit

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * This app's page in Android's settings, where a permission refused for good is given (the camera after F01.10, the
 * microphone from F09.03). False when the page could not be opened: nothing else happens then.
 */
internal fun Context.openAppSettings(): Boolean = runCatching {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
}.getOrDefault(false)

/**
 * A runtime permission request shown over the screen behind it (Figma: `Scrim` + `Dialog`).
 * The dialog sits 36 dp in from each side, at [topOffset] from the top, as drawn on F01.02 and F07.02.
 * Denying returns the user to [base]; nothing is requested until the user chooses Allow.
 */
@Composable
fun KargaPermissionOverlay(
    title: String,
    body: String,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    topOffset: Dp,
    modifier: Modifier = Modifier,
    base: @Composable () -> Unit,
) {
    val metrics = rememberKargaMetrics()
    Box(modifier.fillMaxSize()) {
        base()
        KargaScrim()
        Box(
            Modifier.fillMaxSize().padding(start = metrics.gutter(36.dp), end = metrics.gutter(36.dp), top = metrics.offset(topOffset)),
            contentAlignment = Alignment.TopCenter,
        ) {
            KargaDialog(
                title = title,
                body = body,
                cancelLabel = "Don't allow",
                onCancel = onDeny,
                confirmLabel = "While using the app",
                onConfirm = onAllow,
            )
        }
    }
}
