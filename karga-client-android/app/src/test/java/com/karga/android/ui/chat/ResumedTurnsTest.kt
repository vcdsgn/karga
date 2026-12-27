package com.karga.android.ui.chat

import com.karga.android.contract.generated.InflightTurn
import com.karga.android.contract.generated.QueuedPrompt
import com.karga.android.contract.generated.SessionLiveInfo
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.contract.generated.TranscriptMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The resumed transcript with its in-flight part (M2.0): the running turn is shown as running, the queued one waits. */
class ResumedTurnsTest {

    private fun row(role: String, text: String) = TranscriptMessage(role = role, text = text)

    private fun resumed(vararg messages: TranscriptMessage, inflight: InflightTurn? = null, queued: QueuedPrompt? = null, running: Boolean = inflight != null) =
        SessionResumeResult(
            sessionId = "rt", info = SessionLiveInfo(), messageCount = messages.size.toLong(), messages = messages.toList(),
            inflight = inflight, queued = queued, running = running,
        )

    @Test
    fun `nothing runs - the transcript as it is`() {
        val turns = resumedTurns(resumed(row("user", "Hi"), row("assistant", "Hello")), "t1")
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), turns)
    }

    @Test
    fun `the running turn keeps its row and takes the text so far, known by its id`() {
        val turns = resumedTurns(
            resumed(row("user", "Hi"), row("assistant", "Hello"), row("user", "Check the backup"), inflight = InflightTurn(user = "Check the backup", assistant = "Look")),
            "t2",
        )
        assertEquals(
            listOf(
                TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete),
                TypedChatTurn("Check the backup", "Look", TypedChatTurn.Status.Sending, turnId = "t2"),
            ),
            turns,
        )
    }

    @Test
    fun `a running turn whose row the server did not file yet is appended`() {
        val turns = resumedTurns(
            resumed(row("user", "Hi"), row("assistant", "Hello"), inflight = InflightTurn(user = "From the Mac", assistant = "")),
            "t3",
        )
        assertEquals(listOf("Hi", "From the Mac"), turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, turns.last().status)
        assertEquals("t3", turns.last().turnId)
    }

    @Test
    fun `the queued prompt waits behind the running turn`() {
        val turns = resumedTurns(
            resumed(
                row("user", "Hi"), row("assistant", "Hello"), row("user", "From the Mac"), row("user", "Phone prompt"),
                inflight = InflightTurn(user = "From the Mac", assistant = "Working"), queued = QueuedPrompt(user = "Phone prompt"),
            ),
            "t4",
        )
        assertEquals(listOf("Hi", "From the Mac", "Phone prompt"), turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, turns[2].status)
        assertEquals("t4", turns[1].turnId)
        assertEquals(TypedChatTurn.Status.Sending, turns[2].status)
        assertEquals("the queue has no turn yet", null, turns[2].turnId)
    }

    @Test
    fun `a queued prompt without a row is a waiting turn of its own`() {
        val turns = resumedTurns(
            resumed(row("user", "From the Mac"), inflight = InflightTurn(user = "From the Mac", assistant = "Working"), queued = QueuedPrompt(user = "Phone prompt")),
            "t5",
        )
        assertEquals(listOf("From the Mac", "Phone prompt"), turns.map { it.prompt })
        assertEquals(null, turns[1].turnId)
    }

    /** S4 (the review of M2.0): "yes", "continue" and "go on" repeat in real chats; a queued one was hidden when any earlier turn asked the same. */
    @Test
    fun `a queued prompt an earlier turn asked too still waits`() {
        val turns = resumedTurns(
            resumed(
                row("user", "yes"), row("assistant", "Done"), row("user", "From the Mac"),
                inflight = InflightTurn(user = "From the Mac", assistant = "Working"), queued = QueuedPrompt(user = "yes"),
            ),
            "t6",
        )
        assertEquals(listOf("yes", "From the Mac", "yes"), turns.map { it.prompt })
        assertEquals("the queue has no turn yet", null, turns[2].turnId)
        assertEquals(TypedChatTurn.Status.Sending, turns[2].status)
    }

    // ── karga #29: a turn the bot started on its own ──────────────────────────────────────────────────

    /**
     * karga #29: the bot goes on by itself (a finished background job's notice, a continuation Hermes stamps
     * `auto_continue`, whose record keeps the original prompt). The screen drew that prompt again, as a new bubble
     * under the reply. The turn is the one before it, writing again, with the reply the rows hold of it.
     */
    @Test
    fun `a turn the bot started on its own is the turn before it, writing again`() {
        val turns = resumedTurns(
            resumed(
                row("user", "Check the backups"), row("assistant", "First part."),
                inflight = InflightTurn(user = "Check the backups", assistant = "", displayKind = "auto_continue"),
            ),
            "t7",
        )
        assertEquals(listOf(TypedChatTurn("Check the backups", "First part.", TypedChatTurn.Status.Sending, turnId = "t7")), turns)
    }

    /** The same when the record's prompt is the notice itself, by how it opens (before Hermes stamped display kinds). */
    @Test
    fun `a turn the bot started on its own whose record is a notice is the turn before it too`() {
        val turns = resumedTurns(
            resumed(
                row("user", "Hi"), row("assistant", "Hello"),
                inflight = InflightTurn(user = "[System: the job is done]", assistant = "More"),
            ),
            "t8",
        )
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Sending, turnId = "t8")), turns)
    }

    /** BL-21: the turn writes again, so the row of the part before is not where a branch of the whole reply would end. */
    @Test
    fun `a turn the bot started on its own loses its reply row until the new end names it`() {
        val turns = resumedTurns(
            resumed(
                row("user", "Check the backups").copy(rowId = 1), row("assistant", "First part.").copy(rowId = 2),
                inflight = InflightTurn(user = "Check the backups", assistant = "", displayKind = "auto_continue"),
            ),
            "t7",
        )
        assertEquals(null, turns.single().replyRow)
        assertEquals("and the same turn, ended, keeps the row of its last part", 2L, resumedTurns(resumed(row("user", "Check the backups").copy(rowId = 1), row("assistant", "First part.").copy(rowId = 2)), "t").single().replyRow)
    }

    /** Another device's turn is its own, even one that asks what the turn before asked: the person may well ask again. */
    @Test
    fun `a turn another device started is its own turn, even when it asks what the turn before asked`() {
        val turns = resumedTurns(
            resumed(row("user", "Hi"), row("assistant", "Hello"), row("user", "Again"), row("assistant", "First"), inflight = InflightTurn(user = "Again", assistant = "Second")),
            "t9",
        )
        assertEquals(listOf("Hi", "Again", "Again"), turns.map { it.prompt })
        assertEquals("Second", turns[2].reply)
        assertEquals("t9", turns[2].turnId)
        assertEquals(TypedChatTurn.Status.Complete, turns[1].status)
    }

    /** With no turn before it, the notice is a running turn of its own, and no prompt bubble: the notice is not the user's words. */
    @Test
    fun `a turn the bot started on its own before any message is a running turn of no prompt`() {
        val turns = resumedTurns(resumed(inflight = InflightTurn(user = "[Cronjob \"x\"] ran", assistant = "Done", displayKind = "internal_notification")), "t10")
        assertEquals(listOf(TypedChatTurn("", "Done", TypedChatTurn.Status.Sending, turnId = "t10")), turns)
    }

    // ── BL-04: which row is the running turn ───────────────────────────────────────────────────────

    /**
     * BL-04: Hermes files the prompt's row as the turn starts, and tool calls and commentary as they come, so the rows
     * of a running turn hold a reply and tools already. The last turn was taken for the running one only while its
     * reply was empty, and a turn with commentary was shown twice.
     */
    @Test
    fun `a running turn whose rows hold commentary and a tool already is the last turn, shown once`() {
        val turns = resumedTurns(
            resumed(
                row("user", "Hi"), row("assistant", "Hello"), row("user", "From the Mac"), row("assistant", "Let me check."),
                TranscriptMessage(role = "tool", name = "bash", content = kotlinx.serialization.json.JsonPrimitive("ok")),
                inflight = InflightTurn(user = "From the Mac", assistant = ""),
            ),
            "t11",
        )
        assertEquals(listOf("Hi", "From the Mac"), turns.map { it.prompt })
        assertEquals("the commentary the rows hold, as the text so far", TypedChatTurn("From the Mac", "Let me check.", TypedChatTurn.Status.Sending, turnId = "t11"), turns.last().let { it.copy(tools = emptyList(), timeline = emptyList()) })
        // BL-22: the call the rows hold already stands after those words, done, with what its row keeps of it
        assertEquals(listOf(TurnMark("Let me check.".length, toolId = "transcript-4")), turns.last().timeline)
        assertEquals("ok", turns.last().tools.single().detail()?.output)
        assertFalse(turns.last().tools.single().running)
    }

    /** BL-04: a finished turn that happens to ask what the running one asks is not taken for it. */
    @Test
    fun `a finished turn that asked what the running one asks is not taken for it`() {
        val turns = resumedTurns(resumed(row("user", "Hi"), row("assistant", "Hello"), inflight = InflightTurn(user = "Hi", assistant = "")), "t12")
        assertEquals(
            listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete), TypedChatTurn("Hi", "", TypedChatTurn.Status.Sending, turnId = "t12")),
            turns,
        )
    }

    /**
     * BL-04: while a tool runs, Hermes' last row is the assistant's commentary beside its call (`finish_reason:
     * "tool_calls"`, `tool_calls` named): the tool's row is filed only when the call ends. Read as a finished reply, the
     * prompt was shown twice. [calling] is what the raw answer's last row says; a gateway that names neither key
     * leaves the row a finished reply, as before.
     */
    @Test
    fun `a turn whose last row is commentary beside a tool call still running is the running turn`() {
        val rows = resumed(row("user", "Hi"), row("assistant", "Hello"), row("user", "From the Mac"), row("assistant", "I will run it."), inflight = InflightTurn(user = "From the Mac", assistant = ""))
        assertEquals(listOf("Hi", "From the Mac"), resumedTurns(rows, "t14", calling = true).map { it.prompt })
        assertEquals(TypedChatTurn("From the Mac", "I will run it.", TypedChatTurn.Status.Sending, turnId = "t14"), resumedTurns(rows, "t14", calling = true).last())
        // a row that names no call, or a gateway that names neither key: a finished reply, and the running turn is its own
        assertEquals(3, resumedTurns(rows, "t14", calling = false).size)
        assertEquals(3, resumedTurns(rows, "t14").size)
    }

    /** BL-04: `running: true` with no `inflight` is a turn of unknown prompt: shown as running, with no prompt bubble. */
    @Test
    fun `a chat that runs with no turn named shows a running turn of no prompt`() {
        val turns = resumedTurns(resumed(row("user", "Hi"), row("assistant", "Hello"), running = true), "t13")
        assertEquals(
            listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete), TypedChatTurn("", "", TypedChatTurn.Status.Sending, turnId = "t13")),
            turns,
        )
    }
}
