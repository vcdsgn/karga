package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1: the acquire policy as decisions — resume-not-create on reopen, and
 * Desktop's gone-session truth table (`goneSessionVerdict`,
 * apps/desktop use-session-actions/utils.test.ts).
 */
class SessionRecoveryTest {

    private val own = SessionStore.OwnSession(
        storedSessionId = "20261002_012213_7ffe46",
        runtimeSessionId = "e6daefa9",
    )

    /** THE reopen bug: a persisted own session resumes — it never re-creates, however many reopens. */
    @Test
    fun `reopen resumes the stored session, never creates`() {
        repeat(3) { // V force-stopped and reopened three times
            assertEquals(
                SessionRecovery.AcquirePlan.ResumeOwn("20261002_012213_7ffe46"),
                SessionRecovery.acquirePlan(own),
            )
        }
    }

    /** First launch only: no handle → create. Blank stored ids count as no handle. */
    @Test
    fun `first launch creates fresh`() {
        assertEquals(SessionRecovery.AcquirePlan.CreateFresh, SessionRecovery.acquirePlan(null))
        assertEquals(
            SessionRecovery.AcquirePlan.CreateFresh,
            SessionRecovery.acquirePlan(SessionStore.OwnSession(storedSessionId = "", runtimeSessionId = "abc12345")),
        )
    }

    /** Desktop's truth table verbatim (`goneSessionVerdict` test's four pinned cases). */
    @Test
    fun `gone verdict mirrors desktop`() {
        fun v(created: Boolean, listed: Boolean, switching: Boolean) =
            SessionRecovery.resumeFailureVerdict(created, listed, switching)

        // desktop: goneSessionVerdict({ createdThisRun: false, stillListed: false, switchInFlight: false }) === 'draft'
        assertEquals(SessionRecovery.ResumeFailureVerdict.GONE, v(false, false, false))
        // …switchInFlight: true → 'retry'
        assertEquals(SessionRecovery.ResumeFailureVerdict.RETRY, v(false, false, true))
        // …stillListed: true → 'retry'
        assertEquals(SessionRecovery.ResumeFailureVerdict.RETRY, v(false, true, false))
        // …createdThisRun: true → 'retry'
        assertEquals(SessionRecovery.ResumeFailureVerdict.RETRY, v(true, false, false))
    }

    @Test
    fun `gone verdict full truth table`() {
        val cases = listOf(
            Triple(false, false, false), // calm, unlisted, not ours → GONE (visible fallback)
            Triple(false, false, true), // switch in flight → RETRY
            Triple(false, true, false), // still listed somewhere → RETRY
            Triple(true, false, false), // created this run → RETRY
            Triple(true, true, true),
        )
        val expected = listOf(
            SessionRecovery.ResumeFailureVerdict.GONE,
            SessionRecovery.ResumeFailureVerdict.RETRY,
            SessionRecovery.ResumeFailureVerdict.RETRY,
            SessionRecovery.ResumeFailureVerdict.RETRY,
            SessionRecovery.ResumeFailureVerdict.RETRY,
        )
        cases.zip(expected).forEach { (c, want) ->
            assertEquals(want, SessionRecovery.resumeFailureVerdict(c.first, c.second, c.third))
        }
    }

    /**
     * A stale-RUNTIME 4001 (prompt.submit into a detached/reaped runtime —
     * the 22:40 signature) recovers by RESUME of the stored id, never by
     * minting a fresh stored session (the A16 recovery that produced
     * `history=0` sessions).
     */
    @Test
    fun `stale runtime id recovers to resume, not create`() {
        assertEquals(
            SessionRecovery.AcquirePlan.ResumeOwn("20261002_012213_7ffe46"),
            SessionRecovery.staleRuntimeRecovery(own),
        )
        // even with a live handle gone, first-launch rules apply — never a blind create with an own present
        assertTrue(SessionRecovery.acquirePlan(own) is SessionRecovery.AcquirePlan.ResumeOwn)
    }

    // ── N13 (Fix 1): the empty-own-handle decision ─────────────────────

    private fun row(id: String, messageCount: Long) =
        SessionRecovery.ListedSessionRow(storedId = id, messageCount = messageCount)

    /** R4a's pinned case: [A(mc=20), B(mc=2)] → open A visibly, newest non-empty first. */
    @Test
    fun `empty own handle opens the newest non-empty listed chat`() {
        assertEquals(
            SessionRecovery.EmptyOwnHandlePlan.OpenVisibly("A", SessionRecovery.EMPTY_OWN_HANDLE_SWITCH_LINE),
            SessionRecovery.emptyOwnHandlePlan(
                resumeCount = 0,
                localRowsEmpty = true,
                listedRows = listOf(row("A", 20), row("B", 2)),
            ),
        )
    }

