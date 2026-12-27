package com.karga.android.service

import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.net.AgentPrompt
import com.karga.android.notify.HoldDecision
import com.karga.android.notify.HoldReason
import com.karga.android.notify.PushWakeMachine
import com.karga.android.notify.WakeOutcome
import com.karga.android.notify.WakeTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What a hold asks of the foreground service: it starts when a hold begins and stops when the last hold ends. */
interface ForegroundServicePort {
    /** The platform's refusal of a background start throws here; the hold reports it and goes on. */
    fun start()
    fun stop()
}

/**
 * N14 (R4c §1, §5, §7) + K53 — the arbiter between the pure [PushWakeMachine] and what a hold drives in production:
 * the foreground service (its notice goes with it), the client park and the §5b generic notice. Pure Kotlin, so
 * the wiring around the machine is JVM-proven ([BackgroundHoldTest]); ClientRuntime supplies the ports.
 *
 * One writer: every background start and stop of the service goes through here, so the service runs exactly as long
 * as a legitimate hold does — a live turn in any chat, an open prompt, a wake's fetch window, a grace — and no
 * longer. The teardown is the service's own (the system removes its ongoing notice with it); the reply
 * notification is the coordinator's, on its own id and channel, and is never touched here. MainActivity.onStart
 * stops the service directly on the foreground return (R4c row 1), which [onForegroundGained] records.
 *
 * Threads: the feeds arrive on the runtime's collectors and the deadlines on the scope, so every entry is
 * synchronized on this; the machine stays single-threaded as its own contract asks.
 */
