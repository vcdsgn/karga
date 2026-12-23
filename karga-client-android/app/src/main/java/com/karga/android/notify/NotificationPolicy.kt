package com.karga.android.notify

import com.karga.android.net.AgentPrompt
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground knowledge for notification suppression (A9). Fed by the
 * single activity's onStart/onStop; read by the notification pipeline.
 *
 * Race-freedom: the coordinator makes decisions AND posts on
 * `Dispatchers.Main.immediate`, lifecycle callbacks arrive on main — the
 * two are serialized, so a decision can never interleave with a
 * transition. The counter itself is atomic for cross-thread reads
 * (service, tests).
 */
class ForegroundTracker {

    private val started = AtomicInteger(0)

    /** Set once the app has been backgrounded at least once (permission-prompt trigger). */
    @Volatile
    var everBackgrounded: Boolean = false
        private set

    /**
     * E2: observers of the background→foreground transition — the cron watch
     * re-checks the stored transcript immediately when V returns to the app.
     * Called inline on main (the lifecycle thread); listener exceptions never propagate.
     */
    private val foregroundGainedListeners = mutableListOf<() -> Unit>()

    fun onForegroundGained(listener: () -> Unit) {
        synchronized(foregroundGainedListeners) { foregroundGainedListeners += listener }
    }

    fun onActivityStarted() {
        val wasBackgrounded = started.get() == 0
        started.incrementAndGet()
        if (wasBackgrounded) {
            synchronized(foregroundGainedListeners) { foregroundGainedListeners.toList() }
                .forEach { runCatching(it) }
        }
    }

    fun onActivityStopped() {
        if (started.decrementAndGet() < 0) started.set(0) // defensive: unpaired stop
        if (started.get() == 0) everBackgrounded = true
    }

    val isForeground: Boolean get() = started.get() > 0
}

/** Notification channels (A9): silent sync status, sounding messages, high-priority approvals, E1's cron lane. */
enum class NotifChannel { SYNC, MESSAGES, APPROVALS, CRON }

/**
 * One renderable notification request — pure data, the coordinator builds the Android object. Its title and line are
 * fixed words from [KargaNotifications], so no request can be contentless (A17) and none can carry a conversation: a
 * reply with no text, or a delivery with no result, is not a notice at all — the caller says so before asking.
 */
data class NotifRequest(
    /** Stable dedup/replace key, e.g. "msg:s1:17" or "srq:srq-abc". */
    val key: String,
    val channel: NotifChannel,
    val title: String,
    /** The one line under the title: fixed words from [KargaNotifications], never a conversation's. */
    val preview: String,
    /** The bot this notice names, on a server with several bots; null names none. */
    val bot: String? = null,
    /** The one action, which opens Karga ("Review", "Answer", "Open"). Nothing is ever answered from a notice. */
    val action: String? = null,
    /** The chat to open, when the notice knows it. */
    val storedId: String? = null,
)

sealed interface NotifDecision {
    data class Post(val request: NotifRequest) : NotifDecision
    data object Suppress : NotifDecision
    data class Cancel(val key: String) : NotifDecision
}

/**
 * Pure notification decision logic (A9): foreground suppression, channel
 * selection, dedup/replace by stable key, cancel-on-withdraw. No Android
 * imports — JVM-testable. Every notice's words come from [KargaNotifications]:
 * none shows the text or the title of a chat, a job's name or its result.
 */
object NotificationPolicy {

    /** The one reply notice of the conversation on a server with one bot (replaced by the next reply). */
    const val CONVERSATION_KEY = "conversation"

    // ── inbound events ─────────────────────────────────────────────────

    /**
     * A reply ended (message.complete) on a server with one bot: one notice for the conversation, replaced by the next.
     * [hasReply] is the caller's word that something was said (A17: an empty reply is no news); the text itself is
     * never handed in, so it can never reach a notice. [storedId] is the chat the tap opens (BL-14).
     */
    fun onReplyComplete(
        sessionId: String?,
        seq: Long?,
        hasReply: Boolean,
        foreground: Boolean,
        alreadyPostedKeys: Set<String> = emptySet(),
        storedId: String? = null,
    ): NotifDecision {
        if (foreground) return NotifDecision.Suppress
        if (sessionId == null || seq == null) return NotifDecision.Suppress
        if (!hasReply) return NotifDecision.Suppress // A17: never contentless
        val key = messageKey(sessionId, seq)
        if (key in alreadyPostedKeys) return NotifDecision.Suppress // replayed duplicate
        return NotifDecision.Post(replyRequest(key, storedId = storedId))
    }