    /** The newest non-empty row decides — a leading empty row is skipped, order (recency) beats size. */
    @Test
    fun `the first non-empty row wins even when a later one is bigger`() {
        assertEquals(
            SessionRecovery.EmptyOwnHandlePlan.OpenVisibly("new-but-small", SessionRecovery.EMPTY_OWN_HANDLE_SWITCH_LINE),
            SessionRecovery.emptyOwnHandlePlan(
                resumeCount = 0,
                localRowsEmpty = true,
                listedRows = listOf(row("empty-newest", 0), row("new-but-small", 2), row("old-but-big", 500)),
            ),
        )
    }

    /** No candidate at all → bind empty WITH a status row — never a silent blank. */
    @Test
    fun `empty own handle with no listed chats binds empty with a status row`() {
        assertEquals(
            SessionRecovery.EmptyOwnHandlePlan.BindEmptyWithStatus,
            SessionRecovery.emptyOwnHandlePlan(resumeCount = 0, localRowsEmpty = true, listedRows = emptyList()),
        )
        assertEquals(
            "all-empty list is the same as no list",
            SessionRecovery.EmptyOwnHandlePlan.BindEmptyWithStatus,
            SessionRecovery.emptyOwnHandlePlan(resumeCount = 0, localRowsEmpty = true, listedRows = listOf(row("A", 0), row("B", 0))),
        )
    }

    /** The defense only arms on an empty resume of an empty local thread. */
    @Test
    fun `a healthy resume or a non-empty local thread keeps the own handle`() {
        assertEquals(
            SessionRecovery.EmptyOwnHandlePlan.KeepOwnHandle,
            SessionRecovery.emptyOwnHandlePlan(resumeCount = 242, localRowsEmpty = true, listedRows = listOf(row("A", 20))),
        )
        assertEquals(
            SessionRecovery.EmptyOwnHandlePlan.KeepOwnHandle,
            SessionRecovery.emptyOwnHandlePlan(resumeCount = 0, localRowsEmpty = false, listedRows = listOf(row("A", 20))),
        )
    }

    // ── FX1-3 (AUD1 F4): the stable-miss window ───────────────────────────

    /** First miss anywhere: recorded, retried — one miss NEVER mints (the 01:48 `418c31` mint). */
    @Test
    fun `a first miss is recorded and retried`() {
        assertEquals(
            SessionRecovery.StableMissVerdict.Record(SessionRecovery.StableMissState("st-x", 1_000)),
            SessionRecovery.stableMissVerdict(prior = null, storedId = "st-x", nowMs = 1_000),
        )
    }

    /** A miss for a different id restarts the window — verdicts never cross sessions. */
    @Test
    fun `a miss for another id restarts the window`() {
        assertEquals(
            SessionRecovery.StableMissVerdict.Record(SessionRecovery.StableMissState("st-y", 9_000)),
            SessionRecovery.stableMissVerdict(prior = SessionRecovery.StableMissState("st-x", 1_000), storedId = "st-y", nowMs = 9_000),
        )
    }

    /** Misses closer than the gap KEEP the first observation's clock — a 2 s retry
     *  ladder must not be able to outpace the 5 s stability requirement. */
    @Test
    fun `misses closer than the gap keep the original window`() {
        assertEquals(
            SessionRecovery.StableMissVerdict.KeepWindow,
            SessionRecovery.stableMissVerdict(prior = SessionRecovery.StableMissState("st-x", 1_000), storedId = "st-x", nowMs = 4_999),
        )
    }

    /** The second calm observation ≥ STABLE_MISS_GAP_MS after the first is the only mint proof. */
    @Test
    fun `a second miss five seconds apart is gone`() {
        assertEquals(
            SessionRecovery.StableMissVerdict.Gone,
            SessionRecovery.stableMissVerdict(prior = SessionRecovery.StableMissState("st-x", 1_000), storedId = "st-x", nowMs = 6_000),
        )
        assertEquals("exactly at the gap counts", SessionRecovery.StableMissVerdict.Gone, SessionRecovery.stableMissVerdict(
            prior = SessionRecovery.StableMissState("st-x", 1_000), storedId = "st-x", nowMs = 1_000 + SessionRecovery.STABLE_MISS_GAP_MS,
        ))
    }
}