class BackgroundHold(
    private val machine: PushWakeMachine,
    private val isForeground: () -> Boolean,
    private val service: ForegroundServicePort,
    private val park: () -> Unit,
    /** R4c §5b: the generic content-free notice, posted when a wake reached its deadline with nothing else posted. */
    private val postGenericNotice: () -> Unit,
    private val onServiceStartRefused: (RuntimeException) -> Unit,
    /** A start delivered while nothing holds is a sticky system restart: it runs the full wake path (SERVICE_RESTART). */
    private val onServiceRestartWake: () -> Unit,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** R4c §5/§7: the teardown countdown (grace end / ceiling / must-post) while a hold runs. */
    private var holdCheckJob: Job? = null

    /** True while the service is believed up: we asked for it, or its start was delivered. Stopped only from there. */
    private var serviceRunning = false

    /** Why the backgrounded app holds right now, or null when it does not (R4c §1: socket + FGS, or nothing). */
    @Synchronized
    fun heldBecause(): HoldReason? = (machine.evaluate() as? HoldDecision.Hold)?.reason

    /** R4c §1: is anything held right now — the config gate's `wanted` (a parked client restarts only for a hold). */
    @Synchronized
    fun isHeld(): Boolean = machine.evaluate() != HoldDecision.Release

    /**
     * MainActivity.onStop at the backgrounding edge (never on a recreate). Row 2 — nothing runs — parks the
     * client. Rows 3/4 — a live turn, a wake's fetch window, a grace — start the service and arm the countdowns.
     * Returns whether the app holds. A refused background start is reported and only means Doze may pause us.
     */
    @Synchronized
    fun onBackgrounded(): Boolean {
        machine.onBackgrounded()
        return when (val decision = machine.evaluate()) {
            is HoldDecision.Hold -> {
                startService()
                scheduleHoldCheck()
                true
            }
            HoldDecision.Release -> {
                parkAndForget()
                false
            }
        }
    }

    /**
     * N14 (R4c §5): the service's start was delivered. Foreground: the activity owns the socket and onStart stops
     * the service. Held: a start while the hold runs re-posts the same notice, nothing more. Released: a sticky
     * system restart after process death — treated as a wake (fetch, notify, park) through [onServiceRestartWake].
     */
    @Synchronized
    fun onServiceStarted() {
        serviceRunning = true
        if (isForeground()) return
        if (machine.evaluate() == HoldDecision.Release) onServiceRestartWake()
    }

    /** R4c §5: a wake's first half — the lifecycle fact opens the fetch window and the service starts. The fetch follows. */
    @Synchronized
    fun onWake(trigger: WakeTrigger): WakeOutcome {
        val outcome = machine.onWake(trigger, isForeground())
        if (outcome is WakeOutcome.Opened) startService()
        return outcome
    }

    /** The wake's connect and digest are over: arm the countdowns for whatever the machine says now. */
    @Synchronized
    fun onWakeSettled() = scheduleHoldCheck()

    /** The socket's event feed, replay and live: message.start opens a turn; message.complete and error close it. */
    @Synchronized
    fun onGatewayEvent(type: String, sessionId: String?) {
        when (type) {
            GatewayEvents.MESSAGE_START -> machine.onTurnStart(sessionId)
            GatewayEvents.MESSAGE_COMPLETE -> {
                machine.onTurnTerminal(sessionId)
                machine.onNotified() // §5b: the replay produced a notification
            }
            GatewayEvents.ERROR -> machine.onTurnTerminal(sessionId)
            else -> Unit
        }
        onHoldStateChanged()
    }

    /**
     * The cron watch found a Bot Chat turn still running, or found it settled. No event of that turn reaches the
     * socket (it runs in the gateway process, not the dashboard's), so the watch vouches for it: it is a live
     * turn to the machine, and the TURN hold keeps the socket for it until a poll finds the reply row.
     */
    @Synchronized
    fun onCronTurn(running: Boolean, sessionId: String?) {
        if (running) machine.onTurnStart(sessionId) else machine.onTurnTerminal(sessionId)
        onHoldStateChanged()
    }

    /** The server-request feed: an open prompt holds; the notification it produces serves a wake (§5b). */
    @Synchronized
    fun onPrompt(prompt: AgentPrompt) {
        when (prompt) {
            is AgentPrompt.Active -> {
                machine.onPromptOpened(prompt.srqId, prompt.sessionId)
                machine.onNotified()
            }
            is AgentPrompt.Cancelled -> machine.onPromptClosed(prompt.srqId)
        }
        onHoldStateChanged()
    }

    /** The digest served the wake with real content (§5b): the machine's window is answered. */
    @Synchronized
    fun onNotified() = machine.onNotified()

    /** R4c §1 row 1: the activity is back — the socket is its business and MainActivity.onStart stops the service. */
    @Synchronized
    fun onForegroundGained() {
        machine.onForegroundGained()
        holdCheckJob?.cancel()
        serviceRunning = false
    }

    /** Re-evaluate after a machine mutation; events only flow while holding, so Release here parks (defensive). */
    private fun onHoldStateChanged() {
        if (isForeground()) return
        when (val decision = machine.evaluate()) {
            is HoldDecision.Hold -> scheduleHoldCheck()
            HoldDecision.Release -> releaseHold()
        }
    }

    /** The last legitimate hold ended: the service goes (with its ongoing notice), then the socket parks. */
    private fun releaseHold() {
        if (serviceRunning) stopService()
        parkAndForget()
    }

    private fun parkAndForget() {
        park()
        machine.onClientParked() // turn knowledge, the idle grace and the ceiling anchor die with the hold
        holdCheckJob?.cancel()
    }

    private fun startService() {
        try {
            service.start()
            serviceRunning = true
        } catch (refused: RuntimeException) {
            onServiceStartRefused(refused)
        }
    }

    private fun stopService() {
        serviceRunning = false
        runCatching { service.stop() }
    }

    private fun scheduleHoldCheck() {
        holdCheckJob?.cancel()
        val deadline = machine.nextDeadline() ?: return
        holdCheckJob = scope.launch {
            delay((deadline - now()).coerceAtLeast(0))
            onHoldDeadline()
        }
    }

    /** R4c §5/§7: a grace ended, the must-post instant came, or the ceiling did. */
    @Synchronized
    private fun onHoldDeadline() {
        if (isForeground()) return
        if (machine.mustPostDue()) {
            // R4c §5b: a wake may never end notification-less — the generic content-free notice stands in.
            postGenericNotice()
            machine.onGenericPosted()
        }
        when (val decision = machine.evaluate()) {
            is HoldDecision.Hold -> scheduleHoldCheck()
            HoldDecision.Release -> releaseHold()
        }
    }
}
