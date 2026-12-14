package com.karga.android.notify

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.karga.android.MainActivity
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.contract.generated.MessageCompletePayload
import com.karga.android.contract.payloadAs
import com.karga.android.contract.generated.SessionTitlePayload
import com.karga.android.net.AgentPrompt
import com.karga.android.net.CronDeliveryNotice
import com.karga.android.net.EXTRA_OPEN_CRON_CHANNEL
import com.karga.android.net.GatewayClient
import com.karga.android.contract.flattenText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * N14.2: a wake-message notification tap carries the chat's stored id —
 * MainActivity routes it (same singleTask relaunch as the cron tap).
 */
const val EXTRA_OPEN_WAKE_SESSION = "com.karga.android.open_wake_session"

/** F42: a notice that names a bot opens that bot (and the chat, when the notice knows it). */
const val EXTRA_OPEN_BOT = "com.karga.android.open_bot"

/**
 * Bots (F42; D3, D4): which bot a notice names and whether that bot is muted on this phone. A server with one bot
 * names none, and today's notices stand (F16).
 */
interface BotNotices {
    /** The bot [sessionId] belongs to, on a server with several bots; null with one bot. */
    fun botFor(sessionId: String?): String?
    fun isMuted(bot: String): Boolean
    /** The stored chat [sessionId] was resumed from, when known. */
    fun storedOf(sessionId: String): String = sessionId
}

/**
 * Bridges transport events into notifications (A9), thin over the pure
 * [NotificationPolicy]. Decision AND posting run on Main.immediate — the
 * same thread lifecycle callbacks arrive on — so a backgrounding
 * transition can never interleave with a post (the A7-style race).
 *
 * Suppression contract: zero 'messages'/'approvals' notifications while
 * the tracker says foreground, regardless of who emitted the event.
 */
