package com.karga.android.net

import kotlin.random.Random

/**
 * Exponential backoff with jitter, capped — the reconnect scheduler.
 *
 * Pure and injectable: delay computation depends only on the attempt number
 * and the [Random] source, so a seeded [Random] yields a deterministic,
 * assertable sequence (BackoffPolicyTest). The client layer applies the
 * delays through its own (virtualizable) clock.
 *
 * Sequence shape: `delay(n) = min(cap, base * factor^(n-1))` ± jitter,
 * where jitter is a symmetric ±[jitterRatio] fraction of the nominal delay.
 */
class BackoffPolicy(
    private val baseMs: Long = DEFAULT_BASE_MS,
    val maxMs: Long = DEFAULT_MAX_MS,
    private val factor: Double = DEFAULT_FACTOR,
    private val jitterRatio: Double = DEFAULT_JITTER_RATIO,
    private val random: Random = Random.Default,
) {

    /** Nominal (unjittered) delay for attempt [attempt] (1-based), capped at [maxMs] (or an override, N8 P3). */
    fun nominal(attempt: Int, maxMs: Long = this.maxMs): Long {
        require(attempt >= 1) { "attempt is 1-based" }
        val exp = baseMs * Math.pow(factor, (attempt - 1).toDouble())
        return minOf(maxMs, exp.toLong().coerceAtLeast(baseMs))
    }

    /** Next delay: nominal ± jitter (bounded to [1, maxMs]). */
    fun next(attempt: Int, maxMs: Long = this.maxMs): Long {
        val n = nominal(attempt, maxMs)
        if (jitterRatio <= 0.0) return n
        val spread = (n * jitterRatio).toLong()
        val jitter = if (spread > 0) random.nextLong(-spread, spread + 1) else 0L
        return (n + jitter).coerceIn(1L, maxMs)
    }

    /** Deterministic preview of the first [count] delays (tests, diagnostics). */
    fun sequence(count: Int): List<Long> = (1..count).map { next(it) }

    companion object {
        const val DEFAULT_BASE_MS = 500L
        const val DEFAULT_MAX_MS = 30_000L
        const val DEFAULT_FACTOR = 2.0
        const val DEFAULT_JITTER_RATIO = 0.5
    }
}
