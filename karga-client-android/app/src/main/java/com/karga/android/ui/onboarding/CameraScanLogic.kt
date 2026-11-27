package com.karga.android.ui.onboarding

import com.karga.android.pairing.KargaPairingUri
import com.karga.android.pairing.PairingOffer

/**
 * Canonical Camera-page geometry (Figma "Exploration" 4:144, file
 * 5C1fMoGVfpbzqGC0sAT0wd). Frame is 412x917dp on #0d0d0d; the system draws
 * the status and gesture bars.
 */
object CameraSpec {
    const val FRAME_W = 412f
    const val FRAME_H = 917f
    const val BG = 0xFF0D0D0D

    // back button (4:1303): 44dp circle, white @ 4%, 20dp arrow icon (4:1311) with 12dp padding
    const val BACK_X = 24f
    const val BACK_Y = 90f
    const val BACK_SIZE = 44f
    const val BACK_ICON = 20f
    const val BACK_FILL_ALPHA = 0.04f

    // camera viewport (4:193): black, 24dp radius, centered horizontally
    const val VIEWPORT_X = 24f
    const val VIEWPORT_Y = 201.59f
    const val VIEWPORT_W = 364f
    const val VIEWPORT_H = 513.826f
    const val VIEWPORT_RADIUS = 24f
}

/** What a decoded QR means for pairing. */
sealed interface QrScanResult {
    data class Valid(val payload: PairingOffer) : QrScanResult
    data object InvalidPairingCode : QrScanResult
}

fun classifyQr(contents: String): QrScanResult =
    KargaPairingUri.parse(contents).getOrNull()?.let { QrScanResult.Valid(it) } ?: QrScanResult.InvalidPairingCode

/**
 * Debounces the continuous decoder: the same code re-decodes every frame,
 * so a code is accepted once, then ignored for [cooldownMs] (a different
 * code is accepted immediately).
 */
class QrScanGate(private val cooldownMs: Long = 2_000L) {
    private var lastText: String? = null
    private var lastAtMs = Long.MIN_VALUE

    fun accept(text: String, nowMs: Long): Boolean {
        val repeat = text == lastText && nowMs - lastAtMs < cooldownMs
        if (repeat) return false
        lastText = text
        lastAtMs = nowMs
        return true
    }
}
