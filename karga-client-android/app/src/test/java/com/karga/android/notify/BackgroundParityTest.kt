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
    fun `an incoming reply posts on the messages channel with fixed words and none of the text`() {
        val d = NotificationPolicy.onReplyComplete("s1", 9, hasReply = true, foreground = false) as NotifDecision.Post
        assertEquals(NotifChannel.MESSAGES, d.request.channel)
        assertEquals("Reply ready", d.request.title)
        assertEquals("Hermes has finished.", d.request.preview)
    }

    @Test
    fun `nothing is posted while the app is in the foreground, and a replayed message is not posted twice`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 9, true, foreground = true))
        val key = NotificationPolicy.messageKey("s1", 9)
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 9, true, foreground = false, alreadyPostedKeys = setOf(key)))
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
    fun `one reply notice stands for the conversation, and opening the app clears it`() {
        val c = src("notify/NotificationCoordinator.kt")
        assertTrue("every reply of a server with one bot posts under the conversation's id", c.contains("CONVERSATION_KEY"))
        assertFalse("nothing of the conversation is stacked into a notice", c.contains("MessagingStyle"))
        assertTrue("opening the app takes the reply notice down", c.contains("manager.cancel(NotificationPolicy.notificationId(NotificationPolicy.CONVERSATION_KEY))"))
    }
}
