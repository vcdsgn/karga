package com.karga.android.notify

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telegram-grade background behaviour: messages notify themselves, the service notification stays quiet. */
class BackgroundParityTest {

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
    fun `an incoming reply posts on the messages channel with the agent name and a plain preview`() {
        val d = NotificationPolicy.onReplyComplete("s1", 9, "a session title", "**Build** is [green](https://ci) ✔", foreground = false) as NotifDecision.Post
        assertEquals(NotifChannel.MESSAGES, d.request.channel)
        assertEquals("Karga", d.request.title)
        assertEquals("Build is green ✔", d.request.preview)
    }

    @Test
    fun `nothing is posted while the app is in the foreground, and a replayed message is not posted twice`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 9, "", "hi", foreground = true))
        val key = NotificationPolicy.messageKey("s1", 9)
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 9, "", "hi", foreground = false, alreadyPostedKeys = setOf(key)))
    }

    @Test
    fun `the foreground service notification is static - no status chatter`() {
        val service = src("service/ConnectionForegroundService.kt")
        assertFalse(service.contains("connected · backgrounded"))
        assertFalse(service.contains("reconnecting"))
        assertFalse("no live status updates", service.contains("status.collect"))
        assertEquals("Karga", com.karga.android.service.ConnectionForegroundService.NOTIFICATION_TEXT)
    }

    @Test
    fun `messages stack into one conversation notification that opening the app clears`() {
        val c = src("notify/NotificationCoordinator.kt")
        assertTrue(c.contains("MessagingStyle"))
        assertTrue(c.contains("CONVERSATION_KEY"))
        assertTrue("opening the app marks the stack read", c.contains("recentMessages.clear()"))
    }
}
