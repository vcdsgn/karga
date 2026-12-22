package com.karga.android.notify

import com.karga.android.net.ConnectionConfig
import com.karga.android.net.ConnectionConfigStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telegram-grade background delivery: channels, service type, profile — pinned in source/manifest. */
class BackgroundDeliveryTest {

    private fun file(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, "app/src/$rel").takeIf { it.exists() }?.let { return it.readText() }
            File(dir, "src/$rel").takeIf { it.exists() }?.let { return it.readText() }
            dir = dir.parentFile
        }
        error(rel)
    }

    @Test
    fun `channels - the connection is IMPORTANCE_MIN, messages and approvals are HIGH and private, old ids are deleted`() {
        val c = file("main/java/com/karga/android/notify/NotificationChannels.kt")
        assertEquals("connection_v2", NotificationChannels.CONNECTION)
        assertEquals("messages_v3", NotificationChannels.MESSAGES)
        assertEquals("approvals_v2", NotificationChannels.APPROVALS)
        assertTrue(Regex("""NotificationChannel\(CONNECTION,[^)]*IMPORTANCE_MIN""").containsMatchIn(c))
        assertTrue(Regex("""NotificationChannel\(MESSAGES,[^)]*IMPORTANCE_HIGH""").containsMatchIn(c))
        assertTrue(Regex("""NotificationChannel\(APPROVALS,[^)]*IMPORTANCE_HIGH""").containsMatchIn(c))
        assertTrue(c.contains("deleteNotificationChannel(LEGACY_SYNC)") && c.contains("deleteNotificationChannel(LEGACY_MESSAGES)"))
        assertTrue(
            "BL-13: the lanes until the lock screen was made private are deleted too",
            c.contains("deleteNotificationChannel(LEGACY_MESSAGES_V2)") && c.contains("deleteNotificationChannel(LEGACY_APPROVALS)"),
        )
        val now = setOf(NotificationChannels.CONNECTION, NotificationChannels.MESSAGES, NotificationChannels.APPROVALS)
        val old = setOf(NotificationChannels.LEGACY_SYNC, NotificationChannels.LEGACY_MESSAGES, NotificationChannels.LEGACY_MESSAGES_V2, NotificationChannels.LEGACY_APPROVALS)
        assertEquals("a changed channel needs a NEW id", emptySet<String>(), now intersect old)
    }

    @Test
    fun `the foreground service is specialUse - no 6h dataSync cap - with its subtype property and a defensive onTimeout`() {
        val m = file("main/AndroidManifest.xml")
        assertTrue(m.contains("android:foregroundServiceType=\"specialUse\""))
        assertTrue(m.contains("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"))
        assertTrue(m.contains("FOREGROUND_SERVICE_SPECIAL_USE"))
        assertFalse(m.contains("dataSync"))
        assertFalse(m.contains("FOREGROUND_SERVICE_DATA_SYNC"))
        assertFalse("K57: no build asks for a battery-optimisation exemption", m.contains("BATTERY_OPTIMIZATIONS"))
        val s = file("main/java/com/karga/android/service/ConnectionForegroundService.kt")
        assertTrue(s.contains("FOREGROUND_SERVICE_TYPE_SPECIAL_USE"))
        assertFalse(s.contains("FOREGROUND_SERVICE_TYPE_DATA_SYNC"))
        assertTrue(s.contains("override fun onTimeout(startId: Int, fgsType: Int)"))
    }

    @Test
    fun `no battery exemption is asked - Play refuses it, and the foreground service is the app's answer to doze`() {
        // K57: the permission and the one-time request are gone from every build, and nothing replaced them.
        val manifests = listOf("main", "github", "play").mapNotNull { rel ->
            var dir: File? = File(System.getProperty("user.dir")!!)
            var found: File? = null
            while (dir != null && found == null) {
                found = listOf(File(dir, "app/src/$rel/AndroidManifest.xml"), File(dir, "src/$rel/AndroidManifest.xml")).firstOrNull { it.isFile }
                dir = dir.parentFile
            }
            found
        }
        assertTrue("the main and github manifests are found", manifests.size >= 2)
        manifests.forEach { assertFalse(it.path, it.readText().contains("BATTERY_OPTIMIZATIONS")) }
        val a = file("main/java/com/karga/android/MainActivity.kt")
        assertFalse(a.contains("BATTERY_OPTIMIZATIONS"))
        assertFalse(a.contains("battery_exemption_asked"))
    }

    @Test
    fun `the app binds to the main profile when a device stored none`() {
        assertEquals("default", ConnectionConfig.DEFAULT_GATEWAY_PROFILE)
        assertEquals("default", ConnectionConfigStore.effectiveProfile(null))
        assertEquals("default", ConnectionConfigStore.effectiveProfile("  "))
        assertEquals("work", ConnectionConfigStore.effectiveProfile("work"))
    }

    @Test
    fun `a message replayed after a reconnect posts once and never twice`() {
        // the replay (session.events.since) re-emits message.complete with the original seq: dedup by key
        val first = NotificationPolicy.onReplyComplete("s1", 12, hasReply = true, foreground = false) as NotifDecision.Post
        val again = NotificationPolicy.onReplyComplete("s1", 12, hasReply = true, foreground = false, alreadyPostedKeys = setOf(first.request.key))
        assertEquals(NotifDecision.Suppress, again)
        assertEquals(NotifChannel.MESSAGES, first.request.channel)
    }
}
