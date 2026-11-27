package com.karga.android.notify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.karga.android.MainActivity
import com.karga.android.KargaApplication

/**
 * N14 (R4c §5): the FCM doorbell receiver. The sidecar sends ONE
 * content-free data message (`{"v":"1"}`, no `notification` block — contract
 * §4) so it lands here in both foreground and background; the handler starts
 * the wake path (FGS → connect → replay per watermarks → notifications via
 * the existing coordinator → teardown) and nothing else. No payload is read:
 * the doorbell is one byte of meaning, "wake".
 */
class PushMessageService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val runtime = (applicationContext as? KargaApplication)?.runtime
        // K44 (F30.16): the server's test wake only shows that notifications reach this phone; it carries no reply.
        if (message.data["test"] == "1") {
            TestWakeNotifier.post(applicationContext)
            runtime?.onTestNotification()
            return
        }
        runtime?.onPushWake(WakeTrigger.DOORBELL)
    }

    /** Contract §2.2 (b): token rotation flows here — still the only refresh hook in 25.x (soft-deprecated upstream). */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        (applicationContext as? KargaApplication)?.runtime?.onPushToken(token)
    }
}

/**
 * The production [com.karga.android.net.PushBootstrap] (R4c §6, K44): Firebase starts only from the client
 * settings the paired server sends — no `google-services` plugin, and no project inside the app. A default app
 * for the same application id is kept; one for another project is replaced. Token fetch failure (no Play
 * services included) resolves to null → fallback, never a crash.
 */
class AndroidFirebaseBootstrap : com.karga.android.net.PushBootstrap {

    override fun initialize(context: android.content.Context?, settings: com.karga.android.net.FirebaseClientSettings?): Boolean =
        runCatching {
            if (context == null || settings == null) return false
            val existing = com.google.firebase.FirebaseApp.getApps(context).firstOrNull()
            if (existing != null && existing.options.applicationId == settings.applicationId) return true
            existing?.delete()
            com.google.firebase.FirebaseApp.initializeApp(
                context,
                com.google.firebase.FirebaseOptions.Builder()
                    .setApplicationId(settings.applicationId)
                    .setProjectId(settings.projectId)
                    .setApiKey(settings.apiKey)
                    .setGcmSenderId(settings.senderId)
                    .build(),
            )
            com.google.firebase.FirebaseApp.getApps(context).isNotEmpty()
        }.getOrDefault(false)

    @Suppress("DEPRECATION") // getToken(): 25.x steers to the new register() flow; the Task path is the deterministic one
    override fun fetchToken(onToken: (String?) -> Unit) {
        runCatching {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token -> onToken(token) }
                .addOnFailureListener { onToken(null) }
        }.onFailure { onToken(null) }
    }
}

/** What woke the app: the FCM doorbell, or the D fallback's ~15-min tick (R4c §5). */
enum class WakeTrigger { DOORBELL, FALLBACK, SERVICE_RESTART }

/** Why the backgrounded app is holding socket + FGS (R4c §1 rows 3-4; K53 for the idle grace). */
enum class HoldReason { TURN, WAKE_FETCH, GRACE, IDLE }

/** The R4c §1 hold decision: HOLD (socket + FGS) or RELEASE (row 2: nothing). */
sealed interface HoldDecision {
    data class Hold(val reason: HoldReason) : HoldDecision
    data object Release : HoldDecision
}

/** A wake while backgrounded and released; ignored (with reason) while foreground or already fetching. */
sealed interface WakeOutcome {
    data class Opened(val reason: String) : WakeOutcome
    data class Ignored(val reason: String) : WakeOutcome
}

/**
 * N14 — the wake/hold state machine (R4c §1, §5, §7), pure so the whole
 * matrix is JVM-provable. The runtime feeds it lifecycle edges and gateway
 * events; it answers one question: while BACKGROUNDED, does the app hold
 * (socket + FGS) or release (no socket, no FGS, no timers)?
 *
 * Matrix invariants:
 *  - foreground never holds: the socket is the activity's business, the FGS
 *    is stopped by onStart (R4c row 1); a wake while foregrounded is IGNORED
 *    (the live socket already carried everything — suppression is exact).
 *    N14.1: "foregrounded" is the lifecycle fact passed into [onWake], never
 *    machine state — a cold-born process is background by definition.
 *  - background + live turn (or an open prompt): HOLD(TURN) — row 3, the
 *    60 s heartbeat path, instant until turn end + grace.
 *  - woken: HOLD(WAKE_FETCH) at least until the 20 s must-post deadline
 *    (§5b: a wake may NEVER end notification-less); longer while the fetched
 *    turn runs; then GRACE (90 s) past its terminal event.
 *  - hard ceiling 15 min per CONTINUOUS background hold: release even
 *    mid-turn (§7) — the observer re-pushes when the turn truly ends.
 *  - KARGA-WARM (K53): the socket also stays for the idle grace (3 min) after
 *    every backgrounding from the foreground, whatever ran in between, so a
 *    return within minutes finds it open and sends at once.
 *  - duplicate wakes are idempotent: the fetch window re-arms but the
 *    ceiling stays anchored at the hold's start (per continuous hold).
 */
