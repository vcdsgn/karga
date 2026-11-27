package com.karga.android.net

/**
 * FX1-4 (AUD1 F5): a TTL gate for connect-time REST pulls. Success marks
 * the window; a reconnect inside the window serves what is already held.
 * Failures never close the window (the next Online tick may retry), and
 * success elsewhere in the app (an explicit force) resets it.
 */
class FetchTtl(
    private val ttlMs: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var successAtMs: Long = Long.MIN_VALUE / 2

    /** True when a fresh-enough payload is NOT held (i.e. a fetch is due). */
    fun shouldFetch(): Boolean = now() - successAtMs >= ttlMs

    /** Marks a successful fetch — closes the window for [ttlMs]. */
    fun markFetched() {
        successAtMs = now()
    }
}
