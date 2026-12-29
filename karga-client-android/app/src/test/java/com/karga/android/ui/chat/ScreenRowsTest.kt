package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

    // ── BL-22: the reply, the tools and their marks belong together (a mark is an offset into one reply) ──

    /** A call as the screen holds it live (with its output) or as a stored chat's rows hold it (no output kept). */
    private fun call(id: String, output: String?, running: Boolean = false) = ToolCall(
        kind = ToolCall.Kind.Terminal, title = "Shell", target = "df -h", running = running,
        detail = ToolDetail("Shell", "terminal", "shell", "df -h", output, storedWithoutOutput = output == null), id = id,
    )

    @Test
    fun `BL-22, the screen's tools, marks and reply stay where the rows hold no more of the turn than the screen`() {
        val mine = bubble("a", admitted = true, reply = "Let me check.All good.").copy(status = TypedChatTurn.Status.Sending, turnId = "t", tools = listOf(call("t1", "live output")), timeline = listOf(TurnMark(13, toolId = "t1")))
        // the same reply as the screen's, its call without the output the screen saw
        val row = TypedChatTurn("Hi", "Let me check.All good.", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a", tools = listOf(call("t1", null)), timeline = listOf(TurnMark(13, toolId = "t1")))
        val after = rowsOntoScreen(listOf(mine), rows(listOf(row), "a" to "started")) { false }.single()
        assertEquals(mine.reply, after.reply)
        assertEquals("the screen's call, with the output it saw", mine.tools, after.tools)
        assertEquals(mine.timeline, after.timeline)
        assertEquals(TypedChatTurn.Status.Sending, after.status)
    }

    @Test
    fun `BL-22, where the rows have more tools, their reply, tools and marks come together, and the screen's detail stays for a call both have`() {
        val mine = bubble("a", admitted = true, reply = "Look").copy(status = TypedChatTurn.Status.Sending, turnId = "t", tools = listOf(call("t1", "live output")), timeline = listOf(TurnMark(0, toolId = "t1")))
        val row = TypedChatTurn("Hi", "Let me check.\n\nAll good.", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a", tools = listOf(call("t1", null), call("t2", null)), timeline = listOf(TurnMark(13, toolId = "t1"), TurnMark(13, toolId = "t2")))
        val after = rowsOntoScreen(listOf(mine), rows(listOf(row), "a" to "started")) { false }.single()
        assertEquals("the rows' reply, the one their marks are offsets into", "Let me check.\n\nAll good.", after.reply)
        assertEquals(listOf(call("t1", "live output"), call("t2", null)), after.tools)
        assertEquals(row.timeline, after.timeline)
    }

    @Test
    fun `BL-66, a stored call the rows hold keeps the screen's live detail by id, and neither the read nor the merge makes a detail`() {
        val first = CountedResult("stored output")
        val second = CountedResult("the file")
        val read = transcriptTurns(
            listOf(
                TranscriptMessage(role = "user", text = "Hi"), terminalRow("t1", "df -h", first.content),
                TranscriptMessage(role = "tool", name = "read_file", toolCallId = "t2", args = buildJsonObject { put("path", "/var/log/backup.log") }, content = second.content),
                TranscriptMessage(role = "assistant", text = "All good."),
            ),
            sentAs = listOf(listOf("a"), emptyList(), emptyList(), emptyList()),
        ).single().copy(status = TypedChatTurn.Status.Sending, turnId = "t", replyRow = null)
        assertEquals("the read made no detail", 0, first.reads + second.reads)
        val mine = bubble("a", admitted = true, reply = "All good.").copy(status = TypedChatTurn.Status.Sending, turnId = "t", tools = listOf(call("t1", "live output")), timeline = listOf(TurnMark(0, toolId = "t1")))
        val after = rowsOntoScreen(listOf(mine), rows(listOf(read), "a" to "started")) { false }.single()
        assertEquals(listOf("t1", "t2"), after.tools.map { it.id })
        assertSame("the screen's detail, by id, as the row shows it", mine.tools.single().detail, after.tools.first().detail())
        assertEquals("the merge made no detail", 0, first.reads + second.reads)
    }

    @Test
    fun `BL-22, a turn that runs keeps its running calls, at the end of the rows' reply`() {
        val mine = bubble("a", admitted = true, reply = "Look").copy(status = TypedChatTurn.Status.Sending, turnId = "t", tools = listOf(call("c2", null, running = true)), timeline = listOf(TurnMark(4, toolId = "c2")))
        val row = TypedChatTurn("Hi", "Let me check.\n\n", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a", tools = listOf(call("t1", null), call("t3", null)), timeline = listOf(TurnMark(13, toolId = "t1"), TurnMark(13, toolId = "t3")))
        val after = rowsOntoScreen(listOf(mine), rows(listOf(row), "a" to "started")) { false }.single()
        assertEquals("Let me check.\n\n", after.reply)
        assertEquals(listOf(call("t1", null), call("t3", null), call("c2", null, running = true)), after.tools)
        assertEquals(listOf(TurnMark(13, toolId = "t1"), TurnMark(13, toolId = "t3"), TurnMark(15, toolId = "c2")), after.timeline)
    }

    @Test
    fun `BL-22, a row that ends the turn ends the calls of the side taken, and an end seen keeps its own`() {
        // the rows end the turn with the reply's end: theirs, and their call with the output the screen saw
        val mine = bubble("a", admitted = true, reply = "Hi ").copy(status = TypedChatTurn.Status.Sending, turnId = "t", tools = listOf(call("t1", "live output")), timeline = listOf(TurnMark(3, toolId = "t1")))
        val row = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, sentAs = "a", tools = listOf(call("t1", null)), timeline = listOf(TurnMark(3, toolId = "t1")))
        val ended = rowsOntoScreen(listOf(mine), rows(listOf(row))) { false }.single()
        assertEquals(listOf(call("t1", "live output")), ended.tools)
        assertEquals(mine.timeline, ended.timeline)
        assertEquals("Hi there", ended.reply)
        // with a call the screen never saw besides
        val more = row.copy(tools = listOf(call("t1", null), call("t2", null)), timeline = listOf(TurnMark(3, toolId = "t1"), TurnMark(3, toolId = "t2")))
        val after = rowsOntoScreen(listOf(mine), rows(listOf(more))) { false }.single()
        assertEquals(listOf(call("t1", "live output"), call("t2", null)), after.tools)
        assertEquals(more.timeline, after.timeline)
        // an end the screen saw is final (rule b), with the calls the rows hold besides
        val seen = mine.copy(status = TypedChatTurn.Status.Complete, reply = "Hi there", submission = Submission("a", true))
        val kept = rowsOntoScreen(listOf(seen), rows(listOf(more))) { false }.single()
        assertEquals(listOf(call("t1", "live output"), call("t2", null)), kept.tools)
        assertEquals(more.timeline, kept.timeline)
        assertEquals(TypedChatTurn.Status.Complete, kept.status)
    }

    @Test
    fun `BL-22, a gap the stream left is filled from the rows, with their marks`() {
        // the screen missed the reply's first word while the socket was down, and saw a call after it
        val mine = bubble("a", admitted = true, reply = "check.\n\nAll good.").copy(status = TypedChatTurn.Status.Complete, tools = listOf(call("t1", "live output")), timeline = listOf(TurnMark(18, toolId = "t1")))
        val row = TypedChatTurn("Hi", "Let me check.\n\nAll good.", status = TypedChatTurn.Status.Complete, sentAs = "a", tools = listOf(call("t1", null)), timeline = listOf(TurnMark(25, toolId = "t1")))
        val after = rowsOntoScreen(listOf(mine), rows(listOf(row))) { false }.single()
        assertEquals("Let me check.\n\nAll good.", after.reply)
        assertEquals("the mark into that reply", row.timeline, after.timeline)
        assertEquals(listOf(call("t1", "live output")), after.tools)
    }

    @Test
    fun `BL-22, with no mark on either side the longer reply is taken, as before`() {
        val mine = bubble("a", admitted = true, reply = "Hi ").copy(status = TypedChatTurn.Status.Sending, turnId = "t")
        val row = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Sending, turnId = "t", sentAs = "a")
        assertEquals("Hi there", rowsOntoScreen(listOf(mine), rows(listOf(row), "a" to "started")) { false }.single().reply)
    }

    /** What the rows hold of a turn Hermes compacted while it ran: the summary, then what came after it. */
    private fun compacted(reply: String, vararg tools: ToolCall, status: TypedChatTurn.Status = TypedChatTurn.Status.Complete) = TypedChatTurn(
        "", reply, status = status, notices = listOf("[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted."), replyRow = 90L,
        tools = tools.toList(), timeline = tools.map { TurnMark(0, toolId = it.id) },
    )

    private fun tool(id: String, running: Boolean = false) = ToolCall(ToolCall.Kind.Terminal, "Shell", id, running = running, id = id)

    @Test
    fun `rule g, BL-71, a turn compacted while the phone was away comes back with its reply, not as interrupted`() {
        for (status in listOf(TypedChatTurn.Status.Sending, TypedChatTurn.Status.Interrupted)) {
            val mine = bubble("a", admitted = true, reply = "I start.").copy(
                status = status, turnId = "t", tools = listOf(tool("t1", running = true)), timeline = listOf(TurnMark(8, toolId = "t1")),
            )
            val after = rowsOntoScreen(listOf(old, mine), rows(listOf(compacted("All done.", tool("t1"), tool("t2"))), askedAt = 20L)) { it == "a" }
            val turn = after.last()
            assertEquals("$status", TypedChatTurn.Status.Complete, turn.status)
            assertEquals("Hi", turn.prompt)
            assertEquals("I start.\n\nAll done.", turn.reply)
            assertEquals(listOf("t1", "t2"), turn.tools.map { it.id })
            assertTrue(turn.tools.none { it.running })
            assertEquals("the new call stands before the words that followed it", listOf(8, 10), turn.timeline.map { it.at })
            assertEquals("one turn, not the reply beside its message", 1, after.count { it.reply.contains("All done.") })
        }
    }

    @Test
    fun `rule g, a reply cut in the middle goes on from where it was cut`() {
        val mine = bubble("a", admitted = true, reply = "Before. All do").copy(status = TypedChatTurn.Status.Interrupted, turnId = "t")
        val after = rowsOntoScreen(listOf(mine), rows(listOf(compacted("All done.")))) { true }
        assertEquals(listOf("Before. All done."), after.map { it.reply })
    }

    @Test
    fun `rule g, a message Hermes does not have, and an end already seen, are not taken for the compacted turn`() {
        val row = compacted("Somebody else's reply")
        val unknown = bubble("a", admitted = false)
        assertEquals(listOf(row, unknown), rowsOntoScreen(listOf(unknown), rows(listOf(row))) { false })
        val seen = TypedChatTurn("Hi", "Another reply", status = TypedChatTurn.Status.Complete, turnId = "t", sentAs = "a")
        assertEquals("Another reply", rowsOntoScreen(listOf(seen), rows(listOf(row))) { true }.single { it.prompt == "Hi" }.reply)
        // the same end, said again by the rows, is one turn
        val same = seen.copy(reply = "Before. Somebody else's reply")
        assertEquals(listOf(same.reply), rowsOntoScreen(listOf(same), rows(listOf(row))) { true }.map { it.reply })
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
