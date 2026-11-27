package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N14 — the pure delivery policies: the fallback's mode gate (R4c §5 D),
 * the register timing policy (contract §2.2), and the Settings row copy.
 */
class PushPolicyTest {

    // ── FallbackPolicy: WorkManager runs unless push is confirmed ──────

    @Test
    fun `the fallback runs for every non-confirmed mode`() {
        assertTrue("Checking has not resolved yet", FallbackPolicy.shouldRun(DeliveryMode.Checking))
        DeliveryMode.Reason.entries.forEach { reason ->
            assertTrue("fallback($reason)", FallbackPolicy.shouldRun(DeliveryMode.Fallback(reason)))
        }
    }

    @Test
    fun `a confirmed push registration cancels the fallback worker`() {
        assertFalse(FallbackPolicy.shouldRun(DeliveryMode.PushInstant))
    }

    @Test
    fun `the fallback cadence and identity are pinned to the contract`() {
        assertEquals("~15 minutes (R4c §5 D)", 15, FallbackPolicy.INTERVAL_MINUTES)
        assertEquals("karga-fallback-sync", FallbackPolicy.UNIQUE_WORK_NAME)
    }

    // ── PushRegistrationPolicy: when to attempt a register ─────────────

    private val now = 1_000_000L

    @Test
    fun `no token - no attempt`() {
        assertFalse(
            PushRegistrationPolicy.shouldAttempt(
                token = null, registeredToken = null, registeredAtMs = null, lastAttemptAtMs = null, nowMs = now,
            ),
        )
    }

    @Test
    fun `an unregistered token attempts at once`() {
        assertTrue(
            PushRegistrationPolicy.shouldAttempt(
                token = "t", registeredToken = null, registeredAtMs = null, lastAttemptAtMs = null, nowMs = now,
            ),
        )
    }

    @Test
    fun `a confirmed token rests until the monthly refresh`() {
        val args = { at: Long?, last: Long? ->
            PushRegistrationPolicy.shouldAttempt(
                token = "t", registeredToken = "t", registeredAtMs = at, lastAttemptAtMs = last, nowMs = now,
            )
        }
        assertFalse("fresh registration", args(now, null))
        assertTrue("30 days passed - FCM GCs inactive tokens (§2.2 (c))", args(now - PushRegistrationPolicy.MONTHLY_REFRESH_MS, null))
        assertFalse("a null timestamp is treated as fresh (never seen)", args(null, null))
        assertTrue(
            "a different token registers immediately",
            PushRegistrationPolicy.shouldAttempt(
                token = "t2", registeredToken = "t1", registeredAtMs = now, lastAttemptAtMs = null, nowMs = now,
            ),
        )
    }

    @Test
    fun `a recent failed attempt waits out the backoff`() {
        val args = { last: Long? ->
            PushRegistrationPolicy.shouldAttempt(
                token = "t", registeredToken = null, registeredAtMs = null, lastAttemptAtMs = last, nowMs = now,
            )
        }
        assertFalse("5 minutes ago", args(now - 5 * 60_000))
        assertTrue("11 minutes ago - past the 10 min backoff", args(now - PushRegistrationPolicy.RETRY_BACKOFF_MS - 1))
        assertTrue("never attempted", args(null))
    }

    // ── DeliveryMode copy (the Settings row) ───────────────────────────

    @Test
    fun `the settings row copy is pinned`() {
        assertEquals("Checking…", DeliveryMode.Checking.label())
        assertEquals("Push (instant)", DeliveryMode.PushInstant.label())
        assertNull(DeliveryMode.Checking.reasonLine())
        assertNull(DeliveryMode.PushInstant.reasonLine())

        DeliveryMode.Reason.entries.forEach { reason ->
            val mode = DeliveryMode.Fallback(reason)
            assertEquals("Fallback (every 15 min)", mode.label())
            assertTrue("every fallback shows a reason (${mode.reasonLine()})", !mode.reasonLine().isNullOrBlank())
        }
    }
}
