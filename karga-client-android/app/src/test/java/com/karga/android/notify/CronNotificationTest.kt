package com.karga.android.notify

import android.app.Notification
import android.app.NotificationManager
import com.karga.android.net.CronDeliveryNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 notification payload: deliveries post on their OWN Android channel
 * (`cron` / "Scheduled jobs" — V can mute it separately), lockscreen
 * PRIVATE (no job content on the lock screen), keyed for dedup/replace.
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
    fun `the delivery request rides the cron channel with a stable key`() {
        val request = NotificationPolicy.cronDelivery(
            key = "cron:20261002_090000_tip:41",
            label = "nightly-backup",
            preview = "Nightly backup completed without errors.",
        )
        assertEquals(NotifChannel.CRON, request.channel)
        assertEquals("nightly-backup", request.title)
        assertEquals("Nightly backup completed without errors.", request.preview)
        assertEquals("cron:20261002_090000_tip:41", request.key)
        assertTrue(request.hasContent())
    }

    @Test
    fun `no job name on the wire - the renderer stands the channel name in, never invented copy`() {
        val request = NotificationPolicy.cronDelivery(
            key = "cron:x:1",
            label = "",
            preview = "The report is ready.",
        )
        // the REQUEST stays label-less (blank ≠ content)…
        assertEquals("", request.title)
        assertTrue(request.hasContent()) // the preview carries it
        assertEquals("Scheduled jobs", NotificationPolicy.CRON_FALLBACK_TITLE)
    }

    @Test
    fun `long previews trim like every other lane`() {
        val request = NotificationPolicy.cronDelivery("cron:x:2", "", "word ".repeat(40))
        assertTrue(request.preview.length <= NotificationPolicy.PREVIEW_MAX)
        assertTrue(request.preview.endsWith("…"))
    }

    @Test
    fun `a contentless delivery never posts (A17 invariant holds on the cron lane)`() {
        val request = NotificationPolicy.cronDelivery("cron:x:3", "", "   ")
        assertTrue(!request.hasContent())
    }
}
