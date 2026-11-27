package com.karga.android.service

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A stop that arrives before Android has delivered the start (the background wake check starting and parking at once)
 * must not remove the service before it calls startForeground(): Android kills the app for that. The stop waits for
 * the start, which answers and then stops.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConnectionServiceRaceTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test
    fun `a stop right after a start waits for the start, then the service stops itself`() {
        ConnectionForegroundService.start(app)
        ConnectionForegroundService.stop(app)
        // nothing was removed before the start was delivered
        assertNull(shadowOf(app).nextStoppedService)
        val service = Robolectric.buildService(ConnectionForegroundService::class.java).create().startCommand(0, 1).get()
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `a start that is delivered before any stop keeps running, and a later stop stops it`() {
        ConnectionForegroundService.start(app)
        val service = Robolectric.buildService(ConnectionForegroundService::class.java).create().startCommand(0, 1).get()
        assertFalse(shadowOf(service).isStoppedBySelf)
        ConnectionForegroundService.stop(app)
        assertTrue(shadowOf(app).nextStoppedService != null)
    }
}
