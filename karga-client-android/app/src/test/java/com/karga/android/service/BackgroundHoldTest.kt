package com.karga.android.service

import com.karga.android.contract.generated.ApprovalRequestParams
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.net.AgentPrompt
import com.karga.android.notify.HoldReason
import com.karga.android.notify.PushWakeMachine
import com.karga.android.notify.WakeOutcome
import com.karga.android.notify.WakeTrigger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N14 (R4c §1, §5, §7) + K53: the hold arbiter between the wake/hold machine and what it drives in production — the
 * foreground service (its notification goes with it), the client park and the §5b generic notice. The machine's
 * own matrix is [com.karga.android.notify.PushWakeMachineTest]; these tests prove the wiring around it: the service
 * runs exactly while a legitimate hold does, no later, and no late or racing event leaves it running alone.
 *
 * The virtual clock is the machine's clock too, so every grace below is the real constant.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundHoldTest {

    /** The production ports, recorded. */
    private class Ports : ForegroundServicePort {
        var starts = 0
        var stops = 0
        var running = false
        var refuseStarts: RuntimeException? = null
        var refusals = 0

        override fun start() {
            refuseStarts?.let { refusals++; throw it }
            starts++
            running = true
        }

        override fun stop() {
            stops++
            running = false
        }
    }

    private class Harness(val scope: TestScope) {
        var wall = 1_000_000L
        var foreground = true
        val service = Ports()
        var parks = 0
        var genericNotices = 0
        var restartWakes = 0
        val machine = PushWakeMachine(now = { wall })
        val hold: BackgroundHold

        init {
            hold = BackgroundHold(
                machine = machine,
                isForeground = { foreground },
                service = service,
                park = { parks++ },
                postGenericNotice = { genericNotices++ },
                onServiceStartRefused = { },
                // production: onServiceStarted → onPushWake(SERVICE_RESTART) → the same onWake
                onServiceRestartWake = { restartWakes++; hold.onWake(WakeTrigger.SERVICE_RESTART) },
                scope = scope.backgroundScope,
                now = { wall },
            )
        }

        /** MainActivity.onStart: the tracker's listeners reach the hold first, then the activity stops the service. */
        fun reopen() {
            foreground = true
            hold.onForegroundGained()
            if (service.running) service.stop()
        }

        /** Both clocks move together, then the scheduler runs what is due. */
        fun elapse(ms: Long) {
            wall += ms
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }
    }

    private fun approval(id: String, session: String) =
        AgentPrompt.Approval(id, ApprovalRequestParams(requestId = id, sessionId = session, command = "rm -rf /tmp/x"))

    @Test
    fun `the recording - a reply finishing in the background keeps the service through both graces, then releases it once`() = runTest {
        val h = Harness(this)
        h.machine.onTurnStart("chat") // the reply is streaming when the app leaves the foreground
        h.foreground = false
        assertTrue(h.hold.onBackgrounded())
        assertEquals(1, h.service.starts)
        assertTrue(h.service.running)

        h.elapse(9_000)
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "chat") // the reply notification posts on its own lane
        assertEquals("the 90 s grace and K53's warm minutes still hold", 0, h.service.stops)

        h.elapse(PushWakeMachine.GRACE_MS) // 99 s after backgrounding: the turn's grace is spent, the idle grace is not
        assertEquals(0, h.service.stops)
        assertEquals(HoldReason.IDLE, h.hold.heldBecause())

        h.elapse(PushWakeMachine.IDLE_GRACE_MS - 9_000 - PushWakeMachine.GRACE_MS) // the third minute ends
        assertEquals("the last hold ended: the service stops once, the client parks", 1, h.service.stops)
        assertEquals(1, h.parks)
        assertFalse(h.service.running)
        assertEquals("the reply notified — no generic notice", 0, h.genericNotices)

        h.elapse(10 * 60_000)
        assertEquals("released exactly once", 1, h.service.stops)
    }

    @Test
    fun `a reply finishing in one chat never releases while another chat's turn or an open approval holds`() = runTest {
        val h = Harness(this)
        h.machine.onTurnStart("chat-a")
        h.machine.onTurnStart("cron-job")
        h.foreground = false
        h.hold.onBackgrounded()
        h.elapse(9_000)
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "chat-a")
        assertEquals("another chat's turn is still live", 0, h.service.stops)
        assertEquals(HoldReason.TURN, h.hold.heldBecause())
        h.elapse(6 * 60_000) // past both graces (inside the 15 min ceiling): a live turn outranks them
        assertEquals(0, h.service.stops)

        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "cron-job")
        h.hold.onPrompt(approval("srq-1", "chat-a")) // an approval opens in the same breath
        assertEquals("an open approval keeps the socket", 0, h.service.stops)
        assertEquals(HoldReason.TURN, h.hold.heldBecause())
        h.elapse(6 * 60_000)
        assertEquals(0, h.service.stops)

        h.hold.onPrompt(AgentPrompt.Cancelled("srq-1", "chat-a", "approval", "answered"))
        assertEquals(HoldReason.GRACE, h.hold.heldBecause())
        h.elapse(PushWakeMachine.GRACE_MS)
        assertEquals("the last legitimate hold ended", 1, h.service.stops)
        assertEquals(1, h.parks)
    }

    @Test
    fun `an approval answered in the app is over with its turn, with no withdrawal from Hermes`() = runTest {
        val h = Harness(this)
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_START, "chat-a")
        // BL-67: a resume and a replay that list the request say it again
        repeat(3) { h.hold.onPrompt(approval("srq-1", "chat-a")) }
        h.hold.onPrompt(approval("srq-2", "chat-b"))
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "chat-a")
        h.foreground = false
        h.hold.onBackgrounded()
        assertEquals("the other chat's request is open still", HoldReason.TURN, h.hold.heldBecause())
        h.hold.onPrompt(AgentPrompt.Cancelled("srq-2", "chat-b", "approval", "resolved"))
        h.elapse(PushWakeMachine.IDLE_GRACE_MS)
        assertEquals("asleep after the warm minutes, not at the ceiling", 1, h.service.stops)
        assertEquals(1, h.parks)
    }

    @Test
    fun `a request said three times and withdrawn once holds nothing`() = runTest {
        val h = Harness(this)
        repeat(3) { h.hold.onPrompt(approval("srq-1", "chat-a")) }
        h.hold.onPrompt(AgentPrompt.Cancelled("srq-1", "chat-a", "approval", "resolved"))
        h.foreground = false
        h.hold.onBackgrounded()
        h.elapse(PushWakeMachine.IDLE_GRACE_MS)
        assertEquals(1, h.service.stops)
    }

    @Test
    fun `an error event ends the turn like a completion does - grace, warm minutes, one release`() = runTest {
        val h = Harness(this)
        h.machine.onTurnStart("chat")
        h.foreground = false
        h.hold.onBackgrounded()
        h.elapse(5_000)
        h.hold.onGatewayEvent(GatewayEvents.ERROR, "chat")
        h.elapse(PushWakeMachine.GRACE_MS - 1)
        assertEquals(0, h.service.stops)
        h.elapse(1 + PushWakeMachine.IDLE_GRACE_MS - 5_000 - PushWakeMachine.GRACE_MS)
        assertEquals(1, h.service.stops)
        assertEquals(1, h.parks)
    }

    @Test
    fun `an idle backgrounding holds for K53's warm minutes - the edge grace, the idle grace, one release`() = runTest {
        val h = Harness(this)
        h.foreground = false
        assertTrue(h.hold.onBackgrounded())
        assertEquals(1, h.service.starts)
        assertEquals(HoldReason.GRACE, h.hold.heldBecause())
        h.elapse(PushWakeMachine.GRACE_MS)
        assertEquals(HoldReason.IDLE, h.hold.heldBecause())
        h.elapse(PushWakeMachine.IDLE_GRACE_MS - PushWakeMachine.GRACE_MS)
        assertEquals(1, h.service.stops)
        assertEquals(1, h.parks)
    }

    @Test
    fun `a wake while the hold runs asks the service to start again, and that start is no restart wake`() = runTest {
        val h = Harness(this)
        h.machine.onTurnStart("chat")
        h.foreground = false
        h.hold.onBackgrounded()
        h.elapse(20_000)
        assertTrue(h.hold.onWake(WakeTrigger.DOORBELL) is WakeOutcome.Opened)
        h.hold.onWakeSettled()
        assertEquals("startForegroundService on a running service re-posts the notice, nothing more", 2, h.service.starts)
        h.hold.onServiceStarted() // the delivery of that start
        assertEquals("a held service start is not a sticky restart", 0, h.restartWakes)
        h.elapse(PushWakeMachine.MUST_POST_MS)
        assertEquals("the doorbell's window is unserved — the generic notice stands in", 1, h.genericNotices)
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "chat")
        h.elapse(PushWakeMachine.IDLE_GRACE_MS - 20_000)
        assertEquals(1, h.service.stops)
        assertEquals(1, h.parks)
    }

    @Test
    fun `a service start while nothing holds is a restart wake - and nothing at all in the foreground`() = runTest {
        val h = Harness(this)
        h.foreground = false // a process born without a started activity
        h.hold.onServiceStarted()
        assertEquals(1, h.restartWakes)
        assertEquals("the restart wake asked for the service itself", 1, h.service.starts)
        assertTrue(h.service.running)
        h.hold.onServiceStarted() // the restart wake's own start comes back: the fetch window holds
        assertEquals(1, h.restartWakes)
        h.foreground = true
        h.hold.onServiceStarted() // delivered while the activity is up: the service runs until onStart's stop takes it down
        assertEquals("foreground: the activity owns the socket, no restart wake", 1, h.restartWakes)
        assertTrue(h.service.running)
        h.reopen()
        assertFalse("MainActivity.onStart stops the service; the hold knows", h.service.running)
    }

    @Test
    fun `a wake with nothing to show posts the generic notice once, then releases`() = runTest {
        val h = Harness(this)
        h.foreground = false
        assertTrue(h.hold.onWake(WakeTrigger.FALLBACK) is WakeOutcome.Opened)
        h.hold.onServiceStarted()
        h.hold.onWakeSettled()
        assertEquals(0, h.genericNotices)
        h.elapse(PushWakeMachine.MUST_POST_MS - 1)
        assertEquals(0, h.genericNotices)
        h.elapse(1)
        assertEquals(1, h.genericNotices)
        assertEquals("§5b served — release", 1, h.service.stops)
        assertEquals(1, h.parks)
        h.elapse(60_000)
        assertEquals(1, h.genericNotices)
    }

    @Test
    fun `rapid background, reopen and background again keeps one hold and never leaves a service running alone`() = runTest {
        val h = Harness(this)
        h.machine.onTurnStart("chat")
        h.foreground = false
        h.hold.onBackgrounded()
        h.elapse(2_000)
        h.reopen()
        assertFalse(h.service.running)
        assertEquals("onStart's own stop", 1, h.service.stops)
        h.elapse(500)
        h.foreground = false
        h.hold.onBackgrounded()
        assertEquals(2, h.service.starts)
        assertTrue(h.service.running)

        h.elapse(1_000)
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "chat")
        h.elapse(PushWakeMachine.IDLE_GRACE_MS + 1) // from the second departure
        assertEquals("the release: one more stop, the client parked", 2, h.service.stops)
        assertEquals(1, h.parks)
        assertFalse(h.service.running)

        // late events after the release: a replayed start, a terminal for an unknown chat, an error
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_START, "other")
        h.hold.onGatewayEvent(GatewayEvents.MESSAGE_COMPLETE, "other")
        h.hold.onGatewayEvent(GatewayEvents.ERROR, "other")
        h.elapse(PushWakeMachine.CEILING_MS * 2)
        assertEquals("no service is started for a dead hold", 2, h.service.starts)
        assertEquals("and none is left running", 2, h.service.stops)
        assertFalse(h.service.running)
        assertFalse(h.hold.isHeld())
    }

    @Test
    fun `after the ceiling ends a hold the next wake is a fresh continuous hold, not an already-ended one`() = runTest {
        val h = Harness(this)
        h.machine.onTurnStart("chat")
        h.foreground = false
        h.hold.onBackgrounded()
        h.elapse(PushWakeMachine.CEILING_MS)
        assertEquals("§7: the ceiling releases even mid-turn", 1, h.service.stops)
        assertEquals(1, h.parks)
        assertNull("no deadline outlives the released hold", h.machine.nextDeadline())

        h.elapse(60_000)
        assertTrue(h.hold.onWake(WakeTrigger.DOORBELL) is WakeOutcome.Opened)
        h.hold.onServiceStarted()
        h.hold.onWakeSettled()
        assertEquals(2, h.service.starts)
        assertEquals("the stale ceiling must not read as a released hold", 0, h.restartWakes)
        assertTrue("the fetch window holds", h.hold.isHeld())
        h.elapse(PushWakeMachine.MUST_POST_MS)
        assertEquals(1, h.genericNotices)
        assertEquals("served and released", 2, h.service.stops)
    }

    @Test
    fun `a refused background start is reported once and the hold still runs its course`() = runTest {
        val h = Harness(this)
        h.foreground = false
        h.service.refuseStarts = IllegalStateException("not allowed")
        assertTrue(h.hold.onBackgrounded())
        assertEquals(1, h.service.refusals)
        assertEquals(0, h.service.starts)
        h.elapse(PushWakeMachine.IDLE_GRACE_MS)
        assertEquals("nothing to stop", 0, h.service.stops)
        assertEquals("but the client parks as before", 1, h.parks)
    }

    @Test
    fun `a cron turn the watch vouches for holds like a live one - until the watch finds it settled`() = runTest {
        val h = Harness(this)
        h.foreground = false
        h.hold.onWake(WakeTrigger.DOORBELL)
        assertEquals(HoldReason.WAKE_FETCH, h.hold.heldBecause())
        h.elapse(5_000)
        // the watch's poll found the job's row and no reply yet: no event of that turn reaches the socket
        h.hold.onCronTurn(running = true, sessionId = "rt-cron")
        h.hold.onWakeSettled()
        assertEquals(HoldReason.TURN, h.hold.heldBecause())

        h.elapse(PushWakeMachine.MUST_POST_MS - 5_000) // the must-post instant, nothing posted: §5b stands in
        assertEquals(1, h.genericNotices)
        h.elapse(4 * 60_000) // past both graces, inside the ceiling: a vouched turn outranks them
        assertEquals(0, h.service.stops)

        h.hold.onCronTurn(running = false, sessionId = "rt-cron") // the settle poll found the reply row
        assertEquals(HoldReason.GRACE, h.hold.heldBecause())
        h.elapse(PushWakeMachine.GRACE_MS)
        assertEquals("the last legitimate hold ended", 1, h.service.stops)
        assertEquals(1, h.parks)
    }
}
