package com.karga.android.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Channel registry. Android freezes a channel's importance and lock-screen visibility once it exists, so changing
 * either means a NEW id:
 *  - [CONNECTION] (IMPORTANCE_MIN): the foreground service's notification — silent, no status-bar icon,
 *    collapsed in the shade. Invisible while connected, like Telegram's.
 *  - [MESSAGES] (IMPORTANCE_HIGH, PRIVATE): incoming replies — heads-up and sound, like Telegram.
 *  - [APPROVALS] (IMPORTANCE_HIGH, PRIVATE): approvals and questions that need an answer.
 *  - [CRON] (IMPORTANCE_DEFAULT, PRIVATE): scheduled-job results from the cron channel (E1) — its own
 *    channel so the user can mute it separately; lockscreen PRIVATE (no content on the lock screen).
 * The superseded ids ([LEGACY_SYNC], [LEGACY_MESSAGES], [LEGACY_MESSAGES_V2], [LEGACY_APPROVALS]) are deleted on
 * startup.
 */
object NotificationChannels {
    const val CONNECTION = "connection_v2"
    const val MESSAGES = "messages_v3"
    const val APPROVALS = "approvals_v2"
    const val CRON = "cron"

    const val LEGACY_SYNC = "sync"
    const val LEGACY_MESSAGES = "messages"
    /** BL-13 (A9): the messages and approvals lanes until every notice was private on the lock screen. */
    const val LEGACY_MESSAGES_V2 = "messages_v2"
    const val LEGACY_APPROVALS = "approvals"

    /** The user-visible name of the cron channel (own mute target, E1). */
    const val CRON_CHANNEL_NAME = "Scheduled jobs"

    /** E1: no job content on the lock screen — presence only (asserted by CronNotificationTest). */
    val CRON_LOCKSCREEN_VISIBILITY: Int = Notification.VISIBILITY_PRIVATE

    /** BL-13 (A9): the lock screen shows every notice's public version, never the notice — on every lane. */
    val LOCKSCREEN_VISIBILITY: Int = Notification.VISIBILITY_PRIVATE

    /** E1: visible + sound, no heads-up — quieter than a chat reply. */
    val CRON_IMPORTANCE: Int = NotificationManager.IMPORTANCE_DEFAULT

    /** F42: one channel per bot, under the "Bots" group; created the first time the bot notifies. */
    const val BOT_PREFIX = "bot_v1_"
    const val BOTS_GROUP = "bots"

    fun botChannelId(bot: String): String = BOT_PREFIX + bot

    /** The shade's group of one bot's notices. */
    fun botGroup(bot: String): String = "bot:$bot"

    fun ensureBot(context: Context, bot: String): String {
        val id = botChannelId(bot)
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannel(id) == null) {
            manager.createNotificationChannelGroup(android.app.NotificationChannelGroup(BOTS_GROUP, "Bots"))
            manager.createNotificationChannel(
                NotificationChannel(id, bot, NotificationManager.IMPORTANCE_HIGH).apply {
                    group = BOTS_GROUP
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
        return id
    }

    fun createAll(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        manager.deleteNotificationChannel(LEGACY_SYNC)
        manager.deleteNotificationChannel(LEGACY_MESSAGES)
        manager.deleteNotificationChannel(LEGACY_MESSAGES_V2)
        manager.deleteNotificationChannel(LEGACY_APPROVALS)
        manager.createNotificationChannel(
            NotificationChannel(CONNECTION, "Connection", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = LOCKSCREEN_VISIBILITY
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(APPROVALS, "Approvals", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = LOCKSCREEN_VISIBILITY
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CRON, CRON_CHANNEL_NAME, CRON_IMPORTANCE).apply {
                // E1: no job output on the lock screen — presence only, like Telegram's private previews.
                lockscreenVisibility = CRON_LOCKSCREEN_VISIBILITY
            },
        )
    }
}
