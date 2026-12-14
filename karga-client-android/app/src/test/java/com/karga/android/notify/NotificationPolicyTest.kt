package com.karga.android.notify

import com.karga.android.contract.generated.ClarifyRequestParams
import com.karga.android.contract.generated.SecretRequestParams
import com.karga.android.net.AgentPrompt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
            sessionId = "s1", seq = 1, title = "t", text = "hello",
            foreground = tracker.isForeground,
        )
        assertEquals(NotifDecision.Suppress, decisionWhileForeground)

        tracker.onActivityStopped()
        val decisionAfterStop = NotificationPolicy.onReplyComplete(
            sessionId = "s1", seq = 1, title = "t", text = "hello",
            foreground = tracker.isForeground,
        )
        assertTrue(decisionAfterStop is NotifDecision.Post)
    }

    // ── reply completions ───────────────────────────────────────────────

    @Test
    fun `completed replies post on messages with title and preview`() {
        val decision = NotificationPolicy.onReplyComplete(
            sessionId = "s1", seq = 17, title = "deploy notes", text = "the build is green",
            foreground = false,
        )
        val post = decision as NotifDecision.Post
        assertEquals(NotifChannel.MESSAGES, post.request.channel)
        assertEquals("msg:s1:17", post.request.key)
        assertEquals("the sender is the agent, not the session title", "Karga", post.request.title)
        assertEquals("the build is green", post.request.preview)
        assertEquals(null, post.request.srqId)
        assertFalse(post.request.approvalActions)
    }

    @Test
    fun `blank title falls back and replays dedup by key`() {
        val first = NotificationPolicy.onReplyComplete("s1", 5, "", "text", foreground = false)
        assertEquals("Karga", (first as NotifDecision.Post).request.title)

        val posted = setOf(first.request.key)
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 5, "", "text", false, posted))
        // different seq → different key → posts
        assertTrue(NotificationPolicy.onReplyComplete("s1", 6, "", "text", false, posted) is NotifDecision.Post)
    }

    @Test
    fun `replies without session or seq never notify`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete(null, 1, "t", "x", false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", null, "t", "x", false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onReplyComplete("s1", 1, "t", "x", foreground = true))
    }

    // ── server requests ─────────────────────────────────────────────────

    private fun approvalPrompt(srqId: String = "srq-abc") = AgentPrompt.decode(
        srqId, "approval",
        Json.parseToJsonElement(
            """{"session_id":"s1","request_id":"r","command":"rm -rf /tmp/x","description":"cleanup","choices":["once","deny"]}""",
        ).jsonObject,
    )

    private fun clarifyPrompt(srqId: String = "srq-cla") = AgentPrompt.decode(
        srqId, "clarify",
        Json.parseToJsonElement(
            """{"session_id":"s1","questions":[{"qid":"q1","question":"which DB?","choices":["postgres","sqlite"],"multi_select":false}]}""",
        ).jsonObject,
    )

    private fun secretPrompt(srqId: String = "srq-sec") = AgentPrompt.decode(
        srqId, "secret",
        Json.parseToJsonElement(
            """{"session_id":"s1","env_var":"API_KEY","prompt":"api key for deploy"}""",
        ).jsonObject,
    )

    @Test
    fun `approvals post on the approvals channel with direct actions`() {
        val decision = NotificationPolicy.onServerRequest(approvalPrompt(), foreground = false)
        val post = decision as NotifDecision.Post
        assertEquals(NotifChannel.APPROVALS, post.request.channel)
        assertEquals("srq:srq-abc", post.request.key)
        assertEquals("APPROVAL", post.request.title)
        assertEquals("rm -rf /tmp/x", post.request.preview)
        assertEquals("srq-abc", post.request.srqId)
        assertTrue(post.request.approvalActions)
    }

    @Test
    fun `clarify and masked inputs post without direct actions`() {
        val clarify = NotificationPolicy.onServerRequest(clarifyPrompt(), false) as NotifDecision.Post
        assertEquals("CLARIFY", clarify.request.title)
        assertEquals("which DB?", clarify.request.preview)
        assertFalse(clarify.request.approvalActions)

        val secret = NotificationPolicy.onServerRequest(secretPrompt(), false) as NotifDecision.Post
        assertEquals("SECRET", secret.request.title)
        assertFalse(secret.request.approvalActions)
    }

    @Test
    fun `server requests suppress in foreground and dedup on replay`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onServerRequest(approvalPrompt(), foreground = true))

        val first = NotificationPolicy.onServerRequest(approvalPrompt(), false) as NotifDecision.Post
        val posted = setOf(first.request.key)
        assertEquals(
            "reconnect replay of the same srq does not re-post",
            NotifDecision.Suppress,
            NotificationPolicy.onServerRequest(approvalPrompt(), false, posted),
        )
    }

    @Test
    fun `desktop bridges never notify`() {
        val generic = AgentPrompt.decode(
            "srq-term", "terminal.read",
            Json.parseToJsonElement("""{"session_id":"s1","n":5}""").jsonObject,
        )
        assertEquals(NotifDecision.Suppress, NotificationPolicy.onServerRequest(generic, foreground = false))
    }

    // ── cancel-on-answer / withdraw ─────────────────────────────────────

    @Test
    fun `answering or withdrawing cancels by srq key`() {
        assertEquals(NotifDecision.Cancel("srq:srq-abc"), NotificationPolicy.onServerRequestAnswered("srq-abc"))
        assertEquals(NotifDecision.Cancel("srq:srq-abc"), NotificationPolicy.onServerRequestCancelled("srq-abc"))
    }

    @Test
    fun `notification ids are stable per key and distinct across keys`() {
        val idA = NotificationPolicy.notificationId("msg:s1:1")
        assertEquals(idA, NotificationPolicy.notificationId("msg:s1:1"))
        assertNotEquals(idA, NotificationPolicy.notificationId("msg:s1:2"))
        assertNotEquals(idA, NotificationPolicy.notificationId("srq:srq-abc"))
    }

    // ── preview truncation ──────────────────────────────────────────────

    @Test
    fun `previews collapse newlines and truncate with ellipsis`() {
        assertEquals("line one line two", NotificationPolicy.previewOf("line one\nline two\n"))
        val long = "x".repeat(200)
        val preview = NotificationPolicy.previewOf(long)
        assertEquals(NotificationPolicy.PREVIEW_MAX, preview.length)
        assertTrue(preview.endsWith("…"))
        assertEquals("short", NotificationPolicy.previewOf("short"))
    }

    // ── typed-model sanity for the fixtures used above ──────────────────

    @Test
    fun `prompt fixtures decode to the expected types`() {
        assertTrue(approvalPrompt() is AgentPrompt.Approval)
        assertTrue(clarifyPrompt() is AgentPrompt.Clarify)
        assertTrue(secretPrompt() is AgentPrompt.Secret)
        // `params` is typed, so an `is` on it cannot fail; a decode that dropped a defaulted field could.
        assertEquals("rm -rf /tmp/x", (approvalPrompt() as AgentPrompt.Approval).params.command)
    }

    @Test
    fun `a preview is plain text - markdown stripped, one line, about 60 characters`() {
        assertEquals("Done: see the docs and run tests", NotificationPolicy.previewOf("## Done: see **the docs** and `run` [tests](https://x.dev)"))
        assertEquals("first second", NotificationPolicy.previewOf("- first\n- second"))
        assertEquals("fun main()", NotificationPolicy.previewOf("```kotlin\nfun main()\n```"))
        assertTrue(NotificationPolicy.previewOf("word ".repeat(40)).length <= NotificationPolicy.PREVIEW_MAX)
        assertEquals(60, NotificationPolicy.PREVIEW_MAX)
    }

    // ── F42: notices per bot (D3, D4, A9, A10) ───────────────────────────

    @Test
    fun `F42 an approval in a bot names the bot and never the command`() {
        val post = NotificationPolicy.botRequest(approvalPrompt(), "ops", foreground = false, muted = false) as NotifDecision.Post
        assertEquals("Approval needed", post.request.title)
        assertEquals("ops is waiting for your answer.", post.request.preview)
        assertEquals("Review", post.request.action)
        assertEquals("ops", post.request.bot)
        assertFalse(post.request.approvalActions) // nothing is approved from the shade
        assertFalse(post.request.preview.contains("rm -rf"))
    }

    @Test
    fun `A10 a question and a reply in a bot read as the frames say`() {
        val question = NotificationPolicy.botRequest(clarifyPrompt(), "ops", false, false) as NotifDecision.Post
        assertEquals("ops has a question", question.request.title)
        assertEquals("Open Karga to answer it.", question.request.preview)
        assertEquals("Answer", question.request.action)
        val reply = NotificationPolicy.botReply("dev", foreground = false, muted = false) as NotifDecision.Post
        assertEquals("Reply ready", reply.request.title)
        assertEquals("dev has finished.", reply.request.preview)
        assertEquals("Open", reply.request.action)
    }

    @Test
    fun `D4 a muted bot posts nothing, and nothing posts in the foreground`() {
        assertEquals(NotifDecision.Suppress, NotificationPolicy.botRequest(approvalPrompt(), "ops", false, muted = true))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.botReply("ops", foreground = true, muted = false))
        assertEquals(NotifDecision.Suppress, NotificationPolicy.botReply("ops", foreground = false, muted = true))
    }

    @Test
    fun `A9 the lock screen's public version is generic`() {
        assertEquals("Karga", NotificationPolicy.PUBLIC_TITLE)
        assertEquals("New activity — open Karga", NotificationPolicy.PUBLIC_TEXT)
        assertEquals("Open", NotificationPolicy.OPEN)
    }
}
