package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-11: the screen's turns as the server's rows find them, by identity ([rowsOntoScreen]), one test per rule. The
 * turns' identity is [TypedChatTurn.sentAs]: the phone's own from the tap, the server's own from its row.
 */
class ScreenRowsTest {
    private val old = TypedChatTurn("Hi", "Hello", status = TypedChatTurn.Status.Complete, sentAs = "old")

    /** The server's word: the rows, and what is not over yet, by the id each message went out under. */
    private fun rows(turns: List<TypedChatTurn>, vararg pending: Pair<String, String>, askedAt: Long = 10L): ChatResync {
        val ids = Gateway.ResumeIds(pending.map { (id, status) -> Gateway.PendingAdmission("adm-$id", status, id, "p") }, turns.map { listOfNotNull(it.sentAs) })
        return ChatResync(turns = turns, running = pending.any { it.second == "started" }, askedAt = askedAt, ids = ids, turnIds = ids.turnIds(turns))
    }

    /** The phone's own bubble, as [TypedChatState.begin] makes it: sent under [id], and marked as made here. */
    private fun bubble(id: String, admitted: Boolean? = null, reply: String = "", unsent: Boolean = false) =
        TypedChatTurn("Hi", reply, sentAs = id, submission = admitted?.let { Submission(id, it) }, unsent = unsent, madeHere = true)

    private fun turns(vararg text: String) = text.map { TypedChatTurn(it, "done", status = TypedChatTurn.Status.Complete, sentAs = it) }

