package com.karga.android.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N14 (R4c §1, §5, §7) — the wake/hold matrix, JVM-provable end to end. Every
 * cell answers one question: while BACKGROUNDED, does the app hold (socket +
 * FGS) or release (no socket, no FGS, no timers)? Constants pinned:
 * 90 s grace, 3 min idle grace (K53), 15 min ceiling, 20 s must-post.
 *
 * N14.1 (R4f M1): foreground is a lifecycle FACT passed into [PushWakeMachine.onWake]
 * (from the started-activity tracker), never machine state — a process born
 * without a started activity (push cold start, fallback worker, service
 * restart) is background and its first wake must OPEN.
 */
class PushWakeMachineTest {

    private var now = 0L
    private fun machine() = PushWakeMachine(now = { now })

    private fun reason(m: PushWakeMachine): HoldReason = (m.evaluate() as HoldDecision.Hold).reason

    @Test
    fun `a wake while foreground is ignored - the lifecycle fact decides, not machine state`() {
        val m = machine()
        m.onTurnStart("s1") // even a live turn: the activity owns the socket (row 1)
        assertTrue(m.onWake(WakeTrigger.DOORBELL, foreground = true) is WakeOutcome.Ignored)
        assertEquals(HoldDecision.Release, m.evaluate())
        assertNull(m.nextDeadline())
    }

    @Test
    fun `a process born by a push is background - the first doorbell wakes it (R4f M1)`() {
        val m = machine() // cold-born: no activity ever started, onBackgrounded never ran
        val outcome = m.onWake(WakeTrigger.DOORBELL, foreground = false)
        assertTrue("the lifecycle fact wins over the machine's stale default", outcome is WakeOutcome.Opened)
        assertEquals(HoldReason.WAKE_FETCH, reason(m))
        assertEquals(PushWakeMachine.MUST_POST_MS, m.nextDeadline())
        now += PushWakeMachine.MUST_POST_MS
        assertTrue("the 20 s notice is armed — a wake may never end notification-less", m.mustPostDue())
    }

    @Test
    fun `a process born by the fallback worker wakes`() {
        val m = machine()
        assertTrue(m.onWake(WakeTrigger.FALLBACK, foreground = false) is WakeOutcome.Opened)
        assertEquals(HoldReason.WAKE_FETCH, reason(m))
    }

    @Test
    fun `a process born by a service restart wakes`() {
        val m = machine()
        assertTrue(m.onWake(WakeTrigger.SERVICE_RESTART, foreground = false) is WakeOutcome.Opened)
        assertEquals(HoldReason.WAKE_FETCH, reason(m))
    }

