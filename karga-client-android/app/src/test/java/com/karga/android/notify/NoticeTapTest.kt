package com.karga.android.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.CronDeliveryNotice
import com.karga.android.net.GatewayClient
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BL-14: what a notice's tap opens. Every notice's tap carries the bot and the stored chat it announces, when it
 * knows them, and has a request code of its own: extras are no part of an intent's identity, so two notices under one
 * request code would share a PendingIntent, and the last one's tap would stand for both.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NoticeTapTest {
    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before
    fun channels() {
        NotificationChannels.createAll(app)
    }

    /** The coordinator over a scripted socket, as the runtime wires it; [bots] names a bot per session, or none. */
    private class Wire(context: Context, scope: TestScope, bots: BotNotices?, cronStoredId: String? = null) {
        val transport = ScriptedTransport()
        val coordinator: NotificationCoordinator

        init {
            val client = GatewayClient(
                transport = transport,
                config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
                scope = scope.backgroundScope, // cancelled with the test: the socket is never stopped by hand
                backoff = BackoffPolicy(jitterRatio = 0.0),
            )
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e9"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":["approval","clarify","sudo"]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
            coordinator = NotificationCoordinator(
                context,
                MutableStateFlow(client),
                ForegroundTracker(),
                cronStoredId = MutableStateFlow(cronStoredId),
                bots = bots,
                scope = scope.backgroundScope,
            )
            scope.runCurrent()
        }

        fun request(srqId: String, method: String, params: String) {
            transport.frame(TestFrames.srqFrame(srqId, method, params))
        }

        fun reply(sessionId: String, seq: Long) {
            transport.frame(
                """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"$sessionId","seq":$seq,"payload":{"text":"The build is green","status":"complete"}}}""",
            )
        }
    }

    private fun posted(): List<Notification> = shadowOf(manager).allNotifications

    private fun title(n: Notification): String = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()

    private fun postedTitled(title: String): Notification =
        posted().firstOrNull { title(it) == title } ?: error("nothing was posted titled \"$title\"; posted: ${posted().map(::title)}")

    /** The tap of [n] and its action's, as the shade shows it. */
    private fun taps(n: Notification): List<PendingIntent> = listOf(n.contentIntent) + n.actions.orEmpty().map { it.actionIntent }

    /** One bot, `ops`, whose chat `s-rt` was resumed from the stored chat `s-stored`. */
    private fun ops() = object : BotNotices {
        override fun botFor(sessionId: String?): String? = "ops"
        override fun isMuted(bot: String): Boolean = false
        override fun storedOf(sessionId: String): String = if (sessionId == "s-rt") "s-stored" else sessionId
    }

    private fun opensTheApp(tap: PendingIntent, what: String): android.content.Intent {
        val shadow = shadowOf(tap)
        assertTrue("$what opens the app", shadow.isActivityIntent)
        assertEquals("$what opens MainActivity", com.karga.android.MainActivity::class.java.name, shadow.savedIntent.component?.className)
        return shadow.savedIntent
    }

    @Test
    fun `no two notices share a tap - each has a request code of its own`() = runTest {
        val one = Wire(app, this, bots = null, cronStoredId = "bot-chat")
        one.reply("s1", 17)
        one.request("srq-a", "approval", """{"session_id":"s1","request_id":"r","command":"ls","description":"list","choices":["once","deny"]}""")
        one.request("srq-q", "clarify", """{"session_id":"s1","questions":[{"qid":"q","question":"Which?","choices":["a","b"]}]}""")
        one.coordinator.postCronDelivery(CronDeliveryNotice(key = "cron:bot-chat:41"))
        one.coordinator.postWakeMessage("chat-7")
        one.coordinator.postWakeMessage("chat-8")
        Wire(app, this, bots = ops()).coordinator.postWakeMessage("chat-9", bot = "ops")
        WakeNotifier.postGeneric(app)
        TestWakeNotifier.post(app)
        runCurrent()

        val notices = posted()
        assertEquals("every way of posting put one notice up", 9, notices.size)
        val codes = notices.map { shadowOf(it.contentIntent).requestCode }
        assertEquals(
            "every notice has a request code of its own:\n" + notices.mapIndexed { i, n -> "${codes[i]} — ${title(n)}" }.joinToString("\n"),
            codes.size,
            codes.toSet().size,
        )
        notices.forEach { n ->
            // the generic notice has no action; every other one's is its own tap
            n.actions?.let { assertEquals("a notice's action is its own tap", n.contentIntent, it.single().actionIntent) }
        }
    }

    @Test
    fun `every notice's tap carries the stored chat it announces, and the bot when it names one`() = runTest {
        val one = Wire(app, this, bots = null, cronStoredId = "bot-chat")
        // a reply heard on the live socket: its session is the stored chat
        one.reply("s-plain", 5)
        // a scheduled job's result: the Bot Chat, the default bot's
        one.coordinator.postCronDelivery(CronDeliveryNotice(key = "cron:bot-chat:41"))
        runCurrent()
        val reply = opensTheApp(postedTitled("Reply ready").contentIntent, "the reply's tap")
        assertEquals("the chat the reply ended in", "s-plain", reply.getStringExtra(EXTRA_OPEN_STORED_ID))
        assertNull("a server with one bot names none", reply.getStringExtra(EXTRA_OPEN_BOT))
        val job = opensTheApp(postedTitled("Scheduled job finished").contentIntent, "the job's tap")
        assertEquals("the Bot Chat's own id", "bot-chat", job.getStringExtra(EXTRA_OPEN_STORED_ID))
        assertNull("the Bot Chat is the default bot's: no bot is named", job.getStringExtra(EXTRA_OPEN_BOT))

        // a request in a bot: its session is the runtime id; the tap carries the stored chat the port maps it to
        val several = Wire(app, this, bots = ops())
        several.request("srq-a", "approval", """{"session_id":"s-rt","request_id":"r","command":"ls","description":"list","choices":["once","deny"]}""")
        several.request("srq-q", "clarify", """{"session_id":"s-rt","questions":[{"qid":"q","question":"Which?","choices":["a","b"]}]}""")
        runCurrent()
        val approval = postedTitled("Approval needed")
        val question = postedTitled("ops has a question")
        for (n in listOf(approval, question)) {
            val open = opensTheApp(n.contentIntent, "the request's tap")
            assertEquals("the stored chat, never the runtime id", "s-stored", open.getStringExtra(EXTRA_OPEN_STORED_ID))
            assertEquals("ops", open.getStringExtra(EXTRA_OPEN_BOT))
        }
    }

    @Test
    fun `a notice that announces no chat opens the app alone`() {
        WakeNotifier.postGeneric(app)
        TestWakeNotifier.post(app)
        // a scheduled job's notice before the Bot Chat is bound knows no chat either
        NotificationCoordinator(app, MutableStateFlow(null), ForegroundTracker(), scope = kotlinx.coroutines.MainScope()).postCronDelivery(CronDeliveryNotice(key = "cron:unbound:1"))
        for (n in posted()) {
            val open = opensTheApp(n.contentIntent, "the notice's tap")
            assertNull(open.getStringExtra(EXTRA_OPEN_STORED_ID))
            assertNull(open.getStringExtra(EXTRA_OPEN_BOT))
        }
    }

    @Test
    fun `two notices of one kind keep their own chats - the second tapped opens the second`() {
        val coordinator = NotificationCoordinator(app, MutableStateFlow(null), ForegroundTracker(), scope = kotlinx.coroutines.MainScope())
        coordinator.postWakeMessage("chat-1")
        coordinator.postWakeMessage("chat-2")
        val opens = posted().map { shadowOf(it.contentIntent).savedIntent.getStringExtra(EXTRA_OPEN_STORED_ID) }
        assertEquals(setOf("chat-1", "chat-2"), opens.toSet())
    }
}