class PushWakeMachine(
    private val graceMs: Long = GRACE_MS,
    private val idleGraceMs: Long = IDLE_GRACE_MS,
    private val ceilingMs: Long = CEILING_MS,
    private val mustPostMs: Long = MUST_POST_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** R4c §7: grace after the last terminal event. */
    val foreground: Boolean get() = _foreground

    private var _foreground: Boolean = true
    private val liveTurns = linkedSetOf<String>()
    private var openPrompts = 0
    private var lastTerminalAt: Long? = null
    /** KARGA-WARM (K53): when the app last left the foreground; the idle grace counts from here. */
    private var idleSinceAt: Long? = null
    private var holdAnchorAt: Long? = null
    private var wakeFetchUntil: Long? = null
    private var wakeNotified = false
    private var genericPosted = false

    /**
     * N14.1 (R4f M1): foreground is a FACT FROM THE LIFECYCLE — the caller
     * passes the started-activity tracker's answer at the moment of the wake;
     * machine state never decides. A process born without a started activity
     * (a push that cold-starts the app, the fallback worker, a sticky service
     * restart) is background, whatever the machine last believed — the fact
     * syncs the machine and the wake OPENS.
     */
    fun onWake(trigger: WakeTrigger, foreground: Boolean): WakeOutcome {
        if (foreground) return WakeOutcome.Ignored("foreground — the live socket carries everything")
        _foreground = false // the lifecycle fact wins over the stale default
        // New fetch window per doorbell (a later push is new content); the
        // ceiling anchor stays put — 15 min per CONTINUOUS hold, not per wake.
        wakeFetchUntil = now() + mustPostMs
        wakeNotified = false
        genericPosted = false
        return WakeOutcome.Opened("wake window opened (${trigger.name.lowercase()})")
    }

    fun onForegroundGained() {
        _foreground = true
        holdAnchorAt = null
        idleSinceAt = null
        wakeFetchUntil = null
        wakeNotified = false
        genericPosted = false
        lastTerminalAt = null // stale grace from a previous backgrounding must not re-hold
    }

    fun onBackgrounded() {
        if (_foreground) {
            // N14 edge rule: a submit racing onStop (message sent, turn not yet
            // started on the wire) gets the same 90 s grace as a terminal event —
            // the in-flight reply keeps the socket instead of dying in the park.
            if (liveTurns.isEmpty() && openPrompts == 0 && lastTerminalAt == null) {
                lastTerminalAt = now()
            }
            // KARGA-WARM (K53): the socket stays for the idle grace after every backgrounding, so a return
            // within it sends at once instead of paying a reconnect first (1.7 s on the S9 over Tailscale,
            // 2026-11-25).
            idleSinceAt = now()
        }
        _foreground = false
    }

    fun onTurnStart(sessionId: String?) {
        if (sessionId != null) liveTurns += sessionId
    }

    fun onTurnTerminal(sessionId: String?) {
        if (sessionId != null) liveTurns -= sessionId
        lastTerminalAt = now()
    }

    fun onPromptOpened() {
        openPrompts += 1
    }

    fun onPromptClosed() {
        if (openPrompts > 0) openPrompts -= 1
        // all prompts answered: the turn's message.start may still be in flight —
        // the grace bridges it exactly like a terminal event would
        if (openPrompts == 0) lastTerminalAt = now()
    }

    /** A notif-worthy event arrived (message.complete / a prompt): §5b's window is served. */
    fun onNotified() {
        wakeNotified = true
    }

    /** The §5b generic content-free notification went out. */
    fun onGenericPosted() {
        genericPosted = true
    }

    /**
     * The socket is gone (parked): turn knowledge dies with it; replay re-derives it. So do the idle grace and
     * the ceiling anchor — the hold ended with the socket, so the next hold (a wake, a backgrounding) is a NEW
     * continuous hold. A kept anchor read as "15 minutes already up" and released every later wake at once.
     */
    fun onClientParked() {
        liveTurns.clear()
        openPrompts = 0
        lastTerminalAt = null
        idleSinceAt = null
        holdAnchorAt = null
    }

    /** True when the woken app has reached its 20 s deadline with nothing posted (§5b). */
    fun mustPostDue(): Boolean {
        val until = wakeFetchUntil ?: return false
        return !_foreground && !wakeNotified && !genericPosted && now() >= until
    }

    fun evaluate(): HoldDecision {
        if (_foreground) return HoldDecision.Release
        val t = now()
        val anchor = holdAnchorAt
        if (anchor != null && t >= anchor + ceilingMs) return HoldDecision.Release // §7 ceiling, even mid-turn
        if (liveTurns.isNotEmpty() || openPrompts > 0) return hold(HoldReason.TURN)
        lastTerminalAt?.let { if (t < it + graceMs) return hold(HoldReason.GRACE) }
        idleSinceAt?.let { if (t < it + idleGraceMs) return hold(HoldReason.IDLE) }
        if (wakeFetchUntil != null && !wakeNotified && !genericPosted) {
            // §5b: the wake window is unserved — still open, or its deadline
            // passed with nothing posted yet (the runtime posts the generic
            // notice first; onGenericPosted then lets this release).
            return hold(HoldReason.WAKE_FETCH)
        }
        return HoldDecision.Release
    }

    /**
     * The earliest instant the runtime should re-evaluate (grace end, ceiling,
     * or the must-post deadline) — null when nothing is pending.
     */
    fun nextDeadline(): Long? {
        if (_foreground) return null
        val t = now()
        val candidates = mutableListOf<Long>()
        holdAnchorAt?.let { candidates += it + ceilingMs }
        lastTerminalAt?.let { candidates += it + graceMs }
        idleSinceAt?.let { candidates += it + idleGraceMs }
        if (wakeFetchUntil != null && !wakeNotified && !genericPosted) candidates += wakeFetchUntil!!
        // only FUTURE instants — a passed grace (a turn still running) must
        // not re-fire the runtime's check in a spin loop
        return candidates.filter { it > t }.minOrNull()
    }

    private fun hold(reason: HoldReason): HoldDecision {
        if (holdAnchorAt == null) holdAnchorAt = now()
        return HoldDecision.Hold(reason)
    }

    // Test seams (the matrix tests assert these directly).
    internal fun liveTurnCount(): Int = liveTurns.size
    internal fun holdAnchor(): Long? = holdAnchorAt

    companion object {
        /** R4c §7: grace after the terminal event of the last live turn. */
        const val GRACE_MS: Long = 90_000

        /** KARGA-WARM (K53): the socket stays this long after the app goes to the background, whatever ran. */
        const val IDLE_GRACE_MS: Long = 3 * 60_000

        /** R4c §7: hard ceiling per continuous background hold. */
        const val CEILING_MS: Long = 15 * 60_000

        /** R4c §5b: a wake may never end notification-less. */
        const val MUST_POST_MS: Long = 20_000
    }
}

/**
 * §5b's generic content-free notice — posted 20 s after a wake when no event
 * produced a notification (tailnet unreachable, empty replay). App fallback
 * copy per the B1 strings policy; tap opens the app like every other lane.
 */
object WakeNotifier {
    const val GENERIC_KEY = "wake-generic"

    fun postGeneric(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        val tap = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Karga")
            .setContentText("New activity — open Karga")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        manager.notify(NotificationPolicy.notificationId(GENERIC_KEY), builder.build())
    }
}

/**
 * F30.16: what the server's test wake shows: its title, its line and an Open action, nothing else. Posted only
 * while Android lets this app notify; the tap and Open both bring the app forward.
 */
object TestWakeNotifier {
    const val KEY = "test-notification"
    const val TITLE = "Karga test notification"
    const val TEXT = "Notifications are working on this phone."
    const val OPEN = "Open"

    fun post(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        val tap = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(TITLE)
            .setContentText(TEXT)
            .setContentIntent(tap)
            .addAction(0, OPEN, tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        manager.notify(NotificationPolicy.notificationId(KEY), builder.build())
    }
}
