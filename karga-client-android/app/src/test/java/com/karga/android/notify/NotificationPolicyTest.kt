package com.karga.android.notify

import com.karga.android.contract.generated.ClarifyRequestParams
import com.karga.android.contract.generated.SecretRequestParams
import com.karga.android.net.AgentPrompt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Notification decision logic (A9), pure JVM: foreground state machine,
 * channel selection, suppression, dedup by stable key, cancel-on-answer,
 * preview truncation. Android service wiring is on-device (noted in
 * android/README.md).
 */
class NotificationPolicyTest {

    // ── foreground tracker state machine ────────────────────────────────

    @Test
    fun `tracker starts backgrounded and flips on start stop`() {
        val tracker = ForegroundTracker()
        assertFalse(tracker.isForeground)

        tracker.onActivityStarted()
        assertTrue(tracker.isForeground)

        tracker.onActivityStopped()
        assertFalse(tracker.isForeground)
        assertTrue("first backgrounding recorded", tracker.everBackgrounded)
    }

    @Test
    fun `paired extra stop does not underflow`() {
        val tracker = ForegroundTracker()
        tracker.onActivityStopped() // stray stop before any start
        assertFalse(tracker.isForeground)
        tracker.onActivityStarted()
        assertTrue(tracker.isForeground)
        tracker.onActivityStarted()
        tracker.onActivityStopped()
        tracker.onActivityStopped()
        assertFalse(tracker.isForeground)
    }

    @Test
    fun `foreground-gained listeners fire once per background-to-foreground transition`() {
        val tracker = ForegroundTracker()
        var fired = 0
        tracker.onForegroundGained { fired++ }

        tracker.onActivityStarted()
        assertEquals("background → foreground fires", 1, fired)

        tracker.onActivityStarted() // a second start while already foregrounded (multi-window)
        assertEquals("no re-fire while foregrounded", 1, fired)

        tracker.onActivityStopped()
        tracker.onActivityStopped() // fully backgrounded again (both windows gone)
        tracker.onActivityStarted()
        assertEquals("the NEXT transition fires again", 2, fired)
    }

    @Test
    fun `a throwing foreground-gained listener never breaks the tracker`() {
        val tracker = ForegroundTracker()
        var fired = 0
        tracker.onForegroundGained { error("listener crashed") }
        tracker.onForegroundGained { fired++ }

        tracker.onActivityStarted()
        assertTrue(tracker.isForeground)
        assertEquals("the healthy listener still ran", 1, fired)
    }

    @Test
    fun `decisions made after the stop see backgrounded`() {
        val tracker = ForegroundTracker()
        tracker.onActivityStarted()
        val decisionWhileForeground = NotificationPolicy.onReplyComplete(
            sessionId = "s1", seq = 1, hasReply = true,
            foreground = tracker.isForeground,
        )
        assertEquals(NotifDecision.Suppress, decisionWhileForeground)

        tracker.onActivityStopped()
        val decisionAfterStop = NotificationPolicy.onReplyComplete(
            sessionId = "s1", seq = 1, hasReply = true,
            foreground = tracker.isForeground,
        )
        assertTrue(decisionAfterStop is NotifDecision.Post)
    }

    // ── reply completions ───────────────────────────────────────────────

    @Test
    fun `a reply posts one notice for the conversation - Reply ready, Hermes has finished, Open`() {
        val decision = NotificationPolicy.onReplyComplete(sessionId = "s1", seq = 17, hasReply = true, foreground = false)
        val post = decision as NotifDecision.Post
        assertEquals(NotifChannel.MESSAGES, post.request.channel)
        assertEquals("msg:s1:17", post.request.key)
        assertEquals("Reply ready", post.request.title)
        assertEquals("Hermes has finished.", post.request.preview)
        assertEquals("Open", post.request.action)
        assertNull("a reply names no bot on a server with one", post.request.bot)
    }

