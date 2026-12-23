package com.karga.android.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.karga.android.MainActivity
import com.karga.android.R
import com.karga.android.contract.generated.SessionListRow
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.CronChannelPolicy
import com.karga.android.net.CronDelivery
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BL-13 (F42; D3, A9): every notice the app posts is private on the lock screen, whatever path made it — with one
 * bot or several, a request or a reply, a scheduled job, a wake, the test notice. Each one carries A9's public
 * version and Karga's own small icon, and nothing in it answers: every action opens the app. None of them shows the
 * text or the title of a chat, or a job's name or result.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NoticePrivacyTest {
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

        /** A server request, as the socket carries it. */
        fun request(srqId: String, method: String, params: String) {
            transport.frame(TestFrames.srqFrame(srqId, method, params))
        }
    }

    private fun posted(key: String): Notification =
        requireNotNull(shadowOf(manager).getNotification(NotificationPolicy.notificationId(key))) { "nothing was posted for $key" }

    private fun text(n: Notification, key: String): String? = n.extras.getCharSequence(key)?.toString()

    /** A value no notice may carry: it sits in every input that could leak a conversation (reply, title, job, result). */
    private val MARK = "ZXQ7marker9"

    /** Everything a notice can show or carry: the ticker, action titles, group and shortcut, and the extras walked to the bottom. */
    private fun carried(n: Notification?): List<String> {
        if (n == null) return emptyList()
        val out = mutableListOf<String>()
        n.tickerText?.let { out += it.toString() }
        n.actions?.forEach { out += it.title.toString() }
        out += n.group.orEmpty()
        out += n.shortcutId.orEmpty()
        walk(n.extras, out)
        return out
    }

    private fun walk(bundle: Bundle, out: MutableList<String>) {
        for (key in bundle.keySet()) {
            bundle.get(key)?.let { carry(it, out) }
        }
    }

    /**
     * A text, a bundle, an array or list of them, or another parcel (a MessagingStyle message, its person): its texts
     * and bundles, read by reflection, since the SDK keeps some of those accessors hidden.
     */
    private fun carry(v: Any, out: MutableList<String>, depth: Int = 0) {
        when (v) {
            is CharSequence -> out += v.toString()
            is Bundle -> walk(v, out)
            is Array<*> -> v.filterNotNull().forEach { carry(it, out, depth + 1) }
            is List<*> -> v.filterNotNull().forEach { carry(it, out, depth + 1) }
            else -> if (depth < 4) {
                v.javaClass.declaredFields
                    .filter { CharSequence::class.java.isAssignableFrom(it.type) || it.type == Bundle::class.java || it.type == Person::class.java }
                    .mapNotNull { field -> runCatching { field.isAccessible = true; field.get(v) }.getOrNull() }
                    .forEach { carry(it, out, depth + 1) }
            }
        }
    }

    /** The small icon's resource id (since SDK 37 [Notification.getSmallIcon] is an Icon, no longer an int field). */
    private fun smallIcon(n: Notification): Int? = n.smallIcon?.takeIf { it.type == Icon.TYPE_RESOURCE }?.resId

    private fun opensTheApp(intent: PendingIntent?, what: String) {
        val shadow = shadowOf(intent)
        assertTrue("$what opens the app", shadow.isActivityIntent)
        assertFalse("$what is no broadcast: nothing is answered from the shade", shadow.isBroadcastIntent)
        assertEquals("$what opens MainActivity", MainActivity::class.java.name, shadow.savedIntent.component?.className)
    }

    /** What every notice is, whatever made it: private, with A9's public version, the crow, and no action that answers. */
    private fun assertPrivate(key: String): Notification {
        val notice = posted(key)
        assertEquals("$key is private on the lock screen", Notification.VISIBILITY_PRIVATE, notice.visibility)
        assertEquals(
            "$key's channel shows nothing on the lock screen",
            Notification.VISIBILITY_PRIVATE,
            manager.getNotificationChannel(notice.channelId).lockscreenVisibility,
        )
        assertEquals("$key wears Karga's own small icon", R.drawable.karga_notice, smallIcon(notice))
        opensTheApp(notice.contentIntent, "$key's tap")
        notice.actions?.forEach { opensTheApp(it.actionIntent, "$key's action \"${it.title}\"") }

        val public = requireNotNull(notice.publicVersion) { "$key has no public version for the lock screen" }
        assertEquals("$key public title", "Karga", text(public, Notification.EXTRA_TITLE))
        assertEquals("$key public text", "New activity — open Karga", text(public, Notification.EXTRA_TEXT))
        assertEquals("$key public icon", R.drawable.karga_notice, smallIcon(public))
        assertEquals("$key has exactly one public action", listOf("Open"), public.actions?.map { it.title })
        assertEquals("the public action is the notice's own tap", notice.contentIntent, public.actions!!.single().actionIntent)
        assertEquals("the public version opens the app too", notice.contentIntent, public.contentIntent)
        return notice
    }

    @Test
    fun `an approval with no bot reads Approval needed and Review, and carries nothing of the command`() = runTest {
        val wire = Wire(app, this, bots = null)
        wire.request("srq-approval01", "approval", """{"session_id":"s1","request_id":"r","command":"rm -rf ZXQ7vaultmark","description":"clean ZXQ7vaultmark","choices":["once","deny"]}""")
        runCurrent()
        val notice = assertPrivate("srq:srq-approval01")
        assertEquals("Approval needed", text(notice, Notification.EXTRA_TITLE))
        assertEquals("Hermes is waiting for your answer.", text(notice, Notification.EXTRA_TEXT))
        assertEquals(NotificationChannels.APPROVALS, notice.channelId)
        assertEquals(listOf("Review"), notice.actions?.map { it.title })
        assertEquals("the action is the notice's own tap", notice.contentIntent, notice.actions!!.single().actionIntent)
        assertFalse(
            "the command is in no field of the notice",
            notice.extras.keySet().any { text(notice, it)?.contains("ZXQ7vaultmark") == true },
        )
    }

    @Test
    fun `a question with no bot reads Hermes has a question and Answer`() = runTest {
        val wire = Wire(app, this, bots = null)
        wire.request("srq-question1", "clarify", """{"session_id":"s1","questions":[{"qid":"q1","question":"the password of ZXQ7vaultmark?","choices":["postgres","sqlite"],"multi_select":false}]}""")
        runCurrent()
        val notice = assertPrivate("srq:srq-question1")
        assertEquals("Hermes has a question", text(notice, Notification.EXTRA_TITLE))
        assertEquals("Open Karga to answer it.", text(notice, Notification.EXTRA_TEXT))
        assertEquals(NotificationChannels.APPROVALS, notice.channelId)
        assertEquals(listOf("Answer"), notice.actions?.map { it.title })
        assertEquals(notice.contentIntent, notice.actions!!.single().actionIntent)
        assertFalse(
            "the question is in no field of the notice",
            notice.extras.keySet().any { text(notice, it)?.contains("ZXQ7vaultmark") == true },
        )
    }

    @Test
    fun `a password request with no bot reads as a question`() = runTest {
        val wire = Wire(app, this, bots = null)
        wire.request("srq-sudo000001", "sudo", """{"session_id":"s1","command":"systemctl restart ZXQ7vaultmark"}""")
        runCurrent()
        val notice = assertPrivate("srq:srq-sudo000001")
        assertEquals("Hermes has a question", text(notice, Notification.EXTRA_TITLE))
        assertEquals("Open Karga to answer it.", text(notice, Notification.EXTRA_TEXT))
        assertEquals(listOf("Answer"), notice.actions?.map { it.title })
    }

    @Test
    fun `an approval in a bot names the bot, still without the command`() = runTest {
        val wire = Wire(app, this, bots = botsNamed("ops"))
        wire.request("srq-approval02", "approval", """{"session_id":"s1","request_id":"r","command":"rm -rf ZXQ7vaultmark","description":"clean","choices":["once","deny"]}""")
        runCurrent()
        val notice = assertPrivate("srq:srq-approval02")
        assertEquals("Approval needed", text(notice, Notification.EXTRA_TITLE))
        assertEquals("ops is waiting for your answer.", text(notice, Notification.EXTRA_TEXT))
        assertEquals("ops", text(notice, Notification.EXTRA_SUB_TEXT))
        assertEquals(NotificationChannels.botChannelId("ops"), notice.channelId)
        assertEquals(listOf("Review"), notice.actions?.map { it.title })
        assertFalse(
            "the command is in no field of the notice",
            notice.extras.keySet().any { text(notice, it)?.contains("ZXQ7vaultmark") == true },
        )
    }

    @Test
    fun `a reply with no bot reads Reply ready, Open, and carries nothing of its text`() = runTest {
        val wire = Wire(app, this, bots = null)
        // A real message.complete: its status is TurnStatus, and the coordinator drops a payload it cannot decode.
        wire.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s1","seq":17,"payload":{"text":"The build is green","status":"complete"}}}""",
        )
        runCurrent()
        val notice = assertPrivate(NotificationPolicy.CONVERSATION_KEY)
        assertEquals("Reply ready", text(notice, Notification.EXTRA_TITLE))
        assertEquals("Hermes has finished.", text(notice, Notification.EXTRA_TEXT))
        assertEquals(NotificationChannels.MESSAGES, notice.channelId)
        assertEquals(listOf("Open"), notice.actions?.map { it.title })
        assertEquals("the action is the notice's own tap", notice.contentIntent, notice.actions!!.single().actionIntent)
        assertFalse("no style stacks the conversation's texts", notice.extras.containsKey(Notification.EXTRA_TEMPLATE))
        assertFalse("the reply's text is in nothing the notice carries", carried(notice).any { it.contains("build is green") })
    }

    @Test
    fun `a scheduled job's notice is private too, and says only that a job finished`() = runTest {
        val wire = Wire(app, this, bots = null, cronStoredId = "bot-chat")
        wire.coordinator.postCronDelivery(CronDeliveryNotice(key = "cron:bot-chat:41"))
        val notice = assertPrivate("cron:bot-chat:41")
        assertEquals("Scheduled job finished", text(notice, Notification.EXTRA_TITLE))
        assertEquals("Open Karga to read the result.", text(notice, Notification.EXTRA_TEXT))
        assertEquals(NotificationChannels.CRON, notice.channelId)
        assertEquals(listOf("Open"), notice.actions?.map { it.title })
        assertEquals("the action is the notice's own tap", notice.contentIntent, notice.actions!!.single().actionIntent)
        assertEquals("its tap opens the Bot Chat", "bot-chat", shadowOf(notice.contentIntent).savedIntent.getStringExtra(EXTRA_OPEN_STORED_ID))
    }

    @Test
    fun `a wake's reply is private with no bot and with one`() = runTest {
        val wire = Wire(app, this, bots = botsNamed("ops"))
        wire.coordinator.postWakeMessage("chat-7")
        val plain = assertPrivate("wake:chat-7")
        assertEquals("Reply ready", text(plain, Notification.EXTRA_TITLE))
        assertEquals("Hermes has finished.", text(plain, Notification.EXTRA_TEXT))
        assertEquals(listOf("Open"), plain.actions?.map { it.title })
        assertEquals(NotificationChannels.MESSAGES, plain.channelId)
        assertEquals("its tap opens that chat", "chat-7", shadowOf(plain.contentIntent).savedIntent.getStringExtra(EXTRA_OPEN_STORED_ID))

        wire.coordinator.postWakeMessage("chat-8", bot = "ops")
        val ops = assertPrivate("wake:chat-8")
        assertEquals("Reply ready", text(ops, Notification.EXTRA_TITLE))
        assertEquals("ops has finished.", text(ops, Notification.EXTRA_TEXT))
        assertEquals(listOf("Open"), ops.actions?.map { it.title })
        assertEquals(NotificationChannels.botChannelId("ops"), ops.channelId)
    }

    @Test
    fun `the generic wake notice and the test notice are private, with their own copy`() {
        WakeNotifier.postGeneric(app)
        val generic = assertPrivate(WakeNotifier.GENERIC_KEY)
        assertEquals("Karga", text(generic, Notification.EXTRA_TITLE))
        assertEquals("New activity — open Karga", text(generic, Notification.EXTRA_TEXT))
        assertEquals(NotificationChannels.MESSAGES, generic.channelId)

        TestWakeNotifier.post(app)
        val test = assertPrivate(TestWakeNotifier.KEY)
        assertEquals("Karga test notification", text(test, Notification.EXTRA_TITLE))
        assertEquals("Notifications are working on this phone.", text(test, Notification.EXTRA_TEXT))
        assertEquals(listOf("Open"), test.actions?.map { it.title })
    }

    @Test
    fun `no notice shows chat text - a marker in every input reaches nothing a notice carries`() = runTest {
        val oneBot = Wire(app, this, bots = null)
        // requests of each kind: the marker in the command, the question, the prompt, the hint, the site, the name
        oneBot.request("srq-a1", "approval", """{"session_id":"s1","request_id":"r","command":"rm -rf $MARK","description":"d","choices":["once","deny"]}""")
        oneBot.request("srq-c1", "clarify", """{"session_id":"s1","questions":[{"qid":"q","question":"the password of $MARK?","choices":["a","b"]}]}""")
        oneBot.request("srq-s1", "secret", """{"session_id":"s1","env_var":"K","prompt":"the key of $MARK"}""")
        oneBot.request("srq-u1", "sudo", """{"session_id":"s1","command":"systemctl restart $MARK"}""")
        oneBot.request("srq-v1", "vault.code", """{"session_id":"s1","hint":"code for $MARK","site":"example.test"}""")
        oneBot.request("srq-v2", "vault.unlock_prompt", """{"session_id":"s1","backend":"b","display_name":"vault $MARK"}""")
        oneBot.request("srq-v3", "vault.save_login", """{"session_id":"s1","origin":"https://example.test","site":"https://$MARK.example.test"}""")
        // a reply: the chat's title and the reply's text carry the marker, as the socket carries them
        oneBot.transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"session.title","session_id":"s-r","payload":{"title":"Chat $MARK"}}}""")
        oneBot.transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s-r","seq":5,"payload":{"text":"The result is $MARK","status":"complete"}}}""")
        runCurrent()
        // a wake's reply, with no bot and with one: the chat's title and preview carry the marker, as the digest reads them
        val rows = listOf(
            SessionListRow(id = "chat-w1", title = "Chat $MARK", preview = "The result is $MARK", messageCount = 4, source = "karga", startedAt = 2.0),
            SessionListRow(id = "chat-w2", title = "Chat $MARK", preview = "The result is $MARK", messageCount = 4, source = "karga", startedAt = 1.0),
        )
        val news = WakeDigest.changed(marks = mapOf("chat-w1" to 2L, "chat-w2" to 2L), rows = rows).news
        assertEquals("the digest reports a chat by its id only", setOf("chat-w1", "chat-w2"), news.map { it.storedId }.toSet())
        oneBot.coordinator.postWakeMessage("chat-w1")
        Wire(app, this, bots = botsNamed("ops")).coordinator.postWakeMessage("chat-w2", bot = "ops")
        // a scheduled job: the job's name and result carry the marker, as the delivery carries them
        val delivery = CronDelivery(id = "1", label = "job $MARK", preview = "Result $MARK", text = "Result $MARK", atMs = 0L)
        val routed = CronChannelPolicy.routeDelivery(viewingCronChannel = false, appInForeground = false, delivery = delivery, storedId = "bot-chat")
        val notice = (routed as CronChannelPolicy.DeliveryRouting.StoreAndNotify).notice
        assertEquals("the routing hands the notice its key and nothing else", "cron:bot-chat:1", notice.key)
        oneBot.coordinator.postCronDelivery(notice)
        WakeNotifier.postGeneric(app)
        TestWakeNotifier.post(app)

        val posted = shadowOf(manager).allNotifications
        assertEquals("every way of posting put one notice up", 13, posted.size)
        val leaks = posted.flatMap { n ->
            val mine = carried(n).map { "notice: \"$it\"" }
            val public = carried(n.publicVersion).map { "public version: \"$it\"" }
            (mine + public).filter { it.contains(MARK) }
        }
        assertTrue("the marker reached a notice:\n" + leaks.joinToString("\n"), leaks.isEmpty())
    }

    @Test
    fun `a request withdrawn takes its notice down`() = runTest {
        val wire = Wire(app, this, bots = null)
        wire.request("srq-approval03", "approval", """{"session_id":"s1","request_id":"r","command":"ls","description":"list","choices":["once","deny"]}""")
        runCurrent()
        assertPrivate("srq:srq-approval03")
        wire.transport.frame(TestFrames.requestCancel("srq-approval03"))
        runCurrent()
        assertNull(
            "withdrawn: the notice is gone",
            shadowOf(manager).getNotification(NotificationPolicy.notificationId("srq:srq-approval03")),
        )
    }

    @Test
    fun `the old message and approval channels are deleted at startup, and the new ones are private`() {
        manager.createNotificationChannel(NotificationChannel("messages_v2", "Messages", NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(NotificationChannel("approvals", "Approvals", NotificationManager.IMPORTANCE_HIGH))
        NotificationChannels.createAll(app)
        assertNull(manager.getNotificationChannel("messages_v2"))
        assertNull(manager.getNotificationChannel("approvals"))
        assertTrue(shadowOf(manager).isChannelDeleted("messages_v2"))
        assertTrue(shadowOf(manager).isChannelDeleted("approvals"))
        assertEquals(Notification.VISIBILITY_PRIVATE, manager.getNotificationChannel(NotificationChannels.MESSAGES)!!.lockscreenVisibility)
        assertEquals(Notification.VISIBILITY_PRIVATE, manager.getNotificationChannel(NotificationChannels.APPROVALS)!!.lockscreenVisibility)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NotificationChannels.MESSAGES)!!.importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NotificationChannels.APPROVALS)!!.importance)
    }

    @Test
    fun `the manifest lists no receiver that answers from the shade`() {
        assertThrows(PackageManager.NameNotFoundException::class.java) {
            app.packageManager.getReceiverInfo(ComponentName(app, "com.karga.android.notify.SrqActionReceiver"), 0)
        }
    }

    private fun botsNamed(name: String): BotNotices = object : BotNotices {
        override fun botFor(sessionId: String?): String? = name
        override fun isMuted(bot: String): Boolean = false
    }
}
