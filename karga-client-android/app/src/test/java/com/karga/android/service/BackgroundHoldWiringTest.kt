package com.karga.android.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Production wiring around the hold arbiter, pinned where a JVM test cannot reach: the runtime is the one writer of
 * the service (every start and stop goes through [BackgroundHold]'s port), MainActivity hands the backgrounding edge
 * to it and keeps stopping the service on return, and the notice takes its timing from the policy.
 */
class BackgroundHoldWiringTest {

    private fun src(path: String): String {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, "app/src/main/java/com/karga/android/$path").takeIf { it.exists() }?.let { return it.readText() }
            File(dir, "src/main/java/com/karga/android/$path").takeIf { it.exists() }?.let { return it.readText() }
            dir = dir.parentFile
        }
        error(path)
    }

    @Test
    fun `the runtime drives the service only through the hold - one writer starts and stops it`() {
        val r = src("ClientRuntime.kt")
        assertTrue(r.contains("BackgroundHold("))
        assertEquals("the port is the only start", 1, Regex("""ConnectionForegroundService\.start\(""").findAll(r).count())
        assertEquals("and the only stop", 1, Regex("""ConnectionForegroundService\.stop\(""").findAll(r).count())
        assertTrue(r.contains("ConnectionForegroundService.start(appContext)"))
        assertTrue(r.contains("ConnectionForegroundService.stop(appContext)"))
        assertTrue("parking the client is the hold's park port", r.contains("park = ::parkClient"))
        assertTrue("a sticky restart runs the full wake path", r.contains("onServiceRestartWake = {") && r.contains("onPushWake(com.karga.android.notify.WakeTrigger.SERVICE_RESTART)"))
        assertTrue("a refused background start is written to the push log", r.contains("onServiceStartRefused = {") && r.contains("\"fgs-rejected\""))
        assertTrue(r.contains("hold.onWake(trigger)"))
        assertTrue(r.contains("hold.onWakeSettled()"))
        assertTrue(r.contains("hold.onGatewayEvent("))
        assertTrue(r.contains("hold.onPrompt("))
        assertTrue(r.contains("hold.isHeld()"))
        assertTrue(r.contains("hold.onForegroundGained()"))
        assertTrue(r.contains("hold.onServiceStarted()"))
        assertTrue(r.contains("WakeNotifier.postGeneric(appContext)"))
        assertFalse("the turn and prompt feeds moved into the hold", r.contains("wakeMachine.onTurnStart("))
        assertFalse("the digest's 'window served' goes through the hold too", r.contains("wakeMachine.onNotified("))
        assertFalse("the deadline job moved into the hold", r.contains("holdCheckJob"))
    }

    @Test
    fun `MainActivity hands the backgrounding edge to the runtime and still stops the service on return`() {
        val m = src("MainActivity.kt")
        assertTrue(m.contains("runtime.onBackgrounded()"))
        assertTrue(m.contains("com.karga.android.service.ConnectionForegroundService.stop(this)"))
        assertFalse("the activity no longer starts the service itself", m.contains("ConnectionForegroundService.start("))
    }

    @Test
    fun `the service notice takes its timing from the policy and keeps the startForeground contract on every start`() {
        val s = src("service/ConnectionForegroundService.kt")
        assertTrue(s.contains("ServiceNoticePolicy.immediate("))
        assertTrue(s.contains("setForegroundServiceBehavior("))
        val onStartCommand = s.indexOf("override fun onStartCommand(")
        val startInForeground = s.indexOf("startInForeground()", onStartCommand)
        val delivered = s.indexOf("delivered()", onStartCommand)
        assertTrue(onStartCommand >= 0 && startInForeground in (onStartCommand + 1) until delivered)
    }
}
