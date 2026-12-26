package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.BotMark
import com.karga.android.net.BotMarks
import com.karga.android.net.BotRouting
import com.karga.android.net.BotsController
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryBotChoicesStore
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatResync
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-24: the chat on screen is left for another while the reply to its own message runs (a tap in the drawer), and a chat
 * is deleted, through the real port and controller over a scripted socket, as Hermes 1.0 answers (the wire of ids). The
 * reply left goes on in its chat on the server and nothing of it reaches the screen that replaced it; back, the chat is
 * followed again mid-turn and after its end; the marks count it from the moment it is left. A delete on this wire is
 * `session.mutate operation=delete` behind the fences (the authority answers `session.delete` with -32601): refused as
 * busy while a turn runs or waits, gone on the resume or on the write, and once it is done the chat is asked about no
 * more, by the screen or by a reconnect.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatLeaveTest {

    /** The chat port over a scripted socket, as Hermes 1.0 answers; the test answers every request itself. */
    private class Harness(val scope: TestScope, val routing: BotRouting? = null) {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0, rpcTimeoutMs = 60_000L),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
            routing = routing,
        )
        val clients = MutableStateFlow<GatewayClient?>(client)
        val sessions = InMemorySessionStore()
        val outbox = InMemoryMessageOutbox()

        /** karga #29: the app back in the foreground, as MainActivity.onStart says it through the runtime. */
        val returns = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, outbox = outbox, server = { "192.0.2.10" }, profile = { "default" }, returns = returns)

        /** The requests answered so far, by id. */
        val answered = mutableSetOf<String>()

        fun start(authority: Boolean = true) {
            client.start()
            scope.runCurrent()
            transport.frame(ready("e2", authority))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
        }

        /** BL-09: Hermes 1.0's first frame says the chats are behind a session authority, each counted in an epoch of its own. */
        private fun ready(epoch: String, authority: Boolean = true) =
            TestFrames.gatewayReady(epoch).let { if (authority) it.replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else it }

        fun sent(method: String): List<String> = transport.sent.filter { it.contains("\"$method\"") }

        fun idOf(request: String): String = Json.parseToJsonElement(request).jsonObject.getValue("id").jsonPrimitive.content

        fun sessionOf(request: String): String? = Json.parseToJsonElement(request).jsonObject["params"]?.jsonObject?.get("session_id")?.jsonPrimitive?.content

        /** The request frames of [method] not answered yet, oldest first. */
        fun pending(method: String): List<String> = sent(method).filter { idOf(it) !in answered }

        fun answer(request: String, result: String) {
            answered += idOf(request)
            transport.frame(TestFrames.respondTo(request, result))
        }

        /** The request is refused: Hermes 1.0's refusals are 4001 with the reason in `data` (`_refusal_data`). */
        fun refuse(request: String, code: Int, message: String, data: String? = null) {
            answered += idOf(request)
            val error = buildJsonObject {
                put("code", code)
                put("message", message)
                data?.let { put("data", Json.parseToJsonElement(it)) }
            }
            transport.frame("""{"jsonrpc":"2.0","id":${idOf(request)},"error":$error}""")
        }

        fun params(request: String): JsonObject = Json.parseToJsonElement(request).jsonObject.getValue("params").jsonObject

        fun answerLatest(method: String, result: String) = answer(sent(method).last { idOf(it) !in answered }, result)

        /** The socket drops with a code the client retries. */
        fun drop() {
            transport.close(1001, "idle timeout")
            scope.runCurrent()
            assertTrue("waiting to retry", client.status.value is TransportStatus.WaitingToRetry)
        }

        /** The backoff runs out and the socket is up again, under the same epoch: the client asks for what it missed. */
        fun back() {
            scope.advanceTimeBy(500)
            scope.runCurrent()
            transport.frame(ready("e2"))
            scope.runCurrent()
            assertTrue(transport.sent.any { it.contains("\"client.capabilities\"") })
            answer(sent("client.capabilities").last(), """{"server_requests":[]}""")
            scope.runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
        }

        fun stop() {
            client.stop()
            scope.runCurrent()
        }
    }

    /**
     * The server's two chats as Hermes 1.0 holds them: a user's row carries the id its message went out under, a prompt's
     * row is filed as its turn runs, the reply's row before the end is sent, and `pending` says what runs. Each frame
     * the server sends is numbered per chat.
     */
    private class Server(private val h: Harness) {
        class Chat(val runtime: String, val stored: String) {
            /** Role, text, and the submission a user's row went out under. */
            val rows = ArrayList<Triple<String, String, String?>>()

            /** The admission whose turn runs: its id and its text; null when nothing runs. */
            var running: Pair<String, String>? = null
            var reply = ""
            var seq = 20L

            /** The authority's fences of the chat, and whether a delete took it. */
            var revision = 7L
            var generation = 1L
            var deleted = false
        }

        val a = Chat("rt-1", "stored-1").apply {
            rows += Triple("user", "Hi", "old-0")
            rows += Triple("assistant", "Hello", null)
        }
        val b = Chat("rt-2", "stored-2").apply {
            rows += Triple("user", "Other", null)
            rows += Triple("assistant", "Over", null)
        }

        fun chat(stored: String): Chat = if (stored == a.stored) a else b

        /** `session.resume`'s answer for a delete's fences, as the authority gives it with the rows left out. */
        fun fences(stored: String): String {
            val c = chat(stored)
            return """{"session_id":"${c.stored}","stored_session_id":"${c.stored}","messages":[],"messages_omitted":true,"message_count":${c.rows.size},""" +
                """"running":${c.running != null},"revision":${c.revision},"execution_generation":${c.generation},"pending":[],"info":{"desktop_protocol":"hermes-gateway-v1"}}"""
        }

        /**
         * `session.mutate operation=delete` as the authority takes it (`gateway/session_mutations.py`, `_mutation.py`): the revision,
         * then the generation, then idle (a turn that runs or waits is `session_busy`; the fresh fences ride on a fence refusal),
         * and a chat taken already is `not_found`. Done, the chat is gone and its viewers are told.
         */
        fun delete(h: Harness, request: String) {
            val c = chat(h.sessionOf(request) ?: return)
            val p = h.params(request)
            if (c.deleted) return h.refuse(request, 4001, "not_found", """{"reason":"not_found"}""")
            if (p["expected_revision"]?.jsonPrimitive?.long != c.revision) {
                return h.refuse(request, 4001, "revision_conflict", """{"reason":"revision_conflict","field":"expected_revision","revision":${c.revision},"execution_generation":${c.generation}}""")
            }
            if (p["expected_generation"]?.jsonPrimitive?.long != c.generation) {
                return h.refuse(request, 4001, "stale_generation", """{"reason":"stale_generation","revision":${c.revision},"execution_generation":${c.generation}}""")
            }
            if (c.running != null) return h.refuse(request, 4001, "session_busy", """{"reason":"session_busy"}""")
            c.deleted = true
            c.revision += 1
            h.answer(request, """{"session_id":"${c.stored}","revision":${c.revision},"execution_generation":${c.generation},"operation":"delete","deleted_ids":["${c.stored}"]}""")
        }

        /** What the authority publishes to the viewers of a chat it deleted (`_project_result`: `session.updated`). */
        fun updated(c: Chat) = event(c, "session.updated", """{"operation":"delete","deleted_ids":["${c.stored}"]}""")

        private fun event(c: Chat, type: String, payload: String) {
            h.transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"${c.runtime}","seq":${c.seq++},"payload":$payload}}""")
        }

        /** The turn of [admission] starts: its user's row is filed. */
        fun start(c: Chat, admission: Pair<String, String>) {
            c.running = admission
            c.reply = ""
            c.rows += Triple("user", admission.second, admission.first)
            event(c, "message.start", "{}")
        }

        fun delta(c: Chat, text: String) {
            c.reply += text
            event(c, "message.delta", """{"text":"$text"}""")
        }

        /** The running turn ends: its reply's row is filed, then the end is sent. */
        fun complete(c: Chat) {
            val admission = c.running ?: return
            c.rows += Triple("assistant", c.reply, null)
            val first = c.rows.size - 2
            c.running = null
            event(
                c, "message.complete",
                """{"text":"${c.reply}","status":"complete","persisted_turn":{"complete":true,"row_ids":[$first,${first + 1}],"user_row_id":$first,"final_assistant_row_id":${first + 1},"submission_id":"${admission.first}"}}""",
            )
        }

        /** `session.resume`'s answer; without its rows when [omit]; a chat taken by a delete is not there any more. */
        fun resume(h: Harness, request: String, stored: String, omit: Boolean) {
            val c = chat(stored)
            if (c.deleted) return h.refuse(request, 4001, "not_found", """{"reason":"not_found"}""")
            h.answer(request, snapshot(c, omit))
        }

        private fun snapshot(c: Chat, omit: Boolean): String {
            val list = c.rows.joinToString(",") { (role, text, id) ->
                val metadata = if (id == null || role != "user") "" else ""","display_metadata":{"submission_id":"$id"}"""
                """{"role":"$role","text":"$text"$metadata}"""
            }
            val running = c.running
            val admissions = running?.let { """{"admission_id":"adm-${it.first}","status":"started","input_id":"${it.first}","text":"${it.second}","execution_generation":1,"steering":false}""" } ?: ""
            val inflight = running?.let { ""","inflight":{"user":"${it.second}","assistant":"${c.reply}","streaming":true}""" } ?: ""
            return """{"session_id":"${c.runtime}","stored_session_id":"${c.stored}","message_count":${c.rows.size},"messages":${if (omit) "[]" else "[$list]"},""" +
                """"running":${running != null},"pending":[$admissions]$inflight,"info":{}}"""
        }
    }

    private fun wired(authority: Boolean = true, routing: BotRouting? = null, body: suspend TestScope.(Harness, Server) -> Unit) = runTest {
        val h = Harness(this, routing)
        h.start(authority)
        try {
            body(h, Server(h))
        } finally {
            h.stop()
        }
    }

    /** Lets a frame run its course: the socket's reader, the port, the collector (each a pass on the scheduler). */
    private fun TestScope.settle() = repeat(4) { runCurrent() }

    /** Answers every question about a chat that waits, as the server holds it, and any read of a turn's events (nothing is held here). */
    private fun TestScope.answerReads(h: Harness, server: Server) {
        repeat(3) {
            h.pending("session.resume").forEach { server.resume(h, it, h.sessionOf(it) ?: return@forEach, it.contains("\"omit_messages\":true")) }
            // the authority's wire has no `session.delete`: its legacy handler is kept out on purpose (`ws_legacy_fallback.py`)
            h.pending("session.delete").forEach { h.refuse(it, -32601, "Method not found") }
            h.pending("session.events.since").forEach { h.answer(it, TestFrames.eventsSinceResult("e2", latestSeq = 0, truncated = true)) }
            settle()
        }
    }

    /** The first chat on screen as a launch leaves it, joined: its rows were read, and its follower's question answered. */
    private suspend fun TestScope.screenOn(server: Server, h: Harness): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerReads(h, server)
        assertEquals(listOf("Hi" to "Hello"), controller.state.value.turns.map { it.prompt to it.reply })
        return controller
    }

    /**
     * The phone's message in the first chat: admitted queued, its turn starts, and with [pieces] of its reply so far on
     * the screen. The start is asked about, as the admission did not say the turn was the phone's own.
     */
    private fun TestScope.ownTurnRunning(controller: TypedChatController, h: Harness, server: Server, vararg pieces: String) {
        controller.edit("Hi")
        controller.send()
        settle()
        val submit = h.sent("prompt.submit").last()
        val id = Json.parseToJsonElement(submit).jsonObject.getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content
        h.answer(submit, """{"status":"queued","admission":"queued"}""")
        settle()
        server.start(server.a, id to "Hi")
        pieces.forEach { server.delta(server.a, it) }
        settle()
        answerReads(h, server)
        assertEquals("Hi" to pieces.joinToString(""), controller.state.value.turns.last().let { it.prompt to it.reply })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
    }

    /** The other chat opens over the running reply: its rows are read, and joined; [join] false leaves the join's question unanswered. */
    private fun TestScope.otherChatOpen(controller: TypedChatController, h: Harness, server: Server, join: Boolean = true) {
        assertTrue(controller.openChat("stored-2"))
        settle()
        val open = h.pending("session.resume").first()
        assertEquals("stored-2", h.sessionOf(open))
        server.resume(h, open, "stored-2", omit = false)
        settle()
        assertEquals("the other chat is on screen", listOf("Other" to "Over"), controller.state.value.turns.map { it.prompt to it.reply })
        if (join) answerReads(h, server)
    }

    /** The first chat back, [midTurn] or after its end: its rows are read, and joined; whatever is asked meanwhile is answered. */
    private fun TestScope.backToTheReply(controller: TypedChatController, h: Harness, server: Server, midTurn: Boolean) {
        assertTrue(controller.openChat("stored-1"))
        settle()
        server.resume(h, h.pending("session.resume").first(), "stored-1", omit = false)
        settle()
        answerReads(h, server)
        settle()
        val turns = controller.state.value.turns.map { it.prompt to it.reply }
        if (midTurn) {
            assertEquals("Hi" to "Hello", turns.first())
            assertTrue("the turn, as far as the server streamed it: $turns", turns.last().first == "Hi" && turns.size == 2)
        } else {
            assertEquals(listOf("Hi" to "Hello", "Hi" to "Hi there"), turns)
        }
        assertEquals(TypedChatTurn.Status.Sending.takeIf { midTurn } ?: TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
    }

    private val twoTurns = listOf("Hi" to "Hello", "Hi" to "Hi there")

    @Test
    fun `another chat opens over the phone's running reply, nothing of the reply reaches it, and back the reply is followed to its end`() = wired { h, server ->
        val controller = screenOn(server, h)
        ownTurnRunning(controller, h, server, "Hi ")

        // the drawer's tap: the other chat opens over the running reply, and the chat left is not on screen from the
        // moment the other one is, before the other one is joined
        assertTrue(controller.openChat("stored-2"))
        settle()
        server.resume(h, h.pending("session.resume").first(), "stored-2", omit = false)
        runCurrent()
        assertEquals("the chat left names no session on screen", setOf("stored-2", "rt-2"), h.port.onScreenIds())
        assertEquals("stored-2", h.port.openStoredChat.value)
        answerReads(h, server)
        assertEquals(listOf("Other" to "Over"), controller.state.value.turns.map { it.prompt to it.reply })

        // the reply goes on in its own chat: nothing of it lands on the screen that replaced it
        server.delta(server.a, "there")
        settle()
        assertEquals(listOf("Other" to "Over"), controller.state.value.turns.map { it.prompt to it.reply })
        assertTrue("its turn runs on", server.a.running != null)

        // back mid-turn: the turn is shown from the server's rows and followed from there
        backToTheReply(controller, h, server, midTurn = true)
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        server.delta(server.a, "!")
        settle()
        assertEquals("the piece that streams next continues the reply", "Hi there!", controller.state.value.turns.last().reply)
        server.complete(server.a)
        settle()
        answerReads(h, server)
        assertEquals("the turn once, with its whole reply", listOf("Hi" to "Hello", "Hi" to "Hi there!"), controller.state.value.turns.map { it.prompt to it.reply })
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
        assertTrue("nothing is left in the outbox", h.outbox.all().isEmpty())
        assertEquals("one submit", 1, h.sent("prompt.submit").size)
    }

    @Test
    fun `back after its end, the reply is there whole from the rows`() = wired { h, server ->
        val controller = screenOn(server, h)
        ownTurnRunning(controller, h, server, "Hi ")
        otherChatOpen(controller, h, server)

        // the reply ends while the other chat is on screen
        server.delta(server.a, "there")
        server.complete(server.a)
        settle()
        answerReads(h, server)
        assertEquals(listOf("Other" to "Over"), controller.state.value.turns.map { it.prompt to it.reply })

        backToTheReply(controller, h, server, midTurn = false)
        assertEquals(twoTurns, controller.state.value.turns.map { it.prompt to it.reply })
        assertTrue("nothing is left in the outbox", h.outbox.all().isEmpty())
    }

    @Test
    fun `the other chat's own running turn is followed, and nothing of the reply left lands on it`() = wired { h, server ->
        val controller = screenOn(server, h)
        ownTurnRunning(controller, h, server, "Hi ")
        // the other chat runs a turn of another device's when it is opened
        server.b.running = "mac-1" to "From the Mac"
        server.b.reply = "Lo"
        assertTrue(controller.openChat("stored-2"))
        settle()
        server.resume(h, h.pending("session.resume").first(), "stored-2", omit = false)
        settle()
        answerReads(h, server)
        assertEquals(listOf("Other" to "Over", "From the Mac" to "Lo"), controller.state.value.turns.map { it.prompt to it.reply })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)

        // the reply left streams on: none of it is placed on the running turn here
        server.delta(server.a, "there")
        settle()
        assertEquals(listOf("Other" to "Over", "From the Mac" to "Lo"), controller.state.value.turns.map { it.prompt to it.reply })
        server.delta(server.b, "ok")
        settle()
        assertEquals("the running turn here takes its own pieces", listOf("Other" to "Over", "From the Mac" to "Look"), controller.state.value.turns.map { it.prompt to it.reply })
    }

    /** As the runtime wires it (ClientRuntime): the mirror of the port's stored chat, and the marks fed from the socket. */
    @Test
    fun `the chat left shows Working at once, and Unread when its reply ends there`() = wired { h, server ->
        val controller = screenOn(server, h)
        val bots = BotsController(backgroundScope, InMemoryBotChoicesStore(), health = { null })
        val marks = BotMarks()
        val mirror = MutableStateFlow<String?>(null)
        backgroundScope.launch { h.port.openStoredChat.collect { stored -> mirror.value = stored; if (stored != null) marks.chatOpened(setOf(stored)) } }
        val port = LiveBotsPort(backgroundScope, bots, marks, MutableStateFlow("studio"), { "default" }, onScreen = { h.port.onScreenIds() }, openChat = mirror)
        runCurrent()
        // the routing learned which stored chat the runtime session is, as it does from the resume's answer
        bots.routing.learn(
            BotRouting.Scoped("", null, "session.resume", buildJsonObject { put("session_id", "stored-1") }),
            buildJsonObject { put("session_id", "rt-1"); put("stored_session_id", "stored-1") },
        )
        /** As the runtime tells the marks of a frame (ClientRuntime). */
        fun onFrame(type: String) {
            when (type) {
                "start" -> marks.turnStarted("default", "rt-1")
                "complete" -> marks.turnEnded("default", "rt-1", onScreen = "rt-1" in h.port.onScreenIds() || "stored-1" in h.port.onScreenIds())
            }
        }
        ownTurnRunning(controller, h, server, "Hi ")
        onFrame("start")
        runCurrent()
        assertEquals("on screen, its reply is no mark", null, port.ui.value?.chatMarks?.get("stored-1"))

        // left for the other chat: Working from the moment the other one is on screen, before it is joined
        assertTrue(controller.openChat("stored-2"))
        settle()
        server.resume(h, h.pending("session.resume").first(), "stored-2", omit = false)
        runCurrent()
        assertEquals(mapOf("stored-1" to BotMark.Working), port.ui.value?.chatMarks)
        assertEquals(BotMark.Working, port.ui.value?.activeRow?.mark)
        answerReads(h, server)

        // its reply ends there: Unread
        server.delta(server.a, "there")
        server.complete(server.a)
        onFrame("complete")
        settle()
        answerReads(h, server)
        assertEquals(mapOf("stored-1" to BotMark.Unread), port.ui.value?.chatMarks)
        assertEquals(BotMark.Unread, port.ui.value?.activeRow?.mark)
    }

    /** Whether [request] is a resume that reads fences: it asks for the history to be left out and names no source (the port's own do). */
    private fun fenceRead(request: String): Boolean {
        val params = Json.parseToJsonElement(request).jsonObject["params"]?.jsonObject ?: return false
        return "defer_history" in params && "source" !in params
    }

    /** The delete's first frame: the resume that reads the fences, not answered yet. */
    private fun Harness.fenceRequest(): String = pending("session.resume").single(::fenceRead)

    /** The delete of the first chat as the authority takes it: the fences are read, then the fenced write is answered; the outcome. */
    private suspend fun TestScope.deleted(controller: TypedChatController, h: Harness, server: Server, stored: String = "stored-1"): ChatDeleteResult {
        val deleting = async { controller.deleteChat(stored) }
        settle()
        val fences = h.fenceRequest()
        assertEquals("the fences are read with the rows and the history left out", setOf("session_id", "defer_history", "omit_messages"), h.params(fences).keys)
        assertEquals(stored, h.sessionOf(fences))
        h.answer(fences, server.fences(stored))
        settle()
        val write = h.pending("session.mutate").single()
        assertEquals("the fenced write", buildJsonObject {
            put("session_id", stored)
            put("expected_revision", 7)
            put("expected_generation", 1)
            put("operation", "delete")
            put("payload", buildJsonObject {})
        }, JsonObject(h.params(write).filterKeys { it != "request_id" }))
        assertTrue(h.params(write).getValue("request_id").jsonPrimitive.content.isNotBlank())
        server.delete(h, write)
        settle()
        return deleting.await()
    }

    @Test
    fun `a busy chat stays with its reply followed, and once its turn has ended the delete is fenced and the chat is left whole`() = wired { h, server ->
        val controller = screenOn(server, h)
        ownTurnRunning(controller, h, server, "Hi ")
        assertTrue(controller.shows("stored-1"))

        // a turn runs in it: the authority refuses the delete as busy, and nothing moves
        val busy = async { controller.deleteChat("stored-1") }
        settle()
        h.answer(h.fenceRequest(), server.fences("stored-1"))
        settle()
        server.delete(h, h.pending("session.mutate").single())
        settle()
        assertEquals(ChatDeleteResult.Busy, busy.await())
        answerReads(h, server)
        assertEquals("the chat is still on screen, its reply followed", listOf("Hi" to "Hello", "Hi" to "Hi "), controller.state.value.turns.map { it.prompt to it.reply })
        assertEquals("stored-1", h.port.storedChat())
        assertTrue("the authority's wire has no session.delete", h.sent("session.delete").isEmpty())
        assertEquals(false, server.a.deleted)

        // its turn ends, and the delete goes again: behind the fences, and this time through
        server.delta(server.a, "there")
        server.complete(server.a)
        settle()
        answerReads(h, server)
        assertEquals(listOf("Hi" to "Hello", "Hi" to "Hi there"), controller.state.value.turns.map { it.prompt to it.reply })
        assertEquals(ChatDeleteResult.Deleted, deleted(controller, h, server))
        settle()
        assertEquals("a new chat, with nothing of the old one", TypedChatState(), controller.state.value)
        assertEquals("and no chat is the port's", null, h.port.storedChat())
        assertEquals(emptySet<String>(), h.port.onScreenIds())
        assertNull(h.sessions.own())
        assertTrue("what waited for it went with it", h.outbox.all().isEmpty())

        // what the server still says of it changes nothing, and nothing is asked about it
        server.updated(server.a)
        settle()
        answerReads(h, server)
        assertEquals(TypedChatState(), controller.state.value)
        assertEquals("nothing is asked about it", emptyList<String>(), h.pending("session.resume").filter { h.sessionOf(it) == "stored-1" })

        // the socket drops and is back: nothing of it is replayed or re-attached
        val resumes = h.sent("session.resume").size
        h.drop()
        h.back()
        settle()
        val asks = h.sent("session.events.since").map { h.sessionOf(it) } + h.sent("session.resume").drop(resumes).map { h.sessionOf(it) }
        assertTrue("a reconnect asks nothing about the deleted chat: $asks", asks.none { it == "rt-1" || it == "stored-1" })
        h.sent("session.events.since").forEach { h.answer(it, TestFrames.eventsSinceResult("e2", latestSeq = 0, truncated = true)) }
        h.sent("session.resume").drop(resumes).forEach { server.resume(h, it, h.sessionOf(it) ?: "stored-2", it.contains("\"omit_messages\":true")) }
        settle()
        assertEquals(TypedChatState(), controller.state.value)

        // another chat opens, and is followed: still nothing of the deleted one
        otherChatOpen(controller, h, server)
        server.updated(server.a)
        settle()
        assertEquals(listOf("Other" to "Over"), controller.state.value.turns.map { it.prompt to it.reply })
    }

    @Test
    fun `a read of the chat still unanswered when it was deleted says nothing on the new chat`() = wired { h, server ->
        val controller = screenOn(server, h)
        val resyncs = mutableListOf<ChatResync>()
        backgroundScope.launch { h.port.resyncs.collect { resyncs += it } }
        settle()
        // the app returns to the foreground, past the moment anything else asked: the chat is asked what the server holds
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        h.returns.emit(Unit)
        settle()
        val asked = h.pending("session.resume").filter { h.sessionOf(it) == "stored-1" && it.contains("\"source\"") }
        assertTrue("the return's question waits for its answer: $asked", asked.isNotEmpty())
        val before = resyncs.size

        // the chat is deleted meanwhile: its fences' read waits beside the return's, and the write is answered first
        val deleting = async { controller.deleteChat("stored-1") }
        settle()
        h.answer(h.fenceRequest(), server.fences("stored-1"))
        settle()
        server.delete(h, h.pending("session.mutate").single())
        settle()
        assertEquals(ChatDeleteResult.Deleted, deleting.await())
        assertEquals(TypedChatState(), controller.state.value)

        // the return's answer lands now
        asked.forEach { server.resume(h, it, "stored-1", it.contains("\"omit_messages\":true")) }
        settle()
        answerReads(h, server)
        assertEquals("nothing of the deleted chat reaches the screen", emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertEquals("and the port says nothing of it", before, resyncs.size)
        assertEquals(emptySet<String>(), h.port.onScreenIds())
        assertNull(h.sessions.own())
    }

    @Test
    fun `a fence refusal with the fresh fences on it is tried once more under a request id of its own`() = wired { h, server ->
        val controller = screenOn(server, h)
        val deleting = async { controller.deleteChat("stored-1") }
        settle()
        h.answer(h.fenceRequest(), server.fences("stored-1"))
        settle()
        val first = h.pending("session.mutate").single()
        // the chat moved after its fences were read: the refusal carries the fresh ones
        server.a.revision = 8
        server.delete(h, first)
        settle()
        val second = h.pending("session.mutate").single()
        assertEquals(JsonPrimitive(8), h.params(second)["expected_revision"])
        assertNotEquals(h.params(first).getValue("request_id"), h.params(second).getValue("request_id"))
        server.delete(h, second)
        settle()
        assertEquals(ChatDeleteResult.Deleted, deleting.await())
        assertEquals("the fences were read once", 1, h.sent("session.resume").count(::fenceRead))
        assertEquals(TypedChatState(), controller.state.value)
    }

    @Test
    fun `a chat the server no longer has is Deleted, on the fences' read or on the write`() = wired { h, server ->
        val controller = screenOn(server, h)
        // gone before the fences are read: nothing is written
        val gone = async { controller.deleteChat("stored-1") }
        settle()
        val fences = h.fenceRequest()
        server.a.deleted = true
        h.refuse(fences, 4001, "not_found", """{"reason":"not_found"}""")
        settle()
        assertEquals(ChatDeleteResult.Deleted, gone.await())
        assertTrue(h.sent("session.mutate").isEmpty())
        assertEquals(TypedChatState(), controller.state.value)
        assertEquals(null, h.port.storedChat())
        server.a.deleted = false

        // gone between the fences and the write (taken elsewhere meanwhile)
        val elsewhere = async { controller.deleteChat("stored-2") }
        settle()
        h.answer(h.fenceRequest(), server.fences("stored-2"))
        settle()
        val write = h.pending("session.mutate").single()
        server.b.deleted = true
        server.delete(h, write)
        settle()
        assertEquals(ChatDeleteResult.Deleted, elsewhere.await())
    }

    @Test
    fun `a lost answer keeps the write, and the same tap again sends it word for word`() = wired { h, server ->
        val controller = screenOn(server, h)
        val first = async { controller.deleteChat("stored-1") }
        settle()
        h.answer(h.fenceRequest(), server.fences("stored-1"))
        settle()
        val write = h.pending("session.mutate").single()
        // the answer never comes: the call ends by its timeout, and nothing is sure
        advanceTimeBy(60_001)
        settle()
        assertEquals(ChatDeleteResult.Unconfirmed, first.await())
        assertEquals("the chat is still on screen", listOf("Hi" to "Hello"), controller.state.value.turns.map { it.prompt to it.reply })
        assertEquals("stored-1", h.port.storedChat())

        // the same tap again: the same write, word for word, behind no new reading of the fences
        val again = async { controller.deleteChat("stored-1") }
        settle()
        val repeated = h.pending("session.mutate").last()
        assertEquals(h.params(write), h.params(repeated))
        assertEquals(1, h.sent("session.resume").count(::fenceRead))
        server.delete(h, repeated)
        settle()
        assertEquals(ChatDeleteResult.Deleted, again.await())
        assertEquals(TypedChatState(), controller.state.value)
    }

    @Test
    fun `after a reconnect the same tap again is a new write, and a chat the server took meanwhile is Deleted`() = wired { h, server ->
        screenOn(server, h)
        val first = async { h.port.deleteChat("stored-2", "key") }
        settle()
        h.answer(h.fenceRequest(), server.fences("stored-2"))
        settle()
        assertTrue(h.pending("session.mutate").isNotEmpty())
        // the server took the write, and the socket dropped with its answer on the way
        server.b.deleted = true
        h.drop()
        assertEquals(ChatDeleteResult.Unconfirmed, first.await())
        h.back()
        answerReads(h, server)

        // the same tap again, on the new connection: the fences are read again, and the chat is gone
        val again = async { h.port.deleteChat("stored-2", "key") }
        settle()
        h.refuse(h.fenceRequest(), 4001, "not_found", """{"reason":"not_found"}""")
        settle()
        assertEquals(ChatDeleteResult.Deleted, again.await())
        assertEquals(1, h.sent("session.mutate").size)
    }

    @Test
    fun `on the older wire the delete is session_delete by the saved key`() = wired(authority = false) { h, server ->
        val deleting = async { h.port.deleteChat("stored-1", "key") }
        settle()
        h.answer(h.fenceRequest(), """{"session_id":"rt-1","session_key":"stored-1","info":{}}""")
        settle()
        val write = h.pending("session.delete").single()
        assertEquals(JsonObject(mapOf("session_id" to JsonPrimitive("stored-1"))), h.params(write))
        h.answer(write, """{"deleted":"stored-1"}""")
        settle()
        assertEquals(ChatDeleteResult.Deleted, deleting.await())
        assertTrue(h.sent("session.mutate").isEmpty())

        // a chat Hermes is in there is Busy, and one it no longer has is Deleted
        val active = async { h.port.deleteChat("stored-2", "key-2") }
        settle()
        h.answer(h.fenceRequest(), """{"session_id":"rt-2","session_key":"stored-2","info":{}}""")
        settle()
        h.refuse(h.pending("session.delete").single(), 4023, "cannot delete an active session")
        settle()
        assertEquals(ChatDeleteResult.Busy, active.await())
        val missing = async { h.port.deleteChat("stored-2", "key-3") }
        settle()
        h.answer(h.fenceRequest(), """{"session_id":"rt-2","session_key":"stored-2","info":{}}""")
        settle()
        h.refuse(h.pending("session.delete").single(), 4007, "session not found")
        settle()
        assertEquals(ChatDeleteResult.Deleted, missing.await())
    }

    @Test
    fun `the frames carry the bot the chat is`() = wired(routing = BotRouting(active = { "dev" }, defaultName = { "karga" })) { h, server ->
        requireNotNull(h.routing).remember("stored-1", "ops")
        val deleting = async { h.port.deleteChat("stored-1", "key") }
        settle()
        val fences = h.fenceRequest()
        assertEquals("ops", h.params(fences)["profile"]?.jsonPrimitive?.content)
        h.answer(fences, server.fences("stored-1"))
        settle()
        val write = h.pending("session.mutate").single()
        assertEquals("ops", h.params(write)["profile"]?.jsonPrimitive?.content)
        server.delete(h, write)
        settle()
        assertEquals(ChatDeleteResult.Deleted, deleting.await())
    }
}