    @Test
    fun `a cold-born wake syncs the machine - foreground knowledge follows the lifecycle`() {
        val m = machine()
        m.onWake(WakeTrigger.DOORBELL, foreground = false)
        assertEquals("evaluate no longer answers foreground-Release", HoldReason.WAKE_FETCH, reason(m))
        now += PushWakeMachine.MUST_POST_MS
        assertTrue(m.mustPostDue())
        m.onGenericPosted() // the runtime's generic notice serves the window
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `background idle holds through the edge grace and the idle grace, then releases - row 2 nothing runs`() {
        val m = machine()
        m.onBackgrounded() // arms the 90 s edge grace (a submit racing onStop) and the idle grace (K53)
        assertEquals(HoldReason.GRACE, reason(m))
        now = PushWakeMachine.GRACE_MS
        assertEquals(HoldReason.IDLE, reason(m))
        now = PushWakeMachine.IDLE_GRACE_MS - 1
        assertEquals(HoldReason.IDLE, reason(m))
        now = PushWakeMachine.IDLE_GRACE_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `K53 - a turn's grace that outlasts the idle grace is not cut short`() {
        val m = machine()
        m.onBackgrounded()
        now = 100_000
        m.onTurnStart("s1")
        m.onTurnTerminal("s1")
        now = PushWakeMachine.IDLE_GRACE_MS + 5_000 // the idle grace is spent, the turn's is not (190 s)
        assertEquals(HoldReason.GRACE, reason(m))
        now = 100_000 + PushWakeMachine.GRACE_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `K53 - a wake answered inside the idle grace keeps holding to the grace end`() {
        val m = machine()
        m.onBackgrounded()
        now = 100_000 // past the edge grace, inside the idle grace
        assertTrue(m.onWake(WakeTrigger.FALLBACK, foreground = false) is WakeOutcome.Opened)
        m.onGenericPosted()
        assertEquals("served wake — the socket still stays for the idle grace", HoldReason.IDLE, reason(m))
        assertEquals(PushWakeMachine.IDLE_GRACE_MS, m.nextDeadline())
        now = PushWakeMachine.IDLE_GRACE_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `a live turn holds TURN - terminal starts the grace`() {
        val m = machine()
        m.onBackgrounded()
        m.onTurnStart("s1")
        assertEquals(HoldReason.TURN, reason(m))
        now = 60_000
        m.onTurnTerminal("s1")
        now = 60_000 + PushWakeMachine.GRACE_MS - 1
        assertEquals(HoldReason.GRACE, reason(m))
        now = 60_000 + PushWakeMachine.GRACE_MS
        assertEquals("K53 — three minutes from leaving outlast the turn's grace", HoldReason.IDLE, reason(m))
        now = PushWakeMachine.IDLE_GRACE_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `a wake opens a fetch window that must post before release`() {
        val m = machine()
        m.onBackgrounded()
        now = PushWakeMachine.IDLE_GRACE_MS // both graces expired: pure row-2 idle
        assertTrue(m.onWake(WakeTrigger.DOORBELL, foreground = false) is WakeOutcome.Opened)
        assertEquals(HoldReason.WAKE_FETCH, reason(m))
        assertFalse("window open, nothing due yet", m.mustPostDue())
        now += PushWakeMachine.MUST_POST_MS
        assertTrue("20 s with no notification — the generic notice is due", m.mustPostDue())
        m.onGenericPosted()
        assertFalse(m.mustPostDue())
        assertEquals("the generic notice serves the window — release", HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `a fetched reply serves the window - no generic notice`() {
        val m = machine()
        m.onBackgrounded()
        now = PushWakeMachine.IDLE_GRACE_MS
        m.onWake(WakeTrigger.FALLBACK, foreground = false)
        m.onTurnStart("s2")
        now += 5_000
        m.onTurnTerminal("s2")
        m.onNotified() // the replay's message.complete produced a notification
        assertFalse("notified — no generic notice", m.mustPostDue())
        assertEquals(HoldReason.GRACE, reason(m))
    }

    @Test
    fun `duplicate wakes re-arm the window - the ceiling anchor stays`() {
        val m = machine()
        m.onBackgrounded()
        now = PushWakeMachine.IDLE_GRACE_MS
        m.onWake(WakeTrigger.DOORBELL, foreground = false)
        m.evaluate() // sets the anchor
        val anchor = m.holdAnchor()!!
        now += 30_000
        m.onWake(WakeTrigger.DOORBELL, foreground = false) // new content: a fresh window
        assertEquals("15 min per CONTINUOUS hold, not per wake", anchor, m.holdAnchor())
        now = anchor + PushWakeMachine.CEILING_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `the ceiling releases even mid-turn`() {
        val m = machine()
        m.onBackgrounded()
        m.onTurnStart("s1")
        assertEquals(HoldReason.TURN, reason(m))
        now = PushWakeMachine.CEILING_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `an open prompt holds TURN - closing arms the grace`() {
        val m = machine()
        m.onBackgrounded()
        now = PushWakeMachine.IDLE_GRACE_MS // past both graces
        m.onPromptOpened("srq-1", "s1")
        assertEquals(HoldReason.TURN, reason(m))
        now += 1_000
        m.onPromptClosed("srq-1")
        assertEquals(HoldReason.GRACE, reason(m))
        now += PushWakeMachine.GRACE_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `parking clears turn knowledge and the idle grace - idle release`() {
        val m = machine()
        m.onBackgrounded()
        m.onTurnStart("s1")
        m.onClientParked()
        assertEquals(HoldDecision.Release, m.evaluate())
        now += 30_000
        assertTrue(m.onWake(WakeTrigger.DOORBELL, foreground = false) is WakeOutcome.Opened)
        now += PushWakeMachine.MUST_POST_MS
        assertTrue(m.mustPostDue())
        m.onGenericPosted()
        assertEquals("no stale idle grace after a park", HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `foreground gained resets - a stale grace never re-holds`() {
        val m = machine()
        m.onBackgrounded() // edge grace armed at 0
        m.onForegroundGained()
        now = 1_000
        m.onBackgrounded() // a FRESH edge grace arms
        assertEquals(HoldReason.GRACE, reason(m))
        now = 1_000 + PushWakeMachine.GRACE_MS
        assertEquals(HoldReason.IDLE, reason(m))
        now = PushWakeMachine.IDLE_GRACE_MS
        assertEquals("K53 — the idle grace runs from the second departure (1 s), not the first", HoldReason.IDLE, reason(m))
        now = 1_000 + PushWakeMachine.IDLE_GRACE_MS
        assertEquals(HoldDecision.Release, m.evaluate())
    }

    @Test
    fun `nextDeadline is the earliest FUTURE instant - a passed grace does not re-fire`() {
        val m = machine()
        m.onBackgrounded()
        assertEquals(PushWakeMachine.GRACE_MS, m.nextDeadline()) // edge grace at 0
        m.onTurnStart("s1")
        m.evaluate()
        now = PushWakeMachine.GRACE_MS // edge grace passed, the turn still runs
        assertEquals(PushWakeMachine.IDLE_GRACE_MS, m.nextDeadline()) // the idle grace end is still ahead
        now = PushWakeMachine.IDLE_GRACE_MS
        assertEquals(PushWakeMachine.CEILING_MS, m.nextDeadline()) // not the passed graces
        m.onWake(WakeTrigger.DOORBELL, foreground = false)
        assertEquals(PushWakeMachine.IDLE_GRACE_MS + PushWakeMachine.MUST_POST_MS, m.nextDeadline())
        now = PushWakeMachine.IDLE_GRACE_MS + PushWakeMachine.MUST_POST_MS
        assertEquals("the must-post instant passed — the ceiling is all that is left", PushWakeMachine.CEILING_MS, m.nextDeadline())
        m.onForegroundGained()
        assertNull(m.nextDeadline())
    }

    @Test
    fun `parking ends the continuous hold - the ceiling anchor dies with it`() {
        val m = machine()
        m.onBackgrounded()
        m.onTurnStart("s1")
        m.evaluate()
        assertTrue(m.holdAnchor() != null)
        now = PushWakeMachine.CEILING_MS
        assertEquals(HoldDecision.Release, m.evaluate()) // §7 releases even mid-turn
        m.onClientParked()
        assertNull("a released hold is no longer continuous", m.holdAnchor())
        now += 60_000
        assertTrue(m.onWake(WakeTrigger.DOORBELL, foreground = false) is WakeOutcome.Opened)
        assertEquals(
            "the wake's fetch window holds as a NEW continuous hold, not an already-ended one",
            HoldReason.WAKE_FETCH,
            reason(m),
        )
        assertEquals(now + PushWakeMachine.MUST_POST_MS, m.nextDeadline())
    }

    @Test
    fun `the constants are pinned to the contract`() {
        assertEquals(90_000L, PushWakeMachine.GRACE_MS)
        assertEquals(3 * 60_000L, PushWakeMachine.IDLE_GRACE_MS)
        assertEquals(15 * 60_000L, PushWakeMachine.CEILING_MS)
        assertEquals(20_000L, PushWakeMachine.MUST_POST_MS)
    }
}