class NotificationCoordinator(
    private val context: Context,
    clients: StateFlow<GatewayClient?>,
    private val tracker: ForegroundTracker,
    /** E1: the cron channel's runtime session — its replies post on the `cron` lane, never the generic messages lane. */
    private val cronRuntimeSession: StateFlow<String?>? = null,
    /** Bots (F42): null names no bot, as before bots. */
    private val bots: BotNotices? = null,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate),
) {

    private val postedKeys = MutableStateFlow<Set<String>>(emptySet())
    private val recentMessages = ArrayDeque<String>()
    private val sessionTitle = MutableStateFlow("")

    init {
        // reply completions + session titles
        scope.launch {
            clients.flatMapLatest { client -> client?.events ?: emptyFlow() }.collect { frame ->
                when (frame.frame.params.type) {
                    GatewayEvents.MESSAGE_COMPLETE -> onReplyComplete(frame)
                    GatewayEvents.SESSION_TITLE -> {
                        val payload = runCatching {
                            frame.payloadAs(SessionTitlePayload.serializer())
                        }.getOrNull() ?: return@collect
                        sessionTitle.value = payload.title
                    }
                    else -> Unit
                }
            }
        }
        // server requests: post / cancel
        scope.launch {
            clients.flatMapLatest { client -> client?.prompts ?: emptyFlow() }.collect { prompt ->
                when (prompt) {
                    is AgentPrompt.Active -> onServerRequest(prompt)
                    is AgentPrompt.Cancelled -> apply(NotificationPolicy.onServerRequestCancelled(prompt.srqId))
                }
            }
        }
    }

    private fun onReplyComplete(frame: GatewayFrame.Event) {
        // E1: the cron channel owns its own lane — a delivery reply never hits the
        // generic 'messages' notification (that would double-post and leak it into
        // the wrong mute target).
        val cronSid = cronRuntimeSession?.value
        if (cronSid != null && frame.frame.params.sessionId == cronSid) return
        val sid = frame.frame.params.sessionId
        bots?.botFor(sid)?.let { bot ->
            apply(NotificationPolicy.botReply(bot, tracker.isForeground, bots.isMuted(bot), sid?.let(bots::storedOf)))
            return
        }
        val payload = runCatching { frame.payloadAs(MessageCompletePayload.serializer()) }.getOrNull() ?: return
        val decision = NotificationPolicy.onReplyComplete(
            sessionId = frame.frame.params.sessionId,
            seq = frame.frame.params.seq,
            title = sessionTitle.value,
            text = payload.text.flattenText(),
            foreground = tracker.isForeground,
            alreadyPostedKeys = postedKeys.value,
        )
        apply(decision)
    }

    private fun onServerRequest(prompt: AgentPrompt.Active) {
        bots?.botFor(prompt.sessionId)?.let { bot ->
            apply(NotificationPolicy.botRequest(prompt, bot, tracker.isForeground, bots.isMuted(bot), postedKeys.value))
            return
        }
        apply(
            NotificationPolicy.onServerRequest(
                prompt = prompt,
                foreground = tracker.isForeground,
                alreadyPostedKeys = postedKeys.value,
            ),
        )
    }

    /** Called by [SrqActionReceiver] after a notification action answers an srq. */
    fun onAnswered(srqId: String) {
        apply(NotificationPolicy.onServerRequestAnswered(srqId))
    }

    private fun apply(decision: NotifDecision) {
        when (decision) {
            is NotifDecision.Suppress -> Unit
            is NotifDecision.Post -> post(decision.request)
            is NotifDecision.Cancel -> cancel(decision.key)
        }
    }

    private fun post(request: NotifRequest) {
        if (!request.hasContent()) return // A17: never contentless
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return // denial handled silently
        postedKeys.value = postedKeys.value + request.key
        if (request.bot != null) {
            postBotNotice(manager, request)
            return
        }

        val tap = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, channelName(request.channel))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(request.title)
            .setContentText(request.preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(request.preview))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)

        if (request.channel == NotifChannel.MESSAGES) {
            // Telegram-style stacking: ONE notification for the conversation, the newest previews listed in it
            recentMessages.addLast(request.preview)
            while (recentMessages.size > MAX_STACKED) recentMessages.removeFirst()
            val agent = androidx.core.app.Person.Builder().setName(request.title).build()
            val style = NotificationCompat.MessagingStyle(agent)
            recentMessages.forEach { style.addMessage(it, System.currentTimeMillis(), agent) }
            builder.setStyle(style).setNumber(recentMessages.size).setOnlyAlertOnce(false)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE).setGroup(NotificationPolicy.CONVERSATION_KEY)
            manager.notify(NotificationPolicy.notificationId(NotificationPolicy.CONVERSATION_KEY), builder.build())
            return
        }

        if (request.approvalActions && request.srqId != null) {
            builder.addAction(
                0,
                "APPROVE",
                SrqActionReceiver.pendingIntent(context, request.srqId, approve = true),
            )
            builder.addAction(
                0,
                "DENY",
                SrqActionReceiver.pendingIntent(context, request.srqId, approve = false),
            )
        }
        manager.notify(NotificationPolicy.notificationId(request.key), builder.build())
    }

    private fun cancel(key: String) {
        NotificationManagerCompat.from(context)
            .cancel(NotificationPolicy.notificationId(key))
        postedKeys.value = postedKeys.value - key
    }

    /**
     * E1: post a cron-channel delivery (the app is backgrounded — CronChannelPolicy
     * routed it here). Own channel, PRIVATE lockscreen visibility, tap opens the
     * cron channel. Keyed for dedup/replace like every other lane.
     */
    fun postCronDelivery(notice: CronDeliveryNotice) {
        val request = NotificationPolicy.cronDelivery(notice.key, notice.label ?: "", notice.preview)
        if (!request.hasContent()) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        postedKeys.value = postedKeys.value + request.key

        val tap = PendingIntent.getActivity(
            context,
            CRON_TAP_REQUEST_CODE,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_CRON_CHANNEL, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, NotificationChannels.CRON)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(request.title.ifBlank { NotificationPolicy.CRON_FALLBACK_TITLE })
            .setContentText(request.preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(request.preview))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            // channel-level PRIVATE covers 8.0+; this covers the builder path too
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        manager.notify(NotificationPolicy.notificationId(request.key), builder.build())
    }

    /**
     * F42: a notice that names its bot (D3): the bot as the header's sub-text ("Karga · ops · now"), never the
     * conversation; each bot its own group and its own channel (Android freezes a channel's importance, so a bot's
     * channel is new and the four are untouched); the lock screen shows the public version (A9); one action, which
     * opens Karga on that bot. Nothing is approved from the shade.
     */
    private fun postBotNotice(manager: NotificationManagerCompat, request: NotifRequest) {
        val bot = request.bot ?: return
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_BOT, bot)
            .apply { request.storedId?.let { putExtra(EXTRA_OPEN_WAKE_SESSION, it) } }
        val tap = PendingIntent.getActivity(
            context,
            request.key.hashCode(),
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val channel = NotificationChannels.ensureBot(context, bot)
        val public = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(NotificationPolicy.PUBLIC_TITLE)
            .setContentText(NotificationPolicy.PUBLIC_TEXT)
            .setContentIntent(tap)
            .addAction(0, NotificationPolicy.OPEN, tap)
            .build()
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setSubText(bot)
            .setContentTitle(request.title)
            .setContentText(request.preview)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(if (request.channel == NotifChannel.APPROVALS) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_MESSAGE)
            .setGroup(NotificationChannels.botGroup(bot))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
        request.action?.let { builder.addAction(0, it, tap) }
        manager.notify(NotificationPolicy.notificationId(request.key), builder.build())
    }

    /**
     * N14.2: did the live socket's replay already notify this chat? The wake
     * digest skips a second notification for the same reply (dedup by the
     * `msg:<sid>:<seq>` keys the replay posted).
     */
    fun hasPostedMessageFor(sessionId: String): Boolean =
        postedKeys.value.any { it.startsWith("msg:$sessionId:") } ||
            bots?.botFor(sessionId)?.let { NotificationPolicy.replyKey(it) in postedKeys.value } == true

    /**
     * N14.2: the wake digest found new replies in this chat — one message
     * notification PER CHAT, the messages lane's look (channel, icon, group),
     * tap opens THAT chat. Suppressed while foregrounded: a wake never runs
     * foregrounded, but the never-notify-what-V-is-viewing check is kept.
     */
    fun postWakeMessage(storedId: String, title: String, preview: String, bot: String? = null) {
        if (tracker.isForeground) return
        if (bot != null) {
            // F42: a server with several bots names the bot and never the conversation
            val decision = NotificationPolicy.botReply(bot, foreground = false, muted = bots?.isMuted(bot) == true, storedId = storedId)
            if (decision is NotifDecision.Post) post(decision.request.copy(key = "wake:$storedId"))
            return
        }
        val request = NotifRequest(
            key = "wake:$storedId",
            channel = NotifChannel.MESSAGES,
            title = title.ifBlank { NotificationPolicy.AGENT_NAME },
            preview = NotificationPolicy.previewOf(preview),
        )
        if (!request.hasContent()) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        postedKeys.value = postedKeys.value + request.key

        val tap = PendingIntent.getActivity(
            context,
            storedId.hashCode(),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_WAKE_SESSION, storedId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, NotificationChannels.MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(request.title)
            .setContentText(request.preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(request.preview))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setGroup(NotificationPolicy.CONVERSATION_KEY)
        manager.notify(NotificationPolicy.notificationId(request.key), builder.build())
    }

    /**
     * A17: opening the app clears stale message/approval notifications —
     * the conversation is on screen, the pings have served their purpose.
     * Called from MainActivity.onStart (the FGS 'sync' notification goes
     * away with the service itself).
     */
    fun onForegrounded() {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        postedKeys.value.forEach { key -> manager.cancel(NotificationPolicy.notificationId(key)) }
        manager.cancel(NotificationPolicy.notificationId(NotificationPolicy.CONVERSATION_KEY)) // the stacked message notification
        recentMessages.clear() // read: the next message starts a fresh stack
        postedKeys.value = emptySet()
    }

    private companion object { const val MAX_STACKED = 5; const val CRON_TAP_REQUEST_CODE = 4100 }

    private fun channelName(channel: NotifChannel): String = when (channel) {
        NotifChannel.SYNC -> NotificationChannels.CONNECTION
        NotifChannel.MESSAGES -> NotificationChannels.MESSAGES
        NotifChannel.APPROVALS -> NotificationChannels.APPROVALS
        NotifChannel.CRON -> NotificationChannels.CRON
    }
}

