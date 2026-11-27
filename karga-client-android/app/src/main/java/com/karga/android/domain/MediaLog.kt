package com.karga.android.domain

/**
 * N18-C — the phone keeps a record. Every media outcome (claim, fetch,
 * install, save) emits ONE line: kind, status, detail — never a full path,
 * never file content. The production sink (attached once by the runtime)
 * writes the same line to logcat under [TAG] and into the N14 in-app
 * push log, so the PM can read what happened without adb.
 *
 * Pure Kotlin on purpose: `MediaDelivery` and `ApkInstall` stay
 * JVM-testable; a sink failure is swallowed (a log line may never break
 * a delivery).
 */
object MediaLog {

    /** The one logcat tag every media outcome line carries. */
    const val TAG = "KargaMedia"

    const val KIND_CLAIM = "MEDIA_CLAIM"
    const val KIND_FETCH = "MEDIA_FETCH"
    const val KIND_INSTALL = "MEDIA_INSTALL"
    /** K57: an APK saved like any other file (save-launched, save-cancelled, save-written, save-failed). */
    const val KIND_SAVE = "MEDIA_SAVE"

    fun interface Sink {
        fun outcome(kind: String, status: String, detail: String)
    }

    @Volatile
    private var sink: Sink? = null

    /** Attach the production sink (or null to detach — tests do both). */
    fun attach(s: Sink?) {
        sink = s
    }

    /** One line per outcome; detail is from the fixed copy vocabulary, never a path. */
    fun outcome(kind: String, status: String, detail: String = "") {
        runCatching { sink?.outcome(kind, status, detail) }
    }
}
