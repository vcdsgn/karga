package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.BotRouting
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboundMessage
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.Submission
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaChatCopy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Answers the newest frame of [method] on this socket, as the server would, once. */
private fun ScriptedTransport.answerLatest(method: String, result: String) {
    val request = sent.last { it.contains("\"$method\"") }
    frame(TestFrames.respondTo(request, result))
}

/** Refuses the newest frame of [method] on this socket, as Hermes does; [data] is the error's data. */
private fun ScriptedTransport.refuseLatest(method: String, code: Int, message: String, data: String? = null) {
    val request = sent.last { it.contains("\"$method\"") }
    val id = Json.parseToJsonElement(request).jsonObject.getValue("id").jsonPrimitive.content
    val error = buildJsonObject {
        put("code", code)
        put("message", message)
        data?.let { put("data", Json.parseToJsonElement(it)) }
    }
    frame("""{"jsonrpc":"2.0","id":$id,"error":$error}""")
}

/** What an `image.attach_bytes` answer says of a picture Hermes 1.0 keeps for a message that names it (BL-12). */
private fun staged(path: String, mime: String = "image/png") = """{"attached":true,"path":"$path","mime":"$mime","name":"upload.png","count":1,"bytes":3}"""

/** Hermes 1.0's refusal of a submit whose pictures it cannot take: the reason alone, nothing that says which. */
private const val INVALID_PARAMS = """{"reason":"invalid_params"}"""