/**
 * Direct Approve/Deny from an 'approvals' notification (A9): answers the
 * open srq via the same plain-response-frame path as the in-app card — no
 * activity launch. Cancels the notification either way.
 */
class SrqActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val srqId = intent.getStringExtra(EXTRA_SRQ_ID) ?: return
        val approve = intent.getBooleanExtra(EXTRA_APPROVE, false)
        val app = context.applicationContext as com.karga.android.KargaApplication
        val client = app.runtime.clients.value
        val prompt = client?.openPrompts()?.firstOrNull { it.srqId == srqId } as? AgentPrompt.Approval
        if (prompt != null) {
            client.respondApproval(
                prompt,
                if (approve) {
                    com.karga.android.contract.generated.ApprovalChoice.ONCE
                } else {
                    com.karga.android.contract.generated.ApprovalChoice.DENY
                },
            )
        }
        app.runtime.notificationCoordinator?.onAnswered(srqId)
    }

    companion object {
        private const val EXTRA_SRQ_ID = "srq_id"
        private const val EXTRA_APPROVE = "approve"

        fun pendingIntent(context: Context, srqId: String, approve: Boolean): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                (srqId + approve).hashCode(),
                Intent(context, SrqActionReceiver::class.java)
                    .putExtra(EXTRA_SRQ_ID, srqId)
                    .putExtra(EXTRA_APPROVE, approve),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