    /**
     * A request that needs the user (F42.01, A10), from [bot] or naming none (a server with one bot, or one whose bots are
     * not known yet): the same copy either way. An approval reads "Approval needed" and "Review" over who waits;
     * everything else that asks for something reads "Hermes has a question" and "Answer". No command, question or
     * value is in any of them. A muted bot posts nothing (D4), nor does a foreground app. [storedId] is the chat the
     * tap opens (BL-14): the stored one, never the runtime id the request carries.
     */
    fun onServerRequest(
        prompt: AgentPrompt.Active,
        foreground: Boolean,
        bot: String? = null,
        muted: Boolean = false,
        alreadyPostedKeys: Set<String> = emptySet(),
        storedId: String? = null,
    ): NotifDecision {
        if (foreground || muted) return NotifDecision.Suppress
        val key = srqKey(prompt.srqId)
        if (key in alreadyPostedKeys) return NotifDecision.Suppress // reconnect replay: dedup by stable srq key
        val (title, text, action) = when (prompt) {
            is AgentPrompt.Approval ->
                Triple(KargaNotifications.APPROVAL.title, KargaNotifications.approvalLine(bot), KargaNotifications.APPROVAL.action)
            is AgentPrompt.Generic -> return NotifDecision.Suppress // desktop bridges: no card, no ping
            // Clarify, Secret, Sudo, VaultCode, VaultUnlock, VaultSaveLogin: a question, never the command or the value
            else -> Triple(KargaNotifications.questionTitle(bot), KargaNotifications.QUESTION_LINE, KargaNotifications.QUESTION.action)
        }
        return NotifDecision.Post(NotifRequest(key, NotifChannel.APPROVALS, title, text, bot = bot, action = action, storedId = storedId))
    }

    /** request.cancel withdrew an srq → cancel its notification too. */
    fun onServerRequestCancelled(srqId: String): NotifDecision.Cancel = NotifDecision.Cancel(srqKey(srqId))

    // ── F42: notices per bot (D3, A9, A10) ───────────────────────────────

    /** A9: what the lock screen shows of every notice. */
    const val PUBLIC_TITLE = "Karga"
    const val PUBLIC_TEXT = "New activity — open Karga"
    const val OPEN = "Open"

    /** A reply that ended in [bot] (A10). One per bot, replaced by the next. */
    fun botReply(bot: String, foreground: Boolean, muted: Boolean, storedId: String? = null): NotifDecision {
        if (foreground || muted) return NotifDecision.Suppress
        return NotifDecision.Post(replyRequest(replyKey(bot), bot, storedId))
    }

    fun replyKey(bot: String): String = "reply:$bot"

    /** A reply's notice (A10): [KargaNotifications.REPLY]'s words over who has finished — with a bot, without one, from a wake. */
    private fun replyRequest(key: String, bot: String? = null, storedId: String? = null): NotifRequest =
        NotifRequest(
            key = key,
            channel = NotifChannel.MESSAGES,
            title = KargaNotifications.REPLY.title,
            preview = KargaNotifications.replyLine(bot),
            bot = bot,
            action = KargaNotifications.REPLY.action,
            storedId = storedId,
        )

    // ── E1: cron-channel deliveries ─────────────────────────────────────

    /**
     * A cron-channel delivery's system-notification REQUEST (posted only when the app is backgrounded — the routing
     * lives in CronChannelPolicy). Fixed words: neither the job's name nor its result is in it.
     */
    fun cronDelivery(key: String): NotifRequest =
        NotifRequest(
            key = key,
            channel = NotifChannel.CRON,
            title = KargaNotifications.SCHEDULED_JOB.title,
            preview = KargaNotifications.SCHEDULED_JOB_LINE,
            action = KargaNotifications.SCHEDULED_JOB.action,
        )

    // ── BL-13: a wake's notices, made here too ──────────────────────────

    /** The key of §5b's generic notice, posted 20 s after a wake that produced nothing. */
    const val WAKE_GENERIC_KEY = "wake-generic"

    fun wakeKey(storedId: String): String = "wake:$storedId"

    /**
     * N14.2: the wake digest found a new reply in [storedId] — the same words as any reply, one notification per chat,
     * replaced by the next wake for that chat. Nothing of the chat is handed in, so nothing of it can show.
     */
    fun wakeMessage(storedId: String): NotifRequest = replyRequest(wakeKey(storedId), storedId = storedId)

    /** §5b's generic notice when a wake produced nothing: A9's own words, as on the lock screen of every notice. */
    fun wakeGeneric(): NotifRequest = NotifRequest(WAKE_GENERIC_KEY, NotifChannel.MESSAGES, PUBLIC_TITLE, PUBLIC_TEXT)

    // ── keys ───────────────────────────────────────────────────────────

    fun messageKey(sessionId: String, seq: Long): String = "msg:$sessionId:$seq"

    fun srqKey(srqId: String): String = "srq:$srqId"

    fun notificationId(key: String): Int = key.hashCode()
}
