package com.karga.android.ui.chat

import com.karga.android.contract.generated.InflightTurn
import com.karga.android.contract.generated.QueuedPrompt
import com.karga.android.contract.generated.SessionLiveInfo
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.contract.generated.TranscriptMessage
import org.junit.Assert.assertEquals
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
}
