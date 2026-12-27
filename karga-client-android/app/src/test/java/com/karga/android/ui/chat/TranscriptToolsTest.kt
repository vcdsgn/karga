package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.contract.generated.ToolStartPayload
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.ui.karga.chat.toolCallFromStart
import com.karga.android.ui.karga.chat.toolCallFromTranscript
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-22: a stored chat shows its tool rows where they happened (the transcript's rows, as `session.resume` gives them):
 * each between the reply's words it followed, with its input, and with its output where the row keeps one. The reply's
 * text is as it was.
 *
 * Two wires say a call differently. The session authority's (0.23.4 to 1.1.0) sends the raw rows: the call on the
 * assistant row before (`tool_calls`, several in one row), and the tool's row with the whole result as `content`, its
 * `tool_call_id` and its `tool_name`, and no name, args or context; [Gateway.decodeSessionResume] fills those from the
 * call when it decodes the row. The older wire sends the display rows: name, args and an 80-character `context`, and
 * `content` for four tools alone.
 */
class TranscriptToolsTest {
    private fun user(text: String) = TranscriptMessage(role = "user", text = text)
    private fun reply(text: String) = TranscriptMessage(role = "assistant", text = text)

    /** A transcript's tool row as Hermes projects it: an 80-character `context`, the whole call in `args`, and `content` for a few tools. */
    private fun tool(id: String, name: String = "terminal", command: String = "df -h", content: String? = null, args: JsonObject = buildJsonObject { put("command", command) }) = TranscriptMessage(
        role = "tool", name = name, toolCallId = id, context = command, args = args, content = content?.let(::JsonPrimitive),
    )

    private fun settled(id: String, name: String, command: String, output: String?) = ToolCall(
        kind = if (name == "terminal") ToolCall.Kind.Terminal else ToolCall.Kind.File,
        title = if (name == "terminal") "Shell" else "Read file",
        target = command,
        running = false,
        detail = ToolDetail(
            heading = if (name == "terminal") "Shell" else "Read file", subtitle = name, inputLanguage = if (name == "terminal") "shell" else "text",
            input = command, output = output, storedWithoutOutput = output == null,
        ),
        id = id,
    )

    /** A stored chat's row as the screen shows it: its detail made, as a tap makes it (BL-66); what the rows of a read are compared to. */
    private fun ToolCall.shown(): ToolCall = copy(detail = detail(), stored = null)

    @Test
    fun `a tool between two reply rows stands at its place, with its input and without an output the transcript keeps`() {
        val turns = transcriptTurns(listOf(user("check the disk"), reply("Let me look."), tool("t1"), reply("The disk is fine.")))
        val turn = turns.single()
        assertEquals("Let me look.\n\nThe disk is fine.", turn.reply)
        assertEquals(listOf(settled("t1", "terminal", "df -h", null)), turn.tools.map { it.shown() })
        assertEquals(listOf(TurnMark("Let me look.".length, toolId = "t1")), turn.timeline)
        assertTrue(turn.tools.single().opensDetail)
    }

    @Test
    fun `a tool at the start and one at the end, and two in a row, each keep their place`() {
        val turns = transcriptTurns(listOf(user("go"), tool("t1"), reply("First."), tool("t2"), tool("t3"), reply("Second."), tool("t4")))
        val turn = turns.single()
        assertEquals("First.\n\nSecond.", turn.reply)
        assertEquals(listOf("t1", "t2", "t3", "t4"), turn.tools.map { it.id })
        assertEquals(
            listOf(TurnMark(0, toolId = "t1"), TurnMark(6, toolId = "t2"), TurnMark(6, toolId = "t3"), TurnMark(15, toolId = "t4")),
            turn.timeline,
        )
        // the screen cuts the reply at the marks and drops what is blank: the pieces read as the whole reply did
        val pieces = ArrayList<String>()
        var shown = 0
        turn.timeline.forEach { mark ->
            pieces += turn.reply.substring(shown, mark.at).split("\n\n").filter { it.isNotBlank() }
            shown = mark.at
        }
        pieces += turn.reply.substring(shown).split("\n\n").filter { it.isNotBlank() }
        assertEquals(listOf("First.", "Second."), pieces)
        assertEquals(turn.reply.split("\n\n"), pieces)
    }

    @Test
    fun `a row with content gives the output, and its detail says it is not a reopened chat's gap`() {
        val wrote = tool("t1", name = "write_file", command = "/home/user/notes.md", content = "Successfully wrote to /home/user/notes.md (12 lines).", args = buildJsonObject { put("path", "/home/user/notes.md"); put("content", "# Notes\n\n- first") })
        val turn = transcriptTurns(listOf(user("write it down"), wrote, reply("Done."))).single()
        val call = turn.tools.single()
        assertEquals("path: /home/user/notes.md\ncontent: # Notes\n\n- first", call.detail()?.input)
        assertEquals("Successfully wrote to /home/user/notes.md (12 lines).", call.detail()?.output)
        assertFalse(call.detail()?.storedWithoutOutput == true)
        assertTrue(call.opensDetail)
    }

    @Test
    fun `a tool row before the first message is dropped, as an assistant row is`() {
        val turns = transcriptTurns(listOf(tool("early"), user("hello"), reply("Hi.")))
        assertEquals(listOf(TypedChatTurn("hello", "Hi.", status = TypedChatTurn.Status.Complete)), turns)
    }

    @Test
    fun `a chat of 200 turns without tools reads exactly as before`() {
        val rows = (1..200).flatMap { listOf(user("question $it"), reply("answer $it")) }
        val turns = transcriptTurns(rows)
        assertEquals(200, turns.size)
        turns.forEachIndexed { index, turn ->
            assertEquals("question ${index + 1}", turn.prompt)
            assertEquals("answer ${index + 1}", turn.reply)
            assertEquals(emptyList<ToolCall>(), turn.tools)
            assertEquals(emptyList<TurnMark>(), turn.timeline)
            assertEquals(TypedChatTurn.Status.Complete, turn.status)
        }
        // and with a tool in each, the reply is the same text and each turn holds its own call alone
        val withTools = (1..200).flatMap { listOf(user("question $it"), reply("answer $it"), tool("t$it")) }
        val toolTurns = transcriptTurns(withTools)
        assertEquals(turns.map { it.reply }, toolTurns.map { it.reply })
        assertEquals((1..200).map { "t$it" }, toolTurns.flatMap { it.tools.map { t -> t.id } })
        assertEquals((1..200).map { listOf("answer $it".length) }, toolTurns.map { t -> t.timeline.map { it.at } })
    }

    @Test
    fun `the title and the target of a stored row are the live row's`() {
        val args = buildJsonObject { put("command", "df -h"); put("timeout", 30) }
        val live = toolCallFromStart(ToolStartPayload(args = args, name = "terminal", toolId = "t1", context = "df -h", preview = null))
        val stored = toolCallFromTranscript(TranscriptMessage(role = "tool", name = "terminal", toolCallId = "t1", context = "df -h", args = args), place = 0)
        assertEquals(live.kind, stored.kind)
        assertEquals(live.title, stored.title)
        assertEquals(live.target, stored.target)
        assertEquals(live.detail?.inputLanguage, stored.detail()?.inputLanguage)
        assertEquals("df -h", live.detail?.input)
        assertEquals("df -h", stored.detail()?.input)
        // the live row runs and has no output yet; the stored one is done, with nothing to show for it
        assertTrue(live.running)
        assertFalse(live.opensDetail)
        assertNull(live.detail?.output)
        assertFalse(stored.running)
        assertTrue(stored.opensDetail)
        assertNull(stored.detail()?.output)
        assertTrue(stored.detail()?.storedWithoutOutput == true)
        // a file call
        val file = toolCallFromTranscript(TranscriptMessage(role = "tool", name = "read_file", toolCallId = "t2", context = "/var/log/backup.log", args = buildJsonObject { put("path", "/var/log/backup.log"); put("limit", 50) }), place = 0)
        assertEquals(ToolCall.Kind.File, file.kind)
        assertEquals("Read file", file.title)
        assertEquals("/var/log/backup.log", file.target)
        assertEquals("path: /var/log/backup.log\nlimit: 50", file.detail()?.input)
    }

    @Test
    fun `the target of a stored row is the live row's from the arguments too - the command keys, else the first argument, as the live row reads them`() {
        fun both(name: String, args: JsonObject) = toolCallFromStart(ToolStartPayload(args = args, name = name, toolId = "t")) to
            toolCallFromTranscript(TranscriptMessage(role = "tool", name = name, toolCallId = "t", args = args), place = 0)
        val (liveSearch, storedSearch) = both("web_search", buildJsonObject { put("query", "karga release notes"); put("limit", 5) })
        assertEquals("karga release notes", liveSearch.target)
        assertEquals(liveSearch.target, storedSearch.target)
        val (liveCode, storedCode) = both("execute_code", buildJsonObject { put("code", "print(1)"); put("timeout", 30) })
        assertEquals(liveCode.target, storedCode.target)
        // no key of the command's: the first argument, a number as JSON
        val (liveOther, storedOther) = both("grep", buildJsonObject { put("pattern", "todo"); put("max_count", 20) })
        assertEquals("todo", liveOther.target)
        assertEquals(liveOther.target, storedOther.target)
        // a live call's own args_text is its target when it has no preview
        assertEquals("ls -la", toolCallFromStart(ToolStartPayload(args = null, argsText = " ls -la ", name = "terminal", toolId = "t")).target)
    }

    @Test
    fun `a row without a call id is still a row, and one with an object as content shows it pretty-printed`() {
        val turns = transcriptTurns(listOf(user("go"), TranscriptMessage(role = "tool", name = "patch", context = "notes.md", args = buildJsonObject { put("path", "notes.md") }, content = JsonObject(mapOf("success" to JsonPrimitive(true), "lines" to JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))))))))
        val call = turns.single().tools.single()
        assertEquals("an id of its own, from its place", "transcript-1", call.id)
        assertEquals("{\n  \"success\": true,\n  \"lines\": [\n    1,\n    2\n  ]\n}", call.detail()?.output)
    }

    // ── BL-66: the detail of a stored call is made when its row is tapped, not when the chat is read ──────

    @Test
    fun `BL-66, reading a transcript of many tools builds no detail - a result that cannot be read is not read`() {
        val rows = (1..200).flatMap { listOf(user("question $it"), reply("answer $it"), terminalRow("t$it", "ls -$it", unreadableResult())) }
        val turns = transcriptTurns(rows)
        assertEquals(200, turns.size)
        val calls = turns.flatMap { it.tools }
        assertEquals((1..200).map { "t$it" }, calls.map { it.id })
        assertEquals("the title and the target are made, as the live row's", listOf("Shell" to "ls -1"), calls.take(1).map { it.title to it.target })
        assertTrue(calls.all { it.opensDetail })
        assertTrue("nothing of a detail is held until a row is opened", calls.all { it.detail == null && it.stored != null })
    }

    @Test
    fun `BL-66, a tap builds the stored call's detail as it was, once`() {
        val result = CountedResult(disk)
        val call = transcriptTurns(listOf(user("check the disk"), terminalRow("call-1", "df -h /var/backups", result.content), reply("The disk is fine."))).single().tools.single()
        assertEquals("the read built nothing", 0, result.reads)
        assertTrue("it opens all the same", call.opensDetail)
        val detail = call.detail()
        assertEquals(ToolDetail("Shell", "terminal · exit 0", "shell", "df -h /var/backups", disk.trim()), detail)
        val reads = result.reads
        assertTrue("the tap built it", reads > 0)
        assertSame("made once", detail, call.detail())
        assertEquals(reads, result.reads)
    }

    // ── the raw rows of the session authority's wire, as the client decodes them ───────────────────

    /** A resume's answer with [rows], decoded as the client decodes it: the rows it keeps. */
    private fun decoded(rows: List<String>): List<TranscriptMessage> =
        Gateway.decodeSessionResume(GatewayWire.decode("""{"jsonrpc":"2.0","id":1,"result":{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"messages":[${rows.joinToString(",")}],"info":{}}}""") as GatewayFrame.Response).result.messages

    /** A call as an assistant row states it: its id, its name and its arguments as the text of a JSON object. */
    private fun call(id: String, name: String, arguments: String) = """{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(arguments)}}}"""

    /** The assistant row before a call: no text of its own, the calls it makes. */
    private fun calls(vararg stated: String) = """{"role":"assistant","content":"","row_id":2,"timestamp":1700000000.0,"tool_calls":[${stated.joinToString(",")}],"finish_reason":"tool_calls"}"""

    /** The tool's row: the whole result as text, the call's id and the tool's name; no name, args or context. */
    private fun result(id: String?, name: String, content: String?): String {
        val call = if (id == null) "" else ",\"tool_call_id\":\"$id\""
        val text = content?.let { JsonPrimitive(it).toString() } ?: "null"
        return """{"role":"tool","content":$text$call,"tool_name":"$name","row_id":3,"timestamp":1700000001.0}"""
    }

    private val disk = "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%\n"

    /** A terminal's result as the tool returns it: the text of a JSON object with the output and the exit code. */
    private fun terminalResult(output: String, exit: Int = 0) = """{"output": ${JsonPrimitive(output)}, "exit_code": $exit, "error": null}"""

    private fun rawUser(text: String) = """{"role":"user","content":${JsonPrimitive(text)},"row_id":1,"timestamp":1700000000.0}"""
    private fun rawReply(text: String) = """{"role":"assistant","content":${JsonPrimitive(text)},"row_id":4,"timestamp":1700000002.0}"""

    @Test
    fun `raw rows, one call - the tool row takes its name and its arguments from its call, its target from them, and its output from its content`() {
        val rows = decoded(listOf(rawUser("check the disk"), calls(call("call-1", "terminal", """{"command":"df -h /var/backups"}""")), result("call-1", "terminal", terminalResult(disk)), rawReply("The disk is fine.")))
        val tool = rows[2]
        assertEquals("terminal", tool.name)
        assertEquals(buildJsonObject { put("command", "df -h /var/backups") }, tool.args)
        assertNull("no preview on this wire", tool.context)
        val turn = transcriptTurns(rows).single()
        assertEquals("The disk is fine.", turn.reply)
        val done = turn.tools.single()
        assertEquals("call-1", done.id)
        assertEquals(ToolCall.Kind.Terminal, done.kind)
        assertEquals("Shell", done.title)
        assertEquals("the target from the arguments, as a live call without a preview", "df -h /var/backups", done.target)
        assertEquals(ToolDetail("Shell", "terminal · exit 0", "shell", "df -h /var/backups", disk.trim()), done.detail())
        assertEquals(listOf(TurnMark(0, toolId = "call-1")), turn.timeline)
        assertTrue(done.opensDetail)
    }

    @Test
    fun `two calls in one assistant row - each tool row finds its own call by id`() {
        val stated = listOf(
            rawUser("check the log"),
            calls(call("call-1", "terminal", """{"command":"df -h"}"""), call("call-2", "read_file", """{"path":"/var/log/backup.log","limit":50}""")),
            result("call-1", "terminal", terminalResult("ok")), result("call-2", "read_file", "Mar 1 00:00 backup ok"),
        )
        val rows = decoded(stated)
        assertEquals(listOf("terminal", "read_file"), rows.filter { it.role == "tool" }.map { it.name })
        assertEquals(buildJsonObject { put("command", "df -h") }, rows[2].args)
        assertEquals(buildJsonObject { put("path", "/var/log/backup.log"); put("limit", 50) }, rows[3].args)
        val tools = transcriptTurns(decoded(stated + rawReply("Done."))).single().tools
        assertEquals(listOf("Shell" to "df -h", "Read file" to "/var/log/backup.log"), tools.map { it.title to it.target })
        assertEquals(listOf("ok", "Mar 1 00:00 backup ok"), tools.map { it.detail()?.output })
        assertEquals(listOf("df -h", "path: /var/log/backup.log\nlimit: 50"), tools.map { it.detail()?.input })
    }

    @Test
    fun `arguments that are not the text of an object - the call's name stays, its arguments are none`() {
        val stated = listOf(rawUser("go"), calls(call("call-1", "terminal", "df -h"), call("call-2", "read_file", "[1, 2]"), call("call-3", "grep", "{")), result("call-1", "terminal", "one"), result("call-2", "read_file", "two"), result("call-3", "grep", "three"))
        val rows = decoded(stated)
        assertEquals(listOf("terminal", "read_file", "grep"), rows.filter { it.role == "tool" }.map { it.name })
        assertEquals(listOf(null, null, null), rows.filter { it.role == "tool" }.map { it.args })
        assertEquals(listOf("", "", ""), transcriptTurns(decoded(stated + rawReply("Done."))).single().tools.map { it.target })
    }

    @Test
    fun `a tool row whose call was compacted away is named by its tool_name alone, and its content is its output`() {
        val rows = decoded(listOf(rawUser("look"), result("call-9", "grep", "matches: 3"), rawReply("Found three.")))
        assertEquals("grep", rows[1].name)
        assertNull(rows[1].args)
        val done = transcriptTurns(rows).single().tools.single()
        assertEquals("Grep", done.title)
        assertEquals("matches: 3", done.detail()?.output)
        assertFalse(done.detail()?.storedWithoutOutput == true)
    }

    @Test
    fun `two tool rows without a call id are two rows, and the screen finds each by its own id`() {
        val turn = transcriptTurns(decoded(listOf(rawUser("go"), result(null, "terminal", "first"), result(null, "terminal", "second"), rawReply("Done.")))).single()
        assertEquals(listOf("transcript-1", "transcript-2"), turn.tools.map { it.id })
        assertEquals(listOf(TurnMark(0, toolId = "transcript-1"), TurnMark(0, toolId = "transcript-2")), turn.timeline)
        // as the screen draws the marks: each finds the call of its own
        assertEquals(listOf("first", "second"), turn.timeline.map { mark -> turn.tools.first { it.id == mark.toolId }.detail()?.output })
    }

    @Test
    fun `the display rows of the older wire are as they were - their own name and arguments win over a call of the same id`() {
        val shown = """{"role":"tool","name":"terminal","context":"df -h","args":{"command":"df -h"},"tool_call_id":"t1","content":"ok"}"""
        val rows = decoded(listOf(calls(call("t1", "read_file", """{"path":"elsewhere"}""")), shown))
        val row = rows.last()
        assertEquals("terminal", row.name)
        assertEquals(buildJsonObject { put("command", "df -h") }, row.args)
        assertEquals("df -h", row.context)
        assertEquals(ToolDetail("Shell", "terminal", "shell", "df -h", "ok"), transcriptTurns(decoded(listOf(rawUser("go"), shown, rawReply("Done.")))).single().tools.single().detail())
    }

    /**
     * What a long chat costs: 5,000 rows, 2,000 of them tool rows of a 2 KB result, through the client's own decode and
     * the mapping to turns. The times are printed, once per run, and nothing is asserted of them: a JVM's timing is not
     * a phone's. The shapes are.
     */
    @Test
    fun `a chat of 5_000 rows with 2_000 tool rows decodes and maps whole, and says what it cost`() {
        val output = "line of the output\n".repeat(100)
        val rows = (0 until 1_000).flatMap { i ->
            listOf(
                """{"role":"user","content":"question $i","row_id":${5 * i}}""",
                """{"role":"assistant","content":"answer $i","row_id":${5 * i + 1}}""",
                calls(call("c-$i-a", "terminal", """{"command":"ls -$i"}"""), call("c-$i-b", "read_file", """{"path":"/home/user/$i.txt"}""")),
                result("c-$i-a", "terminal", terminalResult(output)),
                result("c-$i-b", "read_file", "text of file $i"),
            )
        }
        val wire = """{"jsonrpc":"2.0","id":1,"result":{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[${rows.joinToString(",")}],"info":{}}}"""
        val t0 = System.nanoTime()
        val frame = GatewayWire.decode(wire)
        val t1 = System.nanoTime()
        val decoded = Gateway.decodeSessionResume(frame as GatewayFrame.Response).result.messages
        val t2 = System.nanoTime()
        val turns = transcriptTurns(decoded)
        val t3 = System.nanoTime()
        println("BL-22 timing, JVM: 5,000 rows with 2,000 tool rows: parse ${"%.1f".format((t1 - t0) / 1e6)} ms, decode ${"%.1f".format((t2 - t1) / 1e6)} ms, map to turns ${"%.1f".format((t3 - t2) / 1e6)} ms")
        assertEquals(5_000, decoded.size)
        assertEquals(2_000, decoded.count { it.role == "tool" })
        assertEquals(1_000, turns.size)
        val last = turns.last().tools.last()
        assertEquals("Read file", last.title)
        assertEquals("text of file 999", last.detail()?.output)
        assertEquals(output.trim().length, turns.first().tools.first().detail()?.output?.length)
    }
}
