package com.karga.android.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Channel registry. Android freezes a channel's importance once it exists, so changing it means a NEW id:
 *  - [CONNECTION] (IMPORTANCE_MIN): the foreground service's notification — silent, no status-bar icon,
 *    collapsed in the shade. Invisible while connected, like Telegram's.
 *  - [MESSAGES] (IMPORTANCE_HIGH): incoming replies — heads-up and sound, like Telegram.
 *  - [APPROVALS] (IMPORTANCE_HIGH): approvals and questions that need an answer.
 *  - [CRON] (IMPORTANCE_DEFAULT): scheduled-job results from the cron channel (E1) — its own
 *    channel so V can mute it separately; lockscreen PRIVATE (no content on the lock screen).
 * The superseded ids ([LEGACY_SYNC], [LEGACY_MESSAGES]) are deleted on startup.
 */
object NotificationChannels {
    const val CONNECTION = "connection_v2"
    const val MESSAGES = "messages_v2"
    const val APPROVALS = "approvals"
    const val CRON = "cron"

    const val LEGACY_SYNC = "sync"
    const val LEGACY_MESSAGES = "messages"

    /** The user-visible name of the cron channel (own mute target, E1). */
    const val CRON_CHANNEL_NAME = "Scheduled jobs"

    /** E1: no job content on the lock screen — presence only (asserted by CronNotificationTest). */
    val CRON_LOCKSCREEN_VISIBILITY: Int = Notification.VISIBILITY_PRIVATE

    /** E1: visible + sound, no heads-up — quieter than a chat reply. */
    val CRON_IMPORTANCE: Int = NotificationManager.IMPORTANCE_DEFAULT

    fun createAll(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        manager.deleteNotificationChannel(LEGACY_SYNC)
        manager.deleteNotificationChannel(LEGACY_MESSAGES)
        manager.createNotificationChannel(
            NotificationChannel(CONNECTION, "Connection", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            NotificationChannel(APPROVALS, "Approvals", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            NotificationChannel(CRON, CRON_CHANNEL_NAME, CRON_IMPORTANCE).apply {
                // E1: no job output on the lock screen — presence only, like Telegram's private previews.
                lockscreenVisibility = CRON_LOCKSCREEN_VISIBILITY
            },
        )
    }
}