    @Test
    fun `rule a, an id is on screen once - the row takes the place of the bubble that went out under it`() {
        val row = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, sentAs = "a")
        val after = rowsOntoScreen(listOf(old, bubble("a", admitted = true, reply = "Hi ")), rows(listOf(old, row))) { false }
        // the row's turn in every field but the submission, which the screen keeps for Retry
        assertEquals(listOf(old, row.copy(submission = Submission("a", admitted = true))), after)
    }

    @Test
    fun `rule a, two messages joined into one row are one turn on screen`() {
        val joined = TypedChatTurn("Hi and Hi", "both", status = TypedChatTurn.Status.Complete, sentAs = "a")
        val snapshot = rows(listOf(joined)).let { it.copy(ids = Gateway.ResumeIds(emptyList(), listOf(listOf("a", "b"))), turnIds = listOf(listOf("a", "b"))) }
        val after = rowsOntoScreen(listOf(bubble("a"), bubble("b")), snapshot) { false }
        // one turn, with the row's text: the two messages as the row joined them
        assertEquals(listOf(joined), after)
    }

    @Test
    fun `rule b, an end that was seen is final - a snapshot read before it never makes the turn run again nor shortens its reply`() {
        val seen = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, sentAs = "a")
        val before = TypedChatTurn("Hi", "", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        val after = rowsOntoScreen(listOf(seen), rows(listOf(before), "a" to "started")) { false }
        assertEquals(listOf(seen), after)
    }

    @Test
    fun `rule b, an end that was seen is final - rows read before it and holding nothing of the turn do not remove it`() {
        val seen = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, turnId = "t", sentAs = "a")
        val after = rowsOntoScreen(listOf(old, seen), rows(listOf(old))) { false }
        assertEquals(listOf(old, seen), after)
    }

    @Test
    fun `rule c, the rows are the base and their order is the order, whatever the screen's`() {
        val (a, b, c) = turns("a", "b", "c")
        val after = rowsOntoScreen(listOf(bubble("c")), rows(listOf(a, b, c))) { false }
        // the rows' text and order
        assertEquals(listOf(a, b, c), after)
    }

    @Test
    fun `rule c, a row whose id is started runs, also when its reply is filed`() {
        val filed = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        val after = rowsOntoScreen(listOf(old), rows(listOf(old, filed), "a" to "started")) { false }
        assertEquals(listOf(old, filed), after)
        assertEquals(TypedChatTurn.Status.Sending, after.last().status)
    }

    @Test
    fun `rule c, a row in neither list of pending is over`() {
        val filed = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        val after = rowsOntoScreen(listOf(old), rows(listOf(old, filed))) { false }
        assertEquals(TypedChatTurn.Status.Complete, after.last().status)
    }

    @Test
    fun `rule d, a turn of the phone's that is in no row stays after the rows, running when its id is started`() {
        val mine = bubble("a", admitted = true)
        val after = rowsOntoScreen(listOf(old, mine), rows(listOf(old), "a" to "started")) { false }
        assertEquals(2, after.size)
        assertEquals(TypedChatTurn.Status.Sending, after.last().status)
        assertEquals("a", after.last().sentAs)
    }

    @Test
    fun `rule d, it waits when its id is queued`() {
        val mine = bubble("a", admitted = true, unsent = true)
        val after = rowsOntoScreen(listOf(old, mine), rows(listOf(old), "a" to "queued")) { false }
        assertEquals(old, after.first())
        assertEquals(TypedChatTurn.Status.Sending, after.last().status)
        assertEquals(null, after.last().turnId)
        assertEquals(false, after.last().unsent)
    }

    @Test
    fun `rule d, it stays as it is while it is not admitted, whatever the rows say`() {
        val mine = bubble("a", admitted = false, unsent = true)
        val after = rowsOntoScreen(listOf(old, mine), rows(listOf(old))) { false }
        assertEquals(listOf(old, mine.copy(unsent = false)), after)
    }

    @Test
    fun `rule d, admitted before the snapshot was asked for, and in no row and no list, it is lost - Interrupted, its text kept`() {
        val mine = bubble("a", admitted = true)
        val after = rowsOntoScreen(listOf(old, mine), rows(listOf(old), askedAt = 20L)) { it == "a" }
        assertEquals(old, after.first())
        assertEquals(TypedChatTurn.Status.Interrupted, after.last().status)
        assertEquals("Hi", after.last().prompt)
        assertEquals("a", after.last().sentAs)
    }

    @Test
    fun `rule d, admitted only after the snapshot was asked for, it is not lost`() {
        val mine = bubble("a", admitted = true)
        val after = rowsOntoScreen(listOf(old, mine), rows(listOf(old), askedAt = 20L)) { false }
        assertEquals(TypedChatTurn.Status.Sending, after.last().status)
    }

    @Test
    fun `rule e, a turn on screen that has no id is found by its text`() {
        val seen = TypedChatTurn("Hi", "Hi ", status = TypedChatTurn.Status.Sending, turnId = "t")
        val row = TypedChatTurn("Hi", "", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        val after = rowsOntoScreen(listOf(seen), rows(listOf(row), "a" to "started")) { false }
        assertEquals(1, after.size)
        assertEquals("Hi ", after.single().reply)
        assertEquals("a", after.single().sentAs)
    }

    @Test
    fun `rule e, a turn of the phone's with an id of its own is never taken for a row of the same text`() {
        val mine = bubble("b", admitted = true)
        val hers = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, sentAs = "a")
        val after = rowsOntoScreen(listOf(hers.copy(sentAs = null), mine), rows(listOf(old, hers))) { false }
        assertEquals(3, after.size)
        assertEquals("a", after[1].sentAs)
        assertEquals("b", after.last().sentAs)
        assertEquals(TypedChatTurn.Status.Sending, after.last().status)
    }

    // ── rule f: a turn made on this phone stays until a row holds its message ──

    /** A message of this phone's, made here, that no row will ever hold: it ended before it started, or Hermes refused it. */
    private fun lost(status: TypedChatTurn.Status, failure: String? = null) =
        TypedChatTurn("Hi", status = status, failure = failure, sentAs = "x", submission = Submission("x", true), madeHere = true)

    @Test
    fun `rule f, a message that ended interrupted before it started stays, through the reads that follow`() {
        // Stop while it was going out: interrupted, its text kept for Retry. The rows have no word of it, and never will
        val stopped = lost(TypedChatTurn.Status.Interrupted)
        val once = rowsOntoScreen(listOf(old, stopped), rows(listOf(old))) { false }
        assertEquals(listOf(old, stopped), once)
        // two reads in a row: the second finds what the first kept, and keeps it too
        assertEquals(listOf(old, stopped), rowsOntoScreen(once, rows(listOf(old))) { false })
    }

    @Test
    fun `rule f, a message Hermes refused stays, with its reason`() {
        val refused = lost(TypedChatTurn.Status.Failed, failure = "rate limited")
        assertEquals(listOf(old, refused), rowsOntoScreen(listOf(old, refused), rows(listOf(old))) { false })
    }

    @Test
    fun `rule f, a command's turn, which is in no transcript, stays`() {
        val command = TypedChatTurn("/goal", status = TypedChatTurn.Status.Sending, turnId = "joined:1", madeHere = true)
        assertEquals(listOf(old, command), rowsOntoScreen(listOf(old, command), rows(listOf(old))) { false })
    }

    @Test
    fun `rule f, it stays at its place, between two turns that both have rows`() {
        val (a, b) = turns("a", "b")
        val stopped = lost(TypedChatTurn.Status.Interrupted)
        assertEquals("after the turn it stood after, not at the end", listOf(a, stopped, b), rowsOntoScreen(listOf(a, stopped, b), rows(listOf(a, b))) { false })
    }

    @Test
    fun `rule f, a turn that came from rows and is in no later row goes with the rows, except by rule b`() {
        val (a, b) = turns("a", "b")
        val rewound = TypedChatTurn("Hi", "old reply", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "x")
        assertEquals("a rewind elsewhere", listOf(a, b), rowsOntoScreen(listOf(a, rewound, b), rows(listOf(a, b))) { false })
        // an end the phone saw live is final: rows read before it do not remove the turn
        val seen = rewound.copy(status = TypedChatTurn.Status.Complete)
        assertEquals(listOf(a, seen, b), rowsOntoScreen(listOf(a, seen, b), rows(listOf(a, b))) { false })
    }

    // ── BL-12: a picture's bytes stay with its message as long as Retry may need them, and go when a row holds it ──

    /** A picture the phone's message names on the server, with its bytes still held. */
    private fun heldPicture() =
        StagedAttachment(1, KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready), ref = null, path = "/home/user/cache/images/upload-1.png", mime = "image/png", held = HeldAttachment("image/png", byteArrayOf(1)))

    @Test
    fun `BL-12, a row that holds the message lets its picture's bytes go, running or over`() {
        val mine = bubble("a", admitted = false).copy(staged = listOf(heldPicture()))
        val running = TypedChatTurn("Hi", "", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        val after = rowsOntoScreen(listOf(mine), rows(listOf(running), "a" to "started")) { false }
        assertNull("Hermes has the message: its row is the proof", after.single().staged.single().held)
        assertEquals("its place on the server stays, for a Retry of it", "/home/user/cache/images/upload-1.png", after.single().staged.single().path)
        assertNotNull(mine.staged.single().held)

        val over = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, sentAs = "a")
        assertNull(rowsOntoScreen(listOf(mine), rows(listOf(over))) { false }.single().staged.single().held)
    }

    @Test
    fun `BL-12, rows that hold nothing of the message leave its picture's bytes`() {
        val mine = bubble("a", admitted = false, unsent = true).copy(staged = listOf(heldPicture()))
        val waiting = rowsOntoScreen(listOf(old, mine), rows(listOf(old))) { false }
        assertEquals(listOf(old, mine.copy(unsent = false)), waiting)
        assertNotNull(waiting.last().staged.single().held)
        // and one interrupted before Hermes had it, which no row will ever hold: a Retry may need them
        val stopped = TypedChatTurn("Hi", status = TypedChatTurn.Status.Interrupted, sentAs = "x", submission = Submission("x", false), madeHere = true, staged = listOf(heldPicture()))
        val kept = rowsOntoScreen(listOf(old, stopped), rows(listOf(old))) { false }.last()
        assertEquals(stopped, kept)
        assertNotNull(kept.staged.single().held)
    }

    @Test
    fun `BL-21, the turn's reply row is the row's where the row has one, and the screen's where it has none`() {
        // the row read before the turn's end names no row yet; the end the screen saw does, and it stays
        val mine = bubble("a", admitted = true).copy(status = TypedChatTurn.Status.Complete, replyRow = 9L)
        val before = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        assertEquals(9L, rowsOntoScreen(listOf(mine), rows(listOf(before), "a" to "started")) { false }.single().replyRow)
        // a row that names one wins, by every branch: seen (rule b), running, and one the rows end
        val filed = before.copy(replyRow = 12L)
        assertEquals(12L, rowsOntoScreen(listOf(mine), rows(listOf(filed), "a" to "started")) { false }.single().replyRow)
        assertEquals(12L, rowsOntoScreen(listOf(mine), rows(listOf(filed.copy(status = TypedChatTurn.Status.Complete)))) { false }.single().replyRow)
        val running = bubble("a", admitted = true, reply = "Hi ").copy(replyRow = 9L)
        assertEquals("kept while it runs, and taken from the row that ends it", 9L, rowsOntoScreen(listOf(running), rows(listOf(before), "a" to "started")) { false }.single().replyRow)
        assertEquals(12L, rowsOntoScreen(listOf(running), rows(listOf(filed.copy(status = TypedChatTurn.Status.Complete)))) { false }.single().replyRow)
    }

    @Test
    fun `nothing changes - the same list`() {
        val screen = listOf(old)
        assertSame(screen, rowsOntoScreen(screen, rows(listOf(old))) { false })
        assertSame(screen, rowsOntoScreen(screen, ChatResync(turns = null, running = false, askedAt = 0L)) { false })
        assertSame(screen, rowsOntoScreen(screen, ChatResync(turns = listOf(old), running = false, askedAt = 0L, ids = null)) { false })
        assertTrue(screen.size == 1)
    }
}
