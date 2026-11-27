package com.karga.android.ui.onboarding

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.karga.android.ui.karga.pairing.CameraFeed
import com.karga.android.ui.karga.pairing.FEED_START_TIMEOUT_MS
import com.karga.android.ui.karga.pairing.KargaCameraBlockedScreen
import com.karga.android.ui.karga.pairing.KargaPermissionScreen
import com.karga.android.ui.karga.pairing.KargaScanScreen
import kotlinx.coroutines.delay

/** Where the camera stage is: asking (F01.02), scanning (F01.03, F01.08, F01.09), or refused (F01.10). */
private enum class CameraAccess { ASK, GRANTED, BLOCKED }

/**
 * F01.02 → F01.03 / F01.08 / F01.09 / F01.10: the camera stage.
 * "Don't allow" on F01.02 returns to the welcome screen, where paste stays available.
 * Refusing the system prompt shows F01.10 instead. Scan again asks again while Android allows it,
 * otherwise it opens this app's settings; returning from settings re-checks the permission.
 */
@Composable
internal fun KargaCameraStage(
    message: String?,
    onScanned: (String) -> Unit,
    onBack: () -> Unit,
    onPasteLink: () -> Unit,
) {
    val context = LocalContext.current
    var access by remember {
        mutableStateOf(if (isCameraGranted(context)) CameraAccess.GRANTED else CameraAccess.ASK)
    }
    /** The preview's state while scanning; Starting until the camera reports, No feed after an error or timeout. */
    var feed by remember { mutableStateOf(CameraFeed.STARTING) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        access = if (ok) CameraAccess.GRANTED else CameraAccess.BLOCKED
    }
    val askForCamera: () -> Unit = { permission.launch(Manifest.permission.CAMERA) }
    val scanAgain: () -> Unit = {
        // Android stops prompting after a permanent refusal; then only the system settings can grant it
        if ((context as? Activity)?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true) {
            askForCamera()
        } else {
            openAppSettings(context)
        }
    }

    val owner = context as? LifecycleOwner
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && isCameraGranted(context)) access = CameraAccess.GRANTED
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    // a camera that never reports a frame is no feed (F01.09), not an endless "Starting camera…"
    LaunchedEffect(access, feed) {
        if (access == CameraAccess.GRANTED && feed == CameraFeed.STARTING) {
            delay(FEED_START_TIMEOUT_MS)
            feed = CameraFeed.NO_FEED
        }
    }

    when (access) {
        CameraAccess.GRANTED -> KargaScanScreen(
            onClose = onBack,
            onPasteLink = onPasteLink,
            message = message,
            feed = feed,
            preview = { QrPreview(onScanned = onScanned, onFeed = { feed = it }) },
        )
        CameraAccess.BLOCKED -> KargaCameraBlockedScreen(
            onClose = onBack,
            onScanAgain = scanAgain,
            onPasteLink = onPasteLink,
        )
        CameraAccess.ASK -> KargaPermissionScreen(
            onAllow = askForCamera,
            onDeny = onBack,
        )
    }
}

private fun isCameraGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}
