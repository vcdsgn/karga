package com.karga.android.ui.karga.pairing

/**
 * What the scanner's camera preview is doing (F01.03, F01.08, F01.09).
 * [STARTING] until the first frame arrives; [LIVE] while frames arrive; [NO_FEED] after a camera
 * error, or when the camera has not started within [FEED_START_TIMEOUT_MS].
 */
enum class CameraFeed { STARTING, LIVE, NO_FEED }

/** How long the scanner stays on "Starting camera…" before it reports no feed (decision to confirm). */
const val FEED_START_TIMEOUT_MS = 8_000L

/** The three scanner lines a feed state chooses between: headline, hint under the viewfinder, paste action. */
internal data class ScanCopy(val title: String, val hint: String, val paste: String)

internal fun scanCopy(feed: CameraFeed): ScanCopy = when (feed) {
    CameraFeed.LIVE -> ScanCopy(KargaPairingCopy.SCAN_INSTRUCTION, KargaPairingCopy.SCAN_EXPIRY, KargaPairingCopy.SCAN_PASTE)
    CameraFeed.STARTING -> ScanCopy(KargaPairingCopy.SCAN_STARTING, KargaPairingCopy.SCAN_STARTING_HINT, KargaPairingCopy.SCAN_PASTE_CODE)
    CameraFeed.NO_FEED -> ScanCopy(KargaPairingCopy.SCAN_NO_FEED, KargaPairingCopy.SCAN_NO_FEED_HINT, KargaPairingCopy.SCAN_PASTE_CODE)
}
