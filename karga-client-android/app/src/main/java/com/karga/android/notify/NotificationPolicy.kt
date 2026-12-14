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

/** One renderable notification request — pure data, the coordinator builds the Android object. */
data class NotifRequest(
    /** Stable dedup/replace key, e.g. "msg:s1:17" or "srq:srq-abc". */
    val key: String,
    val channel: NotifChannel,
    val title: String,
    val preview: String,
    /** Present for approval requests → direct Approve/Deny actions. */
    val srqId: String? = null,
    val approvalActions: Boolean = false,
    /** F42: the bot this notice names, on a server with several bots; null names none (today's notices, F16). */
    val bot: String? = null,
    /** F42: the one action, which opens Karga at the request ("Review", "Answer", "Open"). */
    val action: String? = null,
    /** F42: the chat to open, when the notice knows it. */
    val storedId: String? = null,
)

/**
 * A17: never post contentless notifications — a request with neither a
 * title nor a preview is suppressed at the policy layer, whichever path
 * produced it.
 */
fun NotifRequest.hasContent(): Boolean = title.isNotBlank() || preview.isNotBlank()

sealed interface NotifDecision {
    data class Post(val request: NotifRequest) : NotifDecision
    data object Suppress : NotifDecision
    data class Cancel(val key: String) : NotifDecision
}

/**
 * Pure notification decision logic (A9): foreground suppression, channel
 * selection, dedup/replace by stable key, cancel-on-answer, preview
 * truncation. No Android imports — JVM-testable.
 */
object NotificationPolicy {

    const val PREVIEW_MAX = 60

    /** Notification title for an incoming message: the agent's name, like a chat app's sender. */
    const val AGENT_NAME = "Karga"

    /** One notification per conversation (the app has a single continuous thread). */
    const val CONVERSATION_KEY = "conversation"

    // ── inbound events ─────────────────────────────────────────────────

    /** A reply completed (message.complete) — 'messages' unless foregrounded. */
    fun onReplyComplete(
        sessionId: String?,
        seq: Long?,
        title: String,
        text: String,
        foreground: Boolean,
        alreadyPostedKeys: Set<String> = emptySet(),
    ): NotifDecision {
        if (foreground) return NotifDecision.Suppress
        if (sessionId == null || seq == null) return NotifDecision.Suppress
        val key = messageKey(sessionId, seq)
        if (key in alreadyPostedKeys) return NotifDecision.Suppress // replayed duplicate
        val request = NotifRequest(
            key = key,
            channel = NotifChannel.MESSAGES,
            title = AGENT_NAME,
            preview = previewOf(text),
        )
        if (!request.hasContent()) return NotifDecision.Suppress // A17: never contentless
        return NotifDecision.Post(request)
    }

    /** A server request needs V — 'approvals' (high priority) unless foregrounded. */
    fun onServerRequest(
        prompt: AgentPrompt.Active,
        foreground: Boolean,
        alreadyPostedKeys: Set<String> = emptySet(),
    ): NotifDecision {
        if (foreground) return NotifDecision.Suppress
        val key = srqKey(prompt.srqId)
        if (key in alreadyPostedKeys) return NotifDecision.Suppress // reconnect replay: dedup by stable srq key
        val actionable = prompt is AgentPrompt.Approval
        val (title, preview) = when (prompt) {
            is AgentPrompt.Approval -> "APPROVAL" to prompt.params.command.ifBlank { prompt.params.description }
            is AgentPrompt.Clarify -> "CLARIFY" to (prompt.params.questions.firstOrNull()?.question ?: "the agent needs an answer")
            is AgentPrompt.Secret -> "SECRET" to prompt.params.prompt
            is AgentPrompt.Sudo -> "SUDO" to prompt.params.command
            is AgentPrompt.VaultCode -> "VAULT CODE" to (prompt.params.hint ?: "one-time code requested")
            is AgentPrompt.VaultUnlock -> "VAULT UNLOCK" to "unlock ${prompt.params.displayName}"
            is AgentPrompt.VaultSaveLogin -> "SAVE LOGIN" to "save login for ${prompt.params.site}"
            is AgentPrompt.Generic -> return NotifDecision.Suppress // desktop bridges: no card, no ping
        }
        return NotifDecision.Post(
            NotifRequest(
                key = key,
                channel = NotifChannel.APPROVALS,
                title = title,
                preview = previewOf(preview),
                srqId = if (actionable) prompt.srqId else null,
                approvalActions = actionable,
            ),
        )
    }

