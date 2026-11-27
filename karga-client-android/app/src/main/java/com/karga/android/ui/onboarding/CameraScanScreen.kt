package com.karga.android.ui.onboarding

import android.Manifest
import android.content.pm.PackageManager
import android.view.LayoutInflater
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.karga.android.R
import com.karga.android.ui.karga.pairing.CameraFeed
import android.os.Handler
import android.os.Looper

/**
 * Camera page pieces (Figma 4:144, [CameraSpec]) used by [ConnectionScreen],
 * whose frame the camera page shares: the live preview embedded in the
 * viewfinder, the back button, and the camera permission.
 *
 * Scanning is zxing-android-embedded's [BarcodeView] (already a dependency,
 * so nothing new ships): QR only, centre-cropped, decoded continuously and
 * de-duplicated by [QrScanGate]; decoded text goes to the caller, which turns
 * karga-pair:// URIs into the pairing flow (the legacy vexline-pair:// scheme is removed).
 */

/** Camera permission state; asks once when the camera page becomes [active]. */
@Composable
internal fun rememberCameraGranted(active: Boolean, onDenied: () -> Unit): Boolean {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        if (!ok) onDenied()
    }
    LaunchedEffect(active) {
        if (active && !granted) permission.launch(Manifest.permission.CAMERA)
    }
    return granted
}

/** Back button (4:1303): 44dp circle, white @ 4%, the 20dp Figma arrow. */
@Composable
internal fun CameraBackButton(alpha: () -> Float, enabled: Boolean, onBack: () -> Unit) {
    Box(
        modifier = Modifier
            .offset(x = CameraSpec.BACK_X.dp, y = CameraSpec.BACK_Y.dp)
            .size(CameraSpec.BACK_SIZE.dp)
            .graphicsLayer { this.alpha = alpha() }
            .clip(CircleShape)
            .background(Color.White.copy(alpha = CameraSpec.BACK_FILL_ALPHA))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onBack,
            )
            .semantics { contentDescription = "Back" },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_camera_back),
            contentDescription = null,
            modifier = Modifier.size(CameraSpec.BACK_ICON.dp),
        )
    }
}

/**
 * The embedded zxing preview, tied to the host lifecycle. [onFeed] reports whether the camera
 * has started ([CameraFeed.LIVE]) or failed ([CameraFeed.NO_FEED]); the scanner copy follows it.
 */
@Composable
internal fun QrPreview(onScanned: (String) -> Unit, onFeed: (CameraFeed) -> Unit = {}) {
    val context = LocalContext.current
    val owner = context as? LifecycleOwner
    val gate = remember { QrScanGate() }
    val holder = remember { arrayOfNulls<BarcodeView>(1) }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> holder[0]?.resume()
                Lifecycle.Event.ON_PAUSE -> holder[0]?.pause()
                else -> Unit
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose {
            owner?.lifecycle?.removeObserver(observer)
            holder[0]?.pause()
        }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            (LayoutInflater.from(ctx).inflate(R.layout.view_qr_scan, null) as BarcodeView).also { view ->
                holder[0] = view
                view.addStateListener(feedListener(onFeed))
                view.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
                view.decodeContinuous(
                    BarcodeCallback { result ->
                        val text = result?.text ?: return@BarcodeCallback
                        if (gate.accept(text, System.currentTimeMillis())) onScanned(text)
                    },
                )
                if (owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) view.resume()
            }
        },
    )
}

/**
 * Maps zxing's camera callbacks to [CameraFeed]. zxing may call them off the main thread, so the
 * report is posted to the main looper before it reaches Compose state. Sizing and close events
 * do not change the feed.
 */
private fun feedListener(onFeed: (CameraFeed) -> Unit): CameraPreview.StateListener {
    val main = Handler(Looper.getMainLooper())
    return object : CameraPreview.StateListener {
        override fun previewSized() = Unit
        override fun previewStarted() {
            main.post { onFeed(CameraFeed.LIVE) }
        }
        override fun previewStopped() = Unit
        override fun cameraError(error: Exception?) {
            main.post { onFeed(CameraFeed.NO_FEED) }
        }
        override fun cameraClosed() = Unit
    }
}
