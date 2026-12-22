package com.karga.android.notify

import android.app.Notification
import android.app.NotificationManager
import com.karga.android.net.CronChannelPolicy
import com.karga.android.net.CronDelivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 notification payload: deliveries post on their OWN Android channel
 * (`cron` / "Scheduled jobs" — the user can mute it separately), lockscreen
 * PRIVATE, keyed for dedup/replace. The notice says only that a job finished:
 * never the job's name, never its result.
 */
class CronNotificationTest {

    @Test
    fun `the cron lane has its own channel id and name`() {
        assertEquals("cron", NotificationChannels.CRON)
        assertEquals("Scheduled jobs", NotificationChannels.CRON_CHANNEL_NAME)
        // distinct from every other lane — the separate-mute requirement
        assertTrue(NotificationChannels.CRON != NotificationChannels.MESSAGES)
        assertTrue(NotificationChannels.CRON != NotificationChannels.APPROVALS)
        assertTrue(NotificationChannels.CRON != NotificationChannels.CONNECTION)
    }

    @Test
    fun `the channel is lockscreen PRIVATE with default importance`() {
        // int constants are inlined at compile time — assertable on the JVM
        assertEquals(Notification.VISIBILITY_PRIVATE, NotificationChannels.CRON_LOCKSCREEN_VISIBILITY)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, NotificationChannels.CRON_IMPORTANCE)
    }

    @Test
    fun `the delivery request rides the cron channel with a stable key and fixed words`() {
        val request = NotificationPolicy.cronDelivery(key = "cron:20261002_090000_tip:41")
        assertEquals(NotifChannel.CRON, request.channel)
        assertEquals("cron:20261002_090000_tip:41", request.key)
        assertEquals("Scheduled job finished", request.title)
        assertEquals("Open Karga to read the result.", request.preview)
        assertEquals("Open", request.action)
        assertEquals("the words are written once, with every notice's", KargaNotifications.SCHEDULED_JOB.title, request.title)
        assertEquals(KargaNotifications.SCHEDULED_JOB_LINE, request.preview)
        assertEquals(KargaNotifications.SCHEDULED_JOB.action, request.action)
    }

    @Test
    fun `no job name on the wire - the notice is the same words anyway`() {
        // the live wire carries only the reply: a delivery without a job name notifies like one with it
        val nameless = CronDelivery(id = "9", label = null, preview = "The report is ready.", text = "The report is ready.", atMs = 0L)
        val named = nameless.copy(label = "nightly-backup")
        for (delivery in listOf(nameless, named)) {
            val routed = CronChannelPolicy.routeDelivery(viewingCronChannel = false, appInForeground = false, delivery = delivery, storedId = "x")
            assertEquals("cron:x:9", (routed as CronChannelPolicy.DeliveryRouting.StoreAndNotify).notice.key)
        }
    }
}