    @Test
    fun `a replayed reply dedups by key`() {
        val first = NotificationPolicy.onReplyComplete("s1", 5, hasReply = true, foreground = false) as NotifDecision.Post

        val posted = setOf(first.request.key)
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 5, true, false, posted))
        // different seq → different key → posts
        assertTrue(NotificationPolicy.onReplyComplete("s1", 6, true, false, posted) is NotifDecision.Post)
    }

    @Test
    fun `replies without session, seq or text never notify`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete(null, 1, true, false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", null, true, false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 1, true, foreground = true))
        assertEquals("A17: an empty reply is no news", NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 1, hasReply = false, foreground = false))
    }

    // ── server requests ─────────────────────────────────────────────────

    /** A value no notice may carry: it sits in every fixture where the request says what it wants. */
    private val MARK = "ZXQ7vaultmark"

    private fun approvalPrompt(srqId: String = "srq-abc") = AgentPrompt.decode(
        srqId, "approval",
        Json.parseToJsonElement(
            """{"session_id":"s1","request_id":"r","command":"rm -rf /tmp/$MARK","description":"clean $MARK","choices":["once","deny"]}""",
        ).jsonObject,
    )

    private fun clarifyPrompt(srqId: String = "srq-cla") = AgentPrompt.decode(
        srqId, "clarify",
        Json.parseToJsonElement(
            """{"session_id":"s1","questions":[{"qid":"q1","question":"the password of $MARK?","choices":["postgres","sqlite"],"multi_select":false}]}""",
        ).jsonObject,
    )

    private fun secretPrompt(srqId: String = "srq-sec") = AgentPrompt.decode(
        srqId, "secret",
        Json.parseToJsonElement(
            """{"session_id":"s1","env_var":"API_KEY","prompt":"the key of $MARK"}""",
        ).jsonObject,
    )

    private fun sudoPrompt(srqId: String = "srq-sudo") = AgentPrompt.decode(
        srqId, "sudo",
        Json.parseToJsonElement("""{"session_id":"s1","command":"systemctl restart $MARK"}""").jsonObject,
    )

    private fun vaultCodePrompt(srqId: String = "srq-code") = AgentPrompt.decode(
        srqId, "vault.code",
        Json.parseToJsonElement("""{"session_id":"s1","hint":"the code for $MARK","site":"example.test"}""").jsonObject,
    )

    private fun vaultUnlockPrompt(srqId: String = "srq-unlock") = AgentPrompt.decode(
        srqId, "vault.unlock_prompt",
        Json.parseToJsonElement("""{"session_id":"s1","backend":"bitwarden","display_name":"the $MARK vault"}""").jsonObject,
    )

    private fun vaultSaveLoginPrompt(srqId: String = "srq-save") = AgentPrompt.decode(
        srqId, "vault.save_login",
        Json.parseToJsonElement("""{"session_id":"s1","origin":"https://example.test","site":"https://$MARK.example.test"}""").jsonObject,
    )

    /** Every request type that posts, by name, each carrying [MARK] where it says what it wants. */
    private fun requests(): List<Pair<String, AgentPrompt.Active>> = listOf(
        "approval" to approvalPrompt(),
        "clarify" to clarifyPrompt(),
        "secret" to secretPrompt(),
        "sudo" to sudoPrompt(),
        "vault code" to vaultCodePrompt(),
        "vault unlock" to vaultUnlockPrompt(),
        "vault save login" to vaultSaveLoginPrompt(),
    )

    /** The coordinator's decision for [prompt] from [bot] (null: a server with one bot, or bots not known yet). */
    private fun decide(prompt: AgentPrompt.Active, bot: String? = null, muted: Boolean = false, posted: Set<String> = emptySet()): NotifDecision =
        NotificationPolicy.onServerRequest(prompt, foreground = false, bot = bot, muted = muted, alreadyPostedKeys = posted)

    @Test
    fun `an approval posts on the approvals channel - Approval needed, Review, and never the command`() {
        val post = decide(approvalPrompt()) as NotifDecision.Post
        assertEquals(NotifChannel.APPROVALS, post.request.channel)
        assertEquals("srq:srq-abc", post.request.key)
        assertEquals("Approval needed", post.request.title)
        assertEquals("Hermes is waiting for your answer.", post.request.preview)
        assertEquals("Review", post.request.action)
        assertNull(post.request.bot)
        assertFalse(post.request.preview.contains("rm -rf"))
    }

    @Test
    fun `an approval in a bot keeps the title and the action and names the bot as the one who waits`() {
        val post = decide(approvalPrompt(), "ops") as NotifDecision.Post
        assertEquals(NotifChannel.APPROVALS, post.request.channel)
        assertEquals("srq:srq-abc", post.request.key)
        assertEquals("Approval needed", post.request.title)
        assertEquals("ops is waiting for your answer.", post.request.preview)
        assertEquals("Review", post.request.action)
        assertEquals("ops", post.request.bot)
        assertFalse(post.request.preview.contains("rm -rf"))
    }

    @Test
    fun `a question posts Hermes has a question and Answer - with a bot, the bot has the question`() {
        val plain = decide(clarifyPrompt()) as NotifDecision.Post
        assertEquals(NotifChannel.APPROVALS, plain.request.channel)
        assertEquals("srq:srq-cla", plain.request.key)
        assertEquals("Hermes has a question", plain.request.title)
        assertEquals("Open Karga to answer it.", plain.request.preview)
        assertEquals("Answer", plain.request.action)

        val ops = decide(clarifyPrompt(), "ops") as NotifDecision.Post
        assertEquals("ops has a question", ops.request.title)
        assertEquals("Open Karga to answer it.", ops.request.preview)
        assertEquals("Answer", ops.request.action)
        assertEquals("ops", ops.request.bot)
    }

    @Test
    fun `a password, a secret and every vault request read as questions, never as approvals`() {
        val questions = listOf(sudoPrompt(), secretPrompt(), vaultCodePrompt(), vaultUnlockPrompt(), vaultSaveLoginPrompt())
        for (prompt in questions) {
            val kind = AgentPrompt::class.simpleName + " " + prompt::class.simpleName
            val plain = decide(prompt) as NotifDecision.Post
            assertEquals(kind, "Hermes has a question", plain.request.title)
            assertEquals(kind, "Open Karga to answer it.", plain.request.preview)
            assertEquals(kind, "Answer", plain.request.action)
            assertEquals(kind, NotifChannel.APPROVALS, plain.request.channel)
            val ops = decide(prompt, "ops") as NotifDecision.Post
            assertEquals(kind, "ops has a question", ops.request.title)
            assertEquals(kind, "Open Karga to answer it.", ops.request.preview)
            assertEquals(kind, "Answer", ops.request.action)
        }
    }

    @Test
    fun `no request's notice carries its command, question, hint, site or value - with or without a bot`() {
        for ((kind, prompt) in requests()) {
            for (bot in listOf(null, "ops")) {
                val from = bot ?: "no bot"
                val post = decide(prompt, bot) as NotifDecision.Post
                val words = with(post.request) { listOf(title, preview, action.orEmpty(), bot.orEmpty()) }
                words.forEach { word ->
                    assertFalse("$kind ($from) leaks what it asks for: \"$word\"", word.contains(MARK))
                }
            }
        }
    }

    @Test
    fun `the request copy is DG6's, written once`() {
        val approval = decide(approvalPrompt()) as NotifDecision.Post
        assertEquals(KargaNotifications.APPROVAL.title, approval.request.title)
        assertEquals(KargaNotifications.APPROVAL.action, approval.request.action)
        val question = decide(clarifyPrompt()) as NotifDecision.Post
        assertEquals(KargaNotifications.QUESTION.title, question.request.title)
        assertEquals(KargaNotifications.QUESTION.action, question.request.action)
    }

    @Test
    fun `server requests suppress in foreground, when the bot is muted, and dedup on replay`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onServerRequest(approvalPrompt(), foreground = true))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onServerRequest(approvalPrompt(), foreground = true, bot = "ops"))
        assertEquals("D4: a muted bot posts nothing", NotifDecision.Suppress, decide(approvalPrompt(), "ops", muted = true))
        assertEquals(NotifDecision.Suppress, decide(clarifyPrompt(), "ops", muted = true))

        val first = decide(approvalPrompt()) as NotifDecision.Post
        val posted = setOf(first.request.key)
        assertEquals(
            "reconnect replay of the same srq does not re-post",
            NotifDecision.Suppress,
            decide(approvalPrompt(), posted = posted),
        )
        assertEquals("nor in a bot", NotifDecision.Suppress, decide(approvalPrompt(), "ops", posted = posted))
    }

    @Test
    fun `desktop bridges never notify, in a bot or without one`() {
        val generic = AgentPrompt.decode(
            "srq-term", "terminal.read",
            Json.parseToJsonElement("""{"session_id":"s1","n":5}""").jsonObject,
        )
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onServerRequest(generic, foreground = false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onServerRequest(generic, foreground = false, bot = "ops"))
    }

    // ── withdraw ───────────────────────────────────────────────────────

    @Test
    fun `a request withdrawn cancels its notice by srq key`() {
        assertEquals(NotifDecision.Cancel("srq:srq-abc"), NotificationPolicy.onServerRequestCancelled("srq-abc"))
    }

    @Test
    fun `notification ids are stable per key and distinct across keys`() {
        val idA = NotificationPolicy.notificationId("msg:s1:1")
        assertEquals(idA, NotificationPolicy.notificationId("msg:s1:1"))
        assertNotEquals(idA, NotificationPolicy.notificationId("msg:s1:2"))
        assertNotEquals(idA, NotificationPolicy.notificationId("srq:srq-abc"))
    }

    // ── typed-model sanity for the fixtures used above ──────────────────

    @Test
    fun `prompt fixtures decode to the expected types`() {
        assertTrue(approvalPrompt() is AgentPrompt.Approval)
        assertTrue(clarifyPrompt() is AgentPrompt.Clarify)
        assertTrue(secretPrompt() is AgentPrompt.Secret)
        assertTrue(sudoPrompt() is AgentPrompt.Sudo)
        assertTrue(vaultCodePrompt() is AgentPrompt.VaultCode)
        assertTrue(vaultUnlockPrompt() is AgentPrompt.VaultUnlock)
        assertTrue(vaultSaveLoginPrompt() is AgentPrompt.VaultSaveLogin)
        assertTrue("the sudo fixture carries its command", (sudoPrompt() as AgentPrompt.Sudo).params.command.contains(MARK))
        assertTrue("the vault unlock fixture carries its name", (vaultUnlockPrompt() as AgentPrompt.VaultUnlock).params.displayName.contains(MARK))
        assertTrue("the save-login fixture carries its site", (vaultSaveLoginPrompt() as AgentPrompt.VaultSaveLogin).params.site.contains(MARK))
        assertTrue("the code fixture carries its hint", (vaultCodePrompt() as AgentPrompt.VaultCode).params.hint!!.contains(MARK))
        // `params` is typed, so an `is` on it cannot fail; a decode that dropped a defaulted field could.
        assertEquals("rm -rf /tmp/$MARK", (approvalPrompt() as AgentPrompt.Approval).params.command)
    }

    // ── F42: notices per bot (D3, D4, A9, A10) ───────────────────────────

    @Test
    fun `F42 a request in a bot names the bot and never the command`() {
        val approval = decide(approvalPrompt(), "ops") as NotifDecision.Post
        assertEquals("ops", approval.request.bot)
        assertFalse(approval.request.preview.contains("rm -rf"))
        val question = decide(secretPrompt(), "ops") as NotifDecision.Post
        assertEquals("ops has a question", question.request.title)
        assertEquals("Open Karga to answer it.", question.request.preview)
        assertEquals("Answer", question.request.action)
    }

    @Test
    fun `A10 a reply in a bot reads as the frames say`() {
        val reply = NotificationPolicy.botReply("dev", foreground = false, muted = false) as NotifDecision.Post
        assertEquals("reply:dev", reply.request.key)
        assertEquals(NotifChannel.MESSAGES, reply.request.channel)
        assertEquals("Reply ready", reply.request.title)
        assertEquals("dev has finished.", reply.request.preview)
        assertEquals("Open", reply.request.action)
        assertEquals("dev", reply.request.bot)
    }

    @Test
    fun `A10 a reply says the same with one bot and with several - only who finished changes`() {
        val one = (NotificationPolicy.onReplyComplete("s1", 1, hasReply = true, foreground = false) as NotifDecision.Post).request
        val several = (NotificationPolicy.botReply("dev", foreground = false, muted = false) as NotifDecision.Post).request
        val wake = NotificationPolicy.wakeMessage("chat-7")
        for (request in listOf(one, several, wake)) {
            assertEquals(KargaNotifications.REPLY.title, request.title)
            assertEquals(KargaNotifications.REPLY.action, request.action)
            assertEquals(NotifChannel.MESSAGES, request.channel)
        }
        assertEquals("Hermes has finished.", one.preview)
        assertEquals("dev has finished.", several.preview)
        assertEquals("Hermes has finished.", wake.preview)
    }

    @Test
    fun `D4 nothing of a bot posts in the foreground or when it is muted`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.botReply("ops", foreground = true, muted = false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.botReply("ops", foreground = false, muted = true))
    }

    @Test
    fun `A9 the lock screen's public version is generic`() {
        assertEquals("Karga", NotificationPolicy.PUBLIC_TITLE)
        assertEquals("New activity — open Karga", NotificationPolicy.PUBLIC_TEXT)
        assertEquals("Open", NotificationPolicy.OPEN)
    }

    // ── BL-13: a wake's notices are the policy's too ─────────────────────

    @Test
    fun `a wake's reply for one chat is any reply's notice, keyed by the chat`() {
        val wake = NotificationPolicy.wakeMessage(storedId = "chat-7")
        assertEquals("wake:chat-7", wake.key)
        assertEquals(NotificationPolicy.wakeKey("chat-7"), wake.key)
        assertEquals(NotifChannel.MESSAGES, wake.channel)
        assertEquals("Reply ready", wake.title)
        assertEquals("Hermes has finished.", wake.preview)
        assertEquals("Open", wake.action)
        assertEquals("chat-7", wake.storedId)
        assertNull(wake.bot)
    }


    @Test
    fun `the generic wake notice is A9's text, made by the policy`() {
        val generic = NotificationPolicy.wakeGeneric()
        assertEquals("wake-generic", generic.key)
        assertEquals(WakeNotifier.GENERIC_KEY, generic.key)
        assertEquals(NotifChannel.MESSAGES, generic.channel)
        assertEquals(NotificationPolicy.PUBLIC_TITLE, generic.title)
        assertEquals(NotificationPolicy.PUBLIC_TEXT, generic.preview)
    }
}