    /** srq answered from any surface (card, notification action) → cancel its notification. */
    fun onServerRequestAnswered(srqId: String): NotifDecision.Cancel = NotifDecision.Cancel(srqKey(srqId))

    /** request.cancel withdrew an srq → cancel its notification too. */
    fun onServerRequestCancelled(srqId: String): NotifDecision.Cancel = NotifDecision.Cancel(srqKey(srqId))

    // ── F42: notices per bot (D3, A9, A10) ───────────────────────────────

    /** F42.02 (A9): what the lock screen shows of every notice that names a bot. */
    const val PUBLIC_TITLE = "Karga"
    const val PUBLIC_TEXT = "New activity — open Karga"
    const val OPEN = "Open"

    /**
     * A request from [bot] that needs an answer (F42.01, A10): the bot's name and never the conversation. Muted bots
     * post nothing (D4); a foreground app posts nothing, as with every notice.
     */
    fun botRequest(prompt: AgentPrompt.Active, bot: String, foreground: Boolean, muted: Boolean, alreadyPostedKeys: Set<String> = emptySet()): NotifDecision {
        if (foreground || muted) return NotifDecision.Suppress
        val key = srqKey(prompt.srqId)
        if (key in alreadyPostedKeys) return NotifDecision.Suppress
        val (title, text, action) = when (prompt) {
            is AgentPrompt.Approval, is AgentPrompt.Sudo -> Triple("Approval needed", "$bot is waiting for your answer.", "Review")
            is AgentPrompt.Generic -> return NotifDecision.Suppress
            else -> Triple("$bot has a question", "Open Karga to answer it.", "Answer")
        }
        return NotifDecision.Post(NotifRequest(key, NotifChannel.APPROVALS, title, text, srqId = prompt.srqId, bot = bot, action = action))
    }

    /** A reply that ended in [bot] (A10): "Reply ready", "dev has finished.", "Open". One per bot, replaced by the next. */
    fun botReply(bot: String, foreground: Boolean, muted: Boolean, storedId: String? = null): NotifDecision {
        if (foreground || muted) return NotifDecision.Suppress
        return NotifDecision.Post(
            NotifRequest(replyKey(bot), NotifChannel.MESSAGES, "Reply ready", "$bot has finished.", bot = bot, action = OPEN, storedId = storedId),
        )
    }

    fun replyKey(bot: String): String = "reply:$bot"

    // ── E1: cron-channel deliveries ─────────────────────────────────────

    /** Notification title when the live wire carried no job name (it carries only the reply — R-b). */
    const val CRON_FALLBACK_TITLE = NotificationChannels.CRON_CHANNEL_NAME

    /**
     * A cron-channel delivery's system-notification REQUEST (posted only when
     * the app is backgrounded — the routing lives in CronChannelPolicy). The
     * [label] may be BLANK (live wire carries no job name, R-b) — the RENDERER
     * (coordinator) stands [CRON_FALLBACK_TITLE] in, so a blank delivery never
     * counts as content and never posts.
     */
    fun cronDelivery(key: String, label: String, preview: String): NotifRequest =
        NotifRequest(
            key = key,
            channel = NotifChannel.CRON,
            title = label,
            preview = previewOf(preview),
        )

    // ── keys + helpers ─────────────────────────────────────────────────

    fun messageKey(sessionId: String, seq: Long): String = "msg:$sessionId:$seq"

    fun srqKey(srqId: String): String = "srq:$srqId"

    fun notificationId(key: String): Int = key.hashCode()

    /** Markdown out, one line, ~60 characters: what a chat app shows under the sender's name. */
    fun stripMarkdown(text: String): String = text
        .replace(Regex("```[\\s\\S]*?```")) { it.value.removePrefix("```").removeSuffix("```").substringAfter('\n', "") }
        .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")   // links / images -> their text
        .replace(Regex("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+\\.)\\s+"), "")  // headings, quotes, list markers
        .replace(Regex("[*_~`]+"), "")                                // emphasis, strike, code ticks

    fun previewOf(text: String): String {
        val single = stripMarkdown(text).replace(Regex("\\s+"), " ").trim()
        return if (single.length <= PREVIEW_MAX) single else single.take(PREVIEW_MAX - 1) + "…"
    }
}
