package com.karga.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.karga.android.notify.NotificationChannels
import com.karga.android.notify.NotificationPolicy
import com.karga.android.notify.TestWakeNotifier
import com.karga.android.notify.WakeNotifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The service's notice itself. Android 12+ holds a foreground-service notification that an app started from the
 * background for about ten seconds (the platform default, FOREGROUND_SERVICE_DEFERRED); on the release recording the
 * entry surfaced at 0:20, after the reply it was keeping alive, and read as a late extra. The notice must show at
 * once while the user lets it — and the timing flag must never stand in for a permission, a channel or a setting
 * the user turned off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConnectionServiceNoticeTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before
    fun channels() {
        NotificationChannels.createAll(app)
    }

    /**
     * What the builder's setForegroundServiceBehavior stored. The framework keeps it in a private field with no
     * public getter (the SDK stub exposes only the setter), so the pinned SDK 34 jar is read by name.
     */
    private fun deferBehavior(notice: Notification): Int =
        Notification::class.java.getDeclaredField("mFgsDeferBehavior").apply { isAccessible = true }.getInt(notice)

    private fun startedNotice(): Pair<Notification, Int> {
        val service = Robolectric.buildService(ConnectionForegroundService::class.java).create().startCommand(0, 1).get()
        val shadow = shadowOf(service)
        return shadow.lastForegroundNotification to shadow.lastForegroundNotificationId
    }

    @Test
    fun `on Android 12 and up the notice is shown at once while the user allows it`() {
        val (notice, id) = startedNotice()
        assertEquals(Notification.FOREGROUND_SERVICE_IMMEDIATE, deferBehavior(notice))
        assertEquals(NotificationChannels.CONNECTION, notice.channelId)
        assertTrue("static and silent, as before", notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Karga", ConnectionForegroundService.NOTIFICATION_TEXT)
        assertTrue(id > 0)
    }

    @Test
    fun `a blocked connection channel keeps the platform default - the flag never overrides the user`() {
        manager.createNotificationChannel(
            NotificationChannel(NotificationChannels.CONNECTION, "Connection", NotificationManager.IMPORTANCE_NONE),
        )
        assertEquals(
            "precondition: the shadow keeps the user's importance, as the system does",
            NotificationManager.IMPORTANCE_NONE,
            manager.getNotificationChannel(NotificationChannels.CONNECTION).importance,
        )
        val (notice, _) = startedNotice()
        assertEquals("unset: the platform default, which the system reads as deferred", Notification.FOREGROUND_SERVICE_DEFAULT, deferBehavior(notice))
    }

    @Test
    fun `notifications turned off for the app keep the platform default too`() {
        shadowOf(manager).setNotificationsEnabled(false)
        val (notice, _) = startedNotice()
        assertEquals("unset: the platform default, which the system reads as deferred", Notification.FOREGROUND_SERVICE_DEFAULT, deferBehavior(notice))
    }

    @Test
    fun `the service notice is its own notification - stopping it can never take a reply down`() {
        val (notice, id) = startedNotice()
        val others = listOf(
            NotificationPolicy.CONVERSATION_KEY,
            NotificationPolicy.messageKey("session-1", 17),
            NotificationPolicy.srqKey("srq-abcdef123456"),
            WakeNotifier.GENERIC_KEY,
            TestWakeNotifier.KEY,
            "wake:chat",
        ).map(NotificationPolicy::notificationId)
        assertTrue("the service's id is no message, approval, wake or test id", id !in others)
        assertEquals(NotificationChannels.CONNECTION, notice.channelId)
    }

    @Test
    fun `a stop the start has answered removes the notice - never detached to outlive the service`() {
        ConnectionForegroundService.start(app)
        ConnectionForegroundService.stop(app)
        val service = Robolectric.buildService(ConnectionForegroundService::class.java).create().startCommand(0, 1).get()
        val shadow = shadowOf(service)
        assertTrue(shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        assertFalse("REMOVE, never DETACH: a detached notice would outlive the service as an orphan entry", shadow.isLastForegroundNotificationAttached)
    }

    @Test
    fun `a start while the service runs keeps it running - whether to hold is the runtime's decision`() {
        ConnectionForegroundService.start(app)
        val service = Robolectric.buildService(ConnectionForegroundService::class.java).create().startCommand(0, 1).get()
        assertFalse(shadowOf(service).isStoppedBySelf)
        ConnectionForegroundService.start(app)
        service.onStartCommand(null, 0, 2)
        assertFalse("a second start re-posts the notice and leaves the service up", shadowOf(service).isStoppedBySelf)
        assertFalse(shadowOf(service).isForegroundStopped)
        assertEquals("the same static notice again", 1, shadowOf(service).lastForegroundNotificationId)
        assertNull("no stop reached the system", shadowOf(app).nextStoppedService)
    }
}
