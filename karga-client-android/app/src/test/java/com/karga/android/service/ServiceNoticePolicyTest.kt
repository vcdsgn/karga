package com.karga.android.service

import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the service notice is shown at once. The platform's timing flag exists from Android 12 (API 31); below it
 * the compat call is a no-op. It only removes the display delay for a notice Android would show anyway: the app's
 * notification permission, a channel the user turned off, or a channel that does not exist are all honoured.
 */
class ServiceNoticePolicyTest {

    @Test
    fun `Android 12 is where the timing flag exists - below it nothing is set`() {
        assertFalse(ServiceNoticePolicy.immediate(sdkInt = 30, notificationsEnabled = true, channelImportance = NotificationManager.IMPORTANCE_MIN))
        assertTrue(ServiceNoticePolicy.immediate(sdkInt = 31, notificationsEnabled = true, channelImportance = NotificationManager.IMPORTANCE_MIN))
        assertTrue(ServiceNoticePolicy.immediate(sdkInt = 36, notificationsEnabled = true, channelImportance = NotificationManager.IMPORTANCE_LOW))
    }

    @Test
    fun `eligibility honours the app permission and the channel the user turned off`() {
        assertFalse(ServiceNoticePolicy.immediate(sdkInt = 34, notificationsEnabled = false, channelImportance = NotificationManager.IMPORTANCE_MIN))
        assertFalse(ServiceNoticePolicy.immediate(sdkInt = 34, notificationsEnabled = true, channelImportance = NotificationManager.IMPORTANCE_NONE))
        assertFalse(ServiceNoticePolicy.immediate(sdkInt = 34, notificationsEnabled = true, channelImportance = null))
    }

    @Test
    fun `the flag is the platform's IMMEDIATE constant`() {
        assertEquals(Notification.FOREGROUND_SERVICE_IMMEDIATE, ServiceNoticePolicy.BEHAVIOR)
        assertEquals(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE, ServiceNoticePolicy.BEHAVIOR)
    }
}