/**
 * BL-12: a picture belongs to its message, on the wire of ids (Hermes 1.0 through a karga-core that passes ids),
 * through the real controller, port and client over a scripted socket. The socket says once that it names its
 * attachments (`runtime.describe`, no bot on it), so `image.attach_bytes` keeps a picture without queuing it for the
 * next prompt; the message holds its pictures — where the server keeps each, its type and its bytes — and its submit
 * names exactly those, from any socket; a path the server no longer has asks for the bytes once more; and the cross on
 * a chip forgets the picture on the phone alone. On the older wire nothing of it changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatPicturesTest {

    /** The chat port over a scripted socket, as Hermes 1.0 answers when [sessionAuthority] is set, on another bot's chat. */
    private class Harness(val scope: TestScope, val outbox: MessageOutbox = InMemoryMessageOutbox()) {
        val transport = ScriptedTransport()
        val routing = BotRouting(active = { "ops" }, defaultName = { "karga" })
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
            routing = routing,
        )
        val clients = kotlinx.coroutines.flow.MutableStateFlow<GatewayClient?>(client)
        val sessions = InMemorySessionStore()
        var sessionAuthority = true

        private fun ready() =
            TestFrames.gatewayReady("e2").let { if (sessionAuthority) it.replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else it }

        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, outbox = outbox, server = { "192.0.2.10" }, profile = { "ops" }, onDefaultBot = { false })

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(ready())
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
        }

        /** The socket drops with a code the client retries, and nothing is answered until the test lets it. */
        fun drop() {
            transport.close(1001, "idle timeout")
            scope.runCurrent()
            assertTrue("waiting to retry", client.status.value is TransportStatus.WaitingToRetry)
        }

        /** The backoff runs out, the socket is up again, and the chat is re-attached with [rows] as the server holds it. */
        fun back(scope: TestScope, rows: String) = with(scope) {
            advanceTimeBy(500)
            runCurrent()
            transport.frame(ready())
            runCurrent()
            transport.answerLatest("client.capabilities", """{"server_requests":[]}""")
            runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
            transport.answerLatest("session.resume", rows)
            runCurrent()
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun params(method: String): JsonObject = frames(method).last().getValue("params").jsonObject

        /** The order of the calls on the wire from [from] on, by method. */
        fun calls(from: Int = 0): List<String> =
            transport.sent.drop(from).mapNotNull { wire -> CALLS.firstOrNull { wire.contains("\"$it\"") } }

        fun entries() = kotlinx.coroutines.runBlocking { outbox.all() }
    }

    private fun wired(authority: Boolean = true, outbox: MessageOutbox = InMemoryMessageOutbox(), body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this, outbox)
        h.sessionAuthority = authority
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    /** Lets a frame run its course: the socket's reader, the port, the collector (each a pass on the scheduler). */
    private fun TestScope.settle() = repeat(4) { runCurrent() }

    /** `session.resume`'s answer at an open, in Hermes' shape: the rows, nothing running. */
    private fun resumed(vararg rows: Pair<String, String>): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],"running":false,"info":{}}"""
    }

    private val plainRows = resumed("user" to "Hi", "assistant" to "Hello")

    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    private fun delta(session: String, seq: Long, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"text":"$text"}}}"""

    private fun complete(session: String, seq: Long) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"$session","seq":$seq,"payload":{"text":"done","status":"complete"}}}"""

    /** The stored chat opened as a launch opens it: resumed for its rows and followed, one turn in the transcript. */
    private suspend fun TestScope.openChat(h: Harness): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.loadHistory()
        settle()
        h.transport.frame(TestFrames.respondTo(h.transport.sent.first { Regex("\"id\":2[,}]").containsMatchIn(it) }, plainRows))
        h.transport.frame(TestFrames.respondTo(h.transport.sent.first { Regex("\"id\":3[,}]").containsMatchIn(it) }, plainRows))
        settle()
        return controller
    }

    /** A picture goes up in the open chat, and the server keeps it at [path] for the message that names it. */
    private fun TestScope.attached(h: Harness, controller: TypedChatController, name: String, path: String) {
        val before = h.frames("image.attach_bytes").size
        controller.addAttachment(name, "1 KB", KargaAttachKind.Image, "image/png", byteArrayOf(1, 2, 3))
        runCurrent()
        assertEquals("the picture goes up at once on an idle chat", before + 1, h.frames("image.attach_bytes").size)
        h.transport.answerLatest("image.attach_bytes", staged(path))
        settle()
        val tile = controller.state.value.staged.last()
        assertEquals(KargaAttachState.Ready, tile.attachment.state)
        assertEquals(path, tile.path)
    }

    /** The `attachments` of the newest `prompt.submit`, as `[{path, mime}]`. */
    private fun Harness.named(): List<String> = params("prompt.submit").getValue("attachments").jsonArray.map { element ->
        val item = element.jsonObject
        "${item.getValue("mime").jsonPrimitive.content} ${item.getValue("path").jsonPrimitive.content}"
    }

    /** The message is admitted as the turn that starts next, and the reply ends. */
    private fun TestScope.answered(h: Harness, userRow: String = "") {
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"$userRow}""")
        settle()
    }

    @Test
    fun `describe goes out once per socket, before the first picture, and names no bot`() = wired { h ->
        val controller = openChat(h)
        val from = h.transport.sent.size
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        attached(h, controller, "two.png", "/home/user/cache/images/upload-2.png")
        assertEquals("once, before the first picture, and the pictures name the bot of the chat", listOf("runtime.describe", "image.attach_bytes", "image.attach_bytes"), h.calls(from))
        val describe = h.frames("runtime.describe").single()
        assertFalse("the gateway's own frame: no bot on it, as `ping` takes none", describe.toString().contains("profile"))
        assertEquals("""{"jsonrpc":"2.0","id":4,"method":"runtime.describe"}""", h.transport.sent[from])
        assertTrue("the pictures name the bot their chat is in", h.frames("image.attach_bytes").first().toString().contains("\"profile\":\"ops\""))

        // a new socket says it again, once, before its first picture
        h.drop()
        h.back(this, plainRows)
        val back = h.transport.sent.size
        attached(h, controller, "three.png", "/home/user/cache/images/upload-3.png")
        assertEquals(2, h.frames("runtime.describe").size)
        assertEquals(listOf("runtime.describe", "image.attach_bytes"), h.calls(back))
    }

    @Test
    fun `a refused describe is logged alone, and the picture still goes with its message`() = wired { h ->
        val controller = openChat(h)
        controller.addAttachment("one.png", "1 KB", KargaAttachKind.Image, "image/png", byteArrayOf(1, 2, 3))
        runCurrent()
        h.transport.refuseLatest("runtime.describe", 4001, "invalid_params", INVALID_PARAMS)
        runCurrent()
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
        settle()
        assertTrue("the socket is up as before", h.client.status.value is TransportStatus.Online)
        assertEquals(KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)

        controller.edit("see this")
        controller.send()
        runCurrent()
        assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), h.named())
        answered(h)
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
    }

    @Test
    fun `a picture, the socket lost, then the message, one picture named, uploaded once`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        attached(h, controller, "kept.png", "/home/user/cache/images/upload-2.png")

        h.drop()
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertEquals("nothing goes out while the socket is down", 0, h.frames("prompt.submit").size)
        assertTrue(controller.state.value.unsent)

        h.back(this, plainRows)
        assertEquals("one picture is named, the one that is up", listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
        assertEquals("uploaded once: a picture the server keeps is named from any socket, not put up again", 2, h.frames("image.attach_bytes").size)
        assertFalse("the key is the list, and nothing else", h.params("prompt.submit").containsKey("queued"))
        answered(h)
        assertEquals(Submission(controller.state.value.turns.last().submission!!.id, admitted = true), controller.state.value.turns.last().submission)
    }

    @Test
    fun `a picture removed on an idle chat is forgotten on the phone alone, and a plain message names none`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        assertEquals("no word to the server", emptyList<JsonObject>(), h.frames("image.detach"))
        assertNull("and no line about it", controller.state.value.composerNote)

        controller.edit("plain")
        controller.send()
        runCurrent()
        assertFalse("a message without pictures carries no key: Hermes refuses an empty list", h.params("prompt.submit").containsKey("attachments"))
        answered(h)
        assertEquals("plain", controller.state.value.turns.last().prompt)
    }

    @Test
    fun `two messages with a picture each, the second waiting, each names its own`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("first")
        controller.send()
        runCurrent()
        assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), h.named())

        // the second is typed while the first runs: its picture stays on the phone until its own message goes
        controller.addAttachment("two.png", "1 KB", KargaAttachKind.Image, "image/png", byteArrayOf(4, 5, 6))
        runCurrent()
        assertEquals("nothing goes up while a reply runs", 1, h.frames("image.attach_bytes").size)
        controller.edit("second")
        controller.send()
        runCurrent()
        assertEquals(listOf("second"), controller.state.value.waiting.map { it.text })
        assertEquals(1, h.frames("prompt.submit").size)

        answered(h)
        h.transport.frame(start("rt-1", 20, "t20"))
        h.transport.frame(delta("rt-1", 21, "One"))
        h.transport.frame(complete("rt-1", 22))
        runCurrent()
        assertEquals("the second picture goes up for the second message alone, now", 2, h.frames("image.attach_bytes").size)
        assertEquals(1, h.frames("prompt.submit").size)
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        assertEquals(2, h.frames("prompt.submit").size)
        assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
        assertEquals("first", h.frames("prompt.submit")[0].getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("second", h.frames("prompt.submit")[1].getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(listOf("Hi", "first", "second"), controller.state.value.turns.map { it.prompt })
        answered(h)
    }

    @Test
    fun `a repeat names the same list`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        val first = h.params("prompt.submit")
        val id = first.getValue("submission_id").jsonPrimitive.content
        h.drop()
        h.back(this, plainRows)
        advanceTimeBy(300)
        runCurrent()
        val again = h.frames("prompt.submit")
        assertEquals("sent again, once", 2, again.size)
        assertEquals("under the same id", id, again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        assertEquals(first.getValue("attachments"), again.last().getValue("params").jsonObject.getValue("attachments"))
        assertEquals("and nothing goes up again", 1, h.frames("image.attach_bytes").size)
        // the repeat is answered with the admission of the first, which started meanwhile: the rows are read once, and the turn is the phone's own
        answered(h)
        h.transport.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":2,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"}],"running":true,"info":{},"inflight":{"user":"see this","assistant":"","streaming":true}}""")
        settle()
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
    }

    @Test
    fun `a path the server no longer has is uploaded again once, and the message goes again under its id`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content

        h.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
        runCurrent()
        assertEquals("the bytes go up once more", 2, h.frames("image.attach_bytes").size)
        assertEquals("the same bytes", h.frames("image.attach_bytes")[0].getValue("params").jsonObject.getValue("content_base64"),
            h.frames("image.attach_bytes")[1].getValue("params").jsonObject.getValue("content_base64"))
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-9.png"))
        runCurrent()
        val again = h.frames("prompt.submit")
        assertEquals("and the message goes again, once", 2, again.size)
        assertEquals("under the same id", id, again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        assertEquals(listOf("image/png /home/user/cache/images/upload-9.png"), h.named())
        assertEquals("the message is still the outbox's, one entry", id, h.entries().single().id)

        answered(h)
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
        assertEquals("the one bubble", listOf("Hi", "see this"), controller.state.value.turns.map { it.prompt })
        assertTrue("the bytes are let go once Hermes has the message", controller.state.value.turns.last().staged.single().held == null)
        assertEquals("and the tile is still the picture's", listOf("one.png"), controller.state.value.turns.last().attachments.map { it.name })
    }

    @Test
    fun `a second refusal ends the turn as failed, with its text and its pictures`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content

        h.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
        runCurrent()
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-9.png"))
        runCurrent()
        h.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
        settle()

        val turn = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Failed, turn.status)
        assertEquals("invalid_params", turn.failure)
        assertEquals("see this", turn.prompt)
        assertEquals(listOf("one.png"), turn.attachments.map { it.name })
        assertEquals("asked twice, and no more", 2, h.frames("prompt.submit").size)
        assertEquals(2, h.frames("image.attach_bytes").size)
        assertTrue("nothing is owed for it", h.entries().isEmpty())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, h.frames("prompt.submit").size)
        assertEquals(id, turn.sentAs)
    }

    @Test
    fun `a picture with no bytes left is not uploaded again, and the refusal stands`() = wired { h ->
        // a run before: the message left the phone, and the app stopped before any answer
        h.outbox.put(OutboundMessage(id = "sub-4", chat = "stored-1", server = "192.0.2.10", bot = "ops", wire = "see this", shown = "see this", state = OutboundMessage.State.Sent, created = 1L,
            items = listOf(com.karga.android.net.OutboundItem("one.png", "1 KB", "Image", path = "/home/user/cache/images/upload-1.png", mime = "image/png"))))
        val controller = openChat(h)
        assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), h.named())

        h.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
        settle()
        assertEquals("nothing can go up for it", 0, h.frames("image.attach_bytes").size)
        assertEquals(TypedChatTurn.Status.Failed, controller.state.value.turns.last().status)
        assertEquals("see this", controller.state.value.turns.last().prompt)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `invalid_params on a message without pictures is a refusal as before`() = wired { h ->
        val controller = openChat(h)
        controller.edit("plain")
        controller.send()
        runCurrent()
        h.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
        settle()
        assertEquals(TypedChatTurn.Status.Failed, controller.state.value.turns.last().status)
        assertEquals("asked once", 1, h.frames("prompt.submit").size)
        assertEquals(emptyList<JsonObject>(), h.frames("image.attach_bytes"))
    }

    @Test
    fun `a refusal in other words is not read as a lost path`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        h.transport.refuseLatest("prompt.submit", 4001, "queue_full", """{"reason":"queue_full"}""")
        settle()
        assertEquals(TypedChatTurn.Status.Failed, controller.state.value.turns.last().status)
        assertEquals("queue_full", controller.state.value.turns.last().failure)
        assertEquals("asked once, nothing uploaded again", 1, h.frames("image.attach_bytes").size)
    }

    @Test
    fun `a message that goes into a new chat because the old one is gone uploads its pictures there first`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content

        h.transport.refuseLatest("prompt.submit", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        h.transport.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        val from = h.transport.sent.size
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"session.create\"") }, """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""))
        runCurrent()
        assertEquals("the pictures go up in the new chat first, before its prompt", listOf("image.attach_bytes"), h.calls(from))
        assertEquals(listOf("rt-1", "rt-9"), h.frames("image.attach_bytes").map { it.getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content })
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-9.png"))
        runCurrent()
        assertEquals(listOf("image.attach_bytes", "prompt.submit"), h.calls(from))
        val again = h.frames("prompt.submit").last().getValue("params").jsonObject
        assertEquals("rt-9", again.getValue("session_id").jsonPrimitive.content)
        assertEquals("a new message there, under a new id", true, again.getValue("submission_id").jsonPrimitive.content != id)
        assertEquals(listOf("image/png /home/user/cache/images/upload-9.png"), h.named())
        answered(h)
        assertEquals(KargaChatCopy.CHAT_GONE_NEW_CHAT, controller.state.value.composerNote)
    }

    @Test
    fun `a restart with a Sent picture message sends it again under its id with the same list`() = runTest {
        val outbox = InMemoryMessageOutbox()
        val before = Harness(this, outbox)
        before.start()
        before.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val first = TypedChatController(before.port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        first.loadHistory()
        repeat(4) { runCurrent() }
        before.transport.frame(TestFrames.respondTo(before.transport.sent.first { Regex("\"id\":2[,}]").containsMatchIn(it) }, plainRows))
        before.transport.frame(TestFrames.respondTo(before.transport.sent.first { Regex("\"id\":3[,}]").containsMatchIn(it) }, plainRows))
        repeat(4) { runCurrent() }
        first.addAttachment("one.png", "1 KB", KargaAttachKind.Image, "image/png", byteArrayOf(1, 2, 3))
        runCurrent()
        before.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
        repeat(4) { runCurrent() }
        first.edit("see this")
        first.send()
        runCurrent()
        val id = first.state.value.turns.last().submission!!.id
        // the app stops before any answer
        before.client.stop()
        runCurrent()
        val entry = outbox.all().single()
        assertEquals(OutboundMessage.State.Sent, entry.state)
        assertEquals("the entry keeps where the server keeps each picture, and its type", "/home/user/cache/images/upload-1.png", entry.items.single().path)
        assertEquals("image/png", entry.items.single().mime)

        val again = Harness(this, outbox)
        again.start()
        try {
            // the run after opens the chat by its stored id, as the drawer does
            val controller = TypedChatController(again.port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
            assertTrue(controller.openChat("stored-1"))
            runCurrent()
            repeat(2) {
                again.transport.answerLatest("session.resume", plainRows)
                repeat(4) { runCurrent() }
            }
            assertEquals("the message goes again under its id, with the same list", 1, again.frames("prompt.submit").size)
            val params = again.params("prompt.submit")
            assertEquals(id, params.getValue("submission_id").jsonPrimitive.content)
            assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), again.named())
            assertEquals("the bytes are not needed: nothing goes up, and the socket need not say it names attachments", 0, again.frames("image.attach_bytes").size)
            assertEquals(emptyList<JsonObject>(), again.frames("runtime.describe"))
            assertEquals("the tile is the picture's", "/home/user/cache/images/upload-1.png", controller.state.value.turns.last().staged.single().path)
            again.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"}""")
            repeat(4) { runCurrent() }
            // a repeat's answer reads the rows once, as before: the turn that runs is the phone's own
            again.transport.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":1,"messages":[{"role":"user","text":"see this"}],"running":true,"info":{},"inflight":{"user":"see this","assistant":"","streaming":true}}""")
            repeat(4) { runCurrent() }
            assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        } finally {
            again.client.stop()
            runCurrent()
        }
    }

    @Test
    fun `on the older wire nothing changes`() = wired(authority = false) { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        assertEquals("the older gateway knows no `runtime.describe`", emptyList<JsonObject>(), h.frames("runtime.describe"))

        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        h.transport.answerLatest("image.detach", """{"detached":true,"count":0}""")
        settle()
        assertEquals("the cross takes the picture off the server, and says so", 1, h.frames("image.detach").size)
        assertEquals(KargaChatCopy.ATTACH_REMOVED, controller.state.value.composerNote)

        attached(h, controller, "two.png", "/home/user/cache/images/upload-2.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertFalse("the server hands what it holds to the next prompt: the frame names nothing", h.params("prompt.submit").containsKey("attachments"))
        assertFalse(h.params("prompt.submit").containsKey("submission_id"))
        // the entry is the outbox's, and the older wire sends nothing again with a picture: it comes back marked, as before
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), h.port.held().single().message.staged.single().attachment.state)
        answered(h, userRow = ""","user_row_id":5""")
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
    }

    @Test
    fun `a Retry under the id names the turn's own pictures, and what is staged now stays the next message's`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        controller.stop()
        settle()
        val stopped = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Interrupted, stopped.status)
        assertEquals(Submission(stopped.submission!!.id, admitted = false), stopped.submission)
        // for the next message meanwhile: a picture of its own, and text
        attached(h, controller, "two.png", "/home/user/cache/images/upload-2.png")
        controller.edit("next")
        val from = h.transport.sent.size

        controller.retry()
        settle()

        val again = h.params("prompt.submit")
        assertEquals("under the same id", stopped.submission!!.id, again.getValue("submission_id").jsonPrimitive.content)
        assertEquals("the same list as before, and nothing of what is staged now", listOf("image/png /home/user/cache/images/upload-1.png"), h.named())
        assertEquals(listOf("prompt.submit"), h.calls(from))
        assertEquals(listOf("Hi", "see this", "see this"), controller.state.value.turns.map { it.prompt })
        assertEquals("the composer's text and picture are the next message's", "next", controller.state.value.draft)
        assertEquals(listOf("two.png"), controller.state.value.staged.map { it.attachment.name })
        assertNotNull(controller.state.value.staged.single().held)

        // the answer to the repeat is the admission; the rows are read once, and name the turn the phone's own
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"}""")
        settle()
        h.transport.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":3,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"see this"}],"running":true,"info":{},"inflight":{"user":"see this","assistant":"","streaming":true}}""")
        settle()
        assertEquals(Submission(stopped.submission!!.id, admitted = true), controller.state.value.turns.last().submission)
    }

    @Test
    fun `a Retry of a turn Hermes had, whose picture the server no longer holds, ends as failed with its tile marked, since no bytes are left`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        controller.edit("see this")
        controller.send()
        runCurrent()
        answered(h)
        h.transport.frame(start("rt-1", 20, "turn-1"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        val over = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Complete, over.status)
        assertNull("the bytes went when Hermes had the message", over.staged.single().held)
        assertEquals("its place on the server stays, for a Retry of it", "/home/user/cache/images/upload-1.png", over.staged.single().path)

        val from = h.transport.sent.size
        controller.retry()
        settle()
        val again = h.params("prompt.submit")
        assertNotEquals("a new message, a new id", over.sentAs, again.getValue("submission_id").jsonPrimitive.content)
        assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), h.named())
        assertEquals("nothing can go up again: the bytes are gone", 1, h.frames("image.attach_bytes").size)

        // the server no longer has the path: the refusal stands
        h.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
        settle()
        assertEquals(listOf("prompt.submit"), h.calls(from))
        val failed = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Failed, failed.status)
        assertEquals("its text is kept", "see this", failed.prompt)
        assertEquals("the tile says to attach it again", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), failed.attachments.single().state)
    }

    private companion object {
        /** The calls these tests read, in the order the wire shows them. */
        val CALLS = listOf("runtime.describe", "image.attach_bytes", "image.detach", "session.create", "session.resume", "prompt.submit")
    }
}
