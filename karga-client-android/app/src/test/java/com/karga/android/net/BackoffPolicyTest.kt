package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Backoff sequence determinism + jitter bounds + cap. */
class BackoffPolicyTest {

    @Test
    fun `nominal sequence is exponential and capped`() {
        val policy = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), policy.sequence(8))
    }

    @Test
    fun `same seed produces the identical jittered sequence`() {
        val expected = BackoffPolicy(jitterRatio = 0.5, random = Random(42)).sequence(10)
        assertEquals(expected, BackoffPolicy(jitterRatio = 0.5, random = Random(42)).sequence(10))
        assertEquals(expected, BackoffPolicy(jitterRatio = 0.5, random = Random(42)).sequence(10))
    }

    @Test
    fun `different seeds diverge`() {
        val a = BackoffPolicy(jitterRatio = 0.5, random = Random(1)).sequence(10)
        val b = BackoffPolicy(jitterRatio = 0.5, random = Random(2)).sequence(10)
        assertTrue("jitter should make sequences differ", a != b)
    }

    @Test
    fun `jitter stays within plus minus half of nominal and never exceeds the cap`() {
        val policy = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.5, random = Random(7))
        policy.sequence(60).forEachIndexed { index, delay ->
            val nominal = policy.nominal(index + 1)
            assertTrue("delay $delay within ±50% of $nominal", delay >= nominal / 2 && delay <= nominal + nominal / 2)
            assertTrue("capped", delay <= 30_000L)
        }
    }

    @Test
    fun `delays are never zero or negative`() {
        val policy = BackoffPolicy(baseMs = 1, maxMs = 10, factor = 2.0, jitterRatio = 0.9, random = Random(3))
        policy.sequence(200).forEach { assertTrue(it >= 1L) }
    }

    @Test
    fun `cap override raises the ceiling for the background loop`() {
        // N8 P3: the background reconnect loop re-caps the ladder at 120 s;
        // the policy default (foreground) stays 30 s.
        val policy = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)
        assertEquals(
            listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 64_000L, 120_000L, 120_000L),
            (1..10).map { policy.next(it, maxMs = 120_000L) },
        )
        assertEquals(30_000L, policy.next(9))
        assertEquals(30_000L, policy.next(9, maxMs = 30_000L))
    }
}
