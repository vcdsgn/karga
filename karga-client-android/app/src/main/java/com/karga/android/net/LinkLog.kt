package com.karga.android.net

/**
 * Link stability (BRIEF "Link stability", 2026-12-02): the one place `net/` logs about the connection on the device,
 * under a tag V can filter (`adb logcat -s KargaLink:*`). Content-free lines only: counts, method names, never ids or
 * params. A JVM test has no `android.util.Log`; there the call is a no-op rather than a crash, so the plain-JVM client
 * tests (no Robolectric) keep running and pass their own sink to [OutboundRateGuard] instead.
 */
internal object LinkLog {
    const val TAG = "KargaLink"

    fun warn(line: String) {
        runCatching { android.util.Log.w(TAG, line) }
    }

    fun info(line: String) {
        runCatching { android.util.Log.i(TAG, line) }
    }
}
