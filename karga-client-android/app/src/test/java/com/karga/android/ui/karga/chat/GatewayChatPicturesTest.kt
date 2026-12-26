package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.BotRouting
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.FileMessageOutbox
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemorySentImageStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboundMessage
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ATTACH_FAILED_REASON
import com.karga.android.ui.chat.HeldAttachment
import com.karga.android.ui.chat.Submission
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaChatCopy
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertArrayEquals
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

    /**
     * The chat port over a scripted socket, as Hermes 1.0 answers when [sessionAuthority] is set, on another bot's chat; with
     * [pictures], the store the pictures of the phone's own messages are kept in by their row (BL-12).
     */
    private class Harness(val scope: TestScope, val outbox: MessageOutbox = InMemoryMessageOutbox(), val pictures: InMemorySentImageStore? = null) {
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

        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, sentPictures = pictures, outbox = outbox, server = { "192.0.2.10" }, profile = { "ops" }, onDefaultBot = { false })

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
    fun `a message with a picture on the server and one on the phone that goes into a new chat puts both up again there, the first from its bytes`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        // the second is added with the socket down: on the phone, with its bytes
        h.drop()
        offlinePicture(controller, "two.png")
        h.back(this, plainRows)
        settle()
        controller.edit("see this")
        controller.send()
        settle()
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        assertEquals(
            "the first attempt names the one on the server and the one put up now",
            listOf("image/png /home/user/cache/images/upload-1.png", "image/png /home/user/cache/images/upload-2.png"),
            h.named(),
        )
        val id = h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content

        h.transport.refuseLatest("prompt.submit", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        h.transport.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        val from = h.transport.sent.size
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"session.create\"") }, """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""))
        runCurrent()
        assertEquals("the one that was on the server goes up in the new chat first", listOf("image.attach_bytes"), h.calls(from))
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-9.png"))
        runCurrent()
        assertEquals("then the one that was on the phone", listOf("image.attach_bytes", "image.attach_bytes"), h.calls(from))
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-10.png"))
        runCurrent()
        assertEquals("each once, and nothing by its old path: then the prompt", listOf("image.attach_bytes", "image.attach_bytes", "prompt.submit"), h.calls(from))
        val put = h.frames("image.attach_bytes").drop(2)
        assertEquals(listOf("one.png", "two.png"), put.map { it.getValue("params").jsonObject.getValue("filename").jsonPrimitive.content })
        assertEquals("both in the new chat", listOf("rt-9", "rt-9"), put.map { it.getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content })
        val again = h.frames("prompt.submit").last().getValue("params").jsonObject
        assertEquals("rt-9", again.getValue("session_id").jsonPrimitive.content)
        assertEquals("a new message there, under a new id", true, again.getValue("submission_id").jsonPrimitive.content != id)
        assertEquals(listOf("image/png /home/user/cache/images/upload-9.png", "image/png /home/user/cache/images/upload-10.png"), h.named())
        answered(h)
        assertEquals(KargaChatCopy.CHAT_GONE_NEW_CHAT, controller.state.value.composerNote)
        assertEquals(
            "the turn holds both its pictures still",
            listOf("one.png", "two.png"),
            controller.state.value.turns.last().attachments.map { it.name },
        )
        assertTrue("Hermes has it: nothing is kept", h.entries().isEmpty())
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

    /** The run after opens the stored chat as the drawer does, and the server holds [plainRows], nothing running. */
    private suspend fun TestScope.openedAgain(again: Harness): TypedChatController {
        val controller = TypedChatController(again.port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        assertTrue(controller.openChat("stored-1"))
        runCurrent()
        repeat(2) {
            again.transport.answerLatest("session.resume", plainRows)
            repeat(4) { runCurrent() }
        }
        return controller
    }

    /** The run before, on [before]: the chat is open, a reply runs, and a message with a picture waits behind it, its picture on the phone. */
    private suspend fun TestScope.waitingBehindReply(before: Harness): Pair<TypedChatController, String> {
        val first = openChat(before)
        first.edit("look")
        first.send()
        settle()
        answered(before)
        before.transport.frame(start("rt-1", 20, "t20"))
        before.transport.frame(delta("rt-1", 21, "Working"))
        runCurrent()
        assertEquals(TypedChatTurn.Status.Sending, first.state.value.turns.last().status)
        first.addAttachment("one.png", "3 B", KargaAttachKind.Image, "image/png", byteArrayOf(1, 2, 3))
        runCurrent()
        assertEquals("the picture stays on the phone while the reply runs", 0, before.frames("image.attach_bytes").size)
        first.edit("see this")
        first.send()
        runCurrent()
        return first to first.state.value.waiting.single().id
    }

    private fun keptPictures(dir: File) = File(dir, FileMessageOutbox.PICTURES).listFiles().orEmpty().map { it.name }.toSet()

    @Test
    fun `a restart with a Sent picture message sends it again under its id, and a path the server no longer has is uploaded again from its file`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Harness(this, outbox)
            before.start()
            val first = openChat(before)
            first.addAttachment("one.png", "3 B", KargaAttachKind.Image, "image/png", byteArrayOf(1, 2, 3))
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
            assertEquals("the entry names the file that keeps the picture's bytes, beside its place on the server", "/home/user/cache/images/upload-1.png" to "$id-0", entry.items.single().path to entry.items.single().file)
            assertArrayEquals(byteArrayOf(1, 2, 3), File(File(dir, FileMessageOutbox.PICTURES), "$id-0").readBytes())

            val again = Harness(this, outbox)
            again.start()
            try {
                val controller = openedAgain(again)
                assertEquals("the message goes again under its id, with the same list", 1, again.frames("prompt.submit").size)
                assertEquals(id, again.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
                assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), again.named())
                assertEquals("nothing goes up while the server has the path", 0, again.frames("image.attach_bytes").size)
                assertEquals("the socket need not say it names attachments", emptyList<JsonObject>(), again.frames("runtime.describe"))
                assertEquals("the tile is the picture's", "/home/user/cache/images/upload-1.png", controller.state.value.turns.last().staged.single().path)

                // the server no longer has the path: the bytes are read from the file, and go up once more
                again.transport.refuseLatest("prompt.submit", 4001, "invalid_params", INVALID_PARAMS)
                runCurrent()
                assertEquals(1, again.frames("image.attach_bytes").size)
                assertEquals("the same bytes as before the restart", before.frames("image.attach_bytes").single().getValue("params").jsonObject.getValue("content_base64"),
                    again.frames("image.attach_bytes").single().getValue("params").jsonObject.getValue("content_base64"))
                again.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-9.png"))
                runCurrent()
                assertEquals("and the message goes again, once", 2, again.frames("prompt.submit").size)
                assertEquals(id, again.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
                assertEquals(listOf("image/png /home/user/cache/images/upload-9.png"), again.named())
                answered(again)
                // a repeat's answer reads the rows once: the turn that runs is the phone's own, and Hermes has the message
                again.transport.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":1,"messages":[{"role":"user","text":"see this"}],"running":true,"info":{},"inflight":{"user":"see this","assistant":"","streaming":true}}""")
                settle()
                assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
                assertTrue("Hermes has the message: its file went with its entry", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
            } finally {
                again.client.stop()
                runCurrent()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a restart with a waiting picture message sends it once, with its picture put up from its file`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Harness(this, outbox)
            before.start()
            val (_, id) = waitingBehindReply(before)
            // the app stops before the reply ended
            before.client.stop()
            runCurrent()
            val entry = outbox.all().single { it.id == id }
            assertEquals(OutboundMessage.State.Waiting, entry.state)
            assertEquals("the entry names the file that keeps the picture's bytes", "$id-0", entry.items.single().file)

            val again = Harness(this, outbox)
            again.start()
            try {
                val controller = openedAgain(again)
                assertEquals("put up once, from the file, right before its message", 1, again.frames("image.attach_bytes").size)
                again.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
                runCurrent()
                assertEquals(1, again.frames("prompt.submit").size)
                val params = again.params("prompt.submit")
                assertEquals("under the id it waited with", id, params.getValue("submission_id").jsonPrimitive.content)
                assertEquals("see this", params.getValue("text").jsonPrimitive.content)
                assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), again.named())
                assertEquals(listOf("see this"), controller.state.value.turns.map { it.prompt }.dropWhile { it != "see this" })
                answered(again)
                assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
                assertEquals("sent once", 1, again.frames("prompt.submit").size)
                assertTrue("Hermes has the message: nothing is kept of it", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
            } finally {
                again.client.stop()
                runCurrent()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `on the older wire a restart sends a waiting picture message once, uploaded from its file, and a sent one stays as today`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        val runs = mutableListOf<Harness>()
        fun older(outbox: MessageOutbox): Harness = Harness(this, outbox).also { run ->
            run.sessionAuthority = false
            runs += run
            run.start()
        }
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = older(outbox)
            val (_, id) = waitingBehindReply(before)
            // the app stops there and then: nothing more of this run (its socket stays up here, so the reply still runs)
            assertEquals("kept on the older wire too: the picture goes up when its message goes", "$id-0", outbox.all().single().items.single().file)

            val again = older(outbox)
            openedAgain(again)
            assertEquals(1, again.frames("image.attach_bytes").size)
            again.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
            runCurrent()
            val params = again.params("prompt.submit")
            assertEquals("see this", params.getValue("text").jsonPrimitive.content)
            assertFalse("the older wire's frame, as before", params.containsKey("attachments") || params.containsKey("submission_id"))
            answered(again, userRow = ""","user_row_id":5""")
            assertTrue("Hermes has it: the entry goes, and the file that kept its picture with it", outbox.all().isEmpty() && keptPictures(dir).isEmpty())

            // a message that left on the older wire before any answer: its picture was up already, and no bytes were kept
            val sent = older(outbox)
            val second = openChat(sent)
            second.addAttachment("two.png", "3 B", KargaAttachKind.Image, "image/png", byteArrayOf(4, 5, 6))
            runCurrent()
            sent.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-5.png"))
            settle()
            second.edit("and this")
            second.send()
            runCurrent()
            assertEquals(1, sent.frames("prompt.submit").size)
            // the app stops before any answer: nothing more of this run
            val left = outbox.all().single()
            assertEquals(OutboundMessage.State.Sent, left.state)
            assertNull("no bytes are kept for a picture that is up, on that wire", left.items.single().file)

            val later = older(outbox)
            val controller = openedAgain(later)
            assertEquals("nothing is sent again on its own there, as before", 0, later.frames("prompt.submit").size)
            assertEquals("and its tile says to attach it again", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), controller.state.value.turns.last().attachments.single().state)
            assertTrue("its entry left, with nothing kept", outbox.all().isEmpty())
        } finally {
            runs.forEach { it.client.stop() }
            runCurrent()
            dir.deleteRecursively()
        }
    }

    /** A picture added with the socket down: on the phone, Ready with its bytes, at once, and nothing asked of the server (BL-12). */
    private fun TestScope.offlinePicture(controller: TypedChatController, name: String = "one.png") {
        controller.addAttachment(name, "1 KB", KargaAttachKind.Image, "image/png", byteArrayOf(1, 2, 3))
        runCurrent()
        val tile = controller.state.value.staged.last()
        assertEquals("$name stays on the phone, Ready, at once", KargaAttachState.Ready, tile.attachment.state)
        assertNotNull("with its bytes", tile.held)
        assertNull("and nothing is up", tile.path)
        assertNull("no line is shown", controller.state.value.composerNote)
    }

    /** The run on [h]: a reply ends over a message with a picture that waits behind it; the message's turn is there, and is still putting its picture up. */
    private suspend fun TestScope.puttingUp(h: Harness): Pair<TypedChatController, String> {
        val (controller, id) = waitingBehindReply(h)
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("the turn is there at once, with its picture", "see this", controller.state.value.turns.last().prompt)
        assertEquals(listOf("one.png"), controller.state.value.turns.last().attachments.map { it.name })
        assertEquals("the picture goes up inside its send, and the prompt waits for it", 1, h.frames("image.attach_bytes").size)
        assertEquals(1, h.frames("prompt.submit").size)
        return controller to id
    }

    /** The order of the wire's calls from the first picture put up on: what a send does with a picture that is not up. */
    private fun Harness.fromThePicture(): List<String> = calls().dropWhile { it != "image.attach_bytes" }

    /** An outbox on disk whose [put] waits for [gate] when it is set: a message's being kept takes as long as the test wants. */
    private class GatedOutbox(val dir: File, val inner: FileMessageOutbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)) : MessageOutbox by inner {
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun put(entry: OutboundMessage, held: List<HeldAttachment?>) {
            gate?.await()
            inner.put(entry, held)
        }
    }

    /** `session.resume`'s answer as the repeat of "see this" reads it: the turn that runs is the phone's own, with its text so far. */
    private val seeThisRunning = """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":2,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"}],"running":true,"info":{},"inflight":{"user":"see this","assistant":"","streaming":true}}"""

    @Test
    fun `a picture added with no network stays on the phone, Ready with its bytes, and nothing is asked`() = wired { h ->
        val controller = openChat(h)
        h.drop()
        val from = h.transport.sent.size
        offlinePicture(controller)
        assertEquals("no frame goes out for it", from, h.transport.sent.size)
    }

    @Test
    fun `Send takes it with its message, the turn there at once and not sent yet, its entry and file kept before anything goes, and it goes up right before the submit that names it`() = runTest {
        val dir = Files.createTempDirectory("karga-offline").toFile()
        val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
        val h = Harness(this, outbox)
        h.start()
        try {
            val controller = openChat(h)
            h.drop()
            offlinePicture(controller)
            controller.edit("see this")
            val from = h.transport.sent.size
            controller.send()
            settle()

            val turn = controller.state.value.turns.last()
            assertEquals("the turn is there at once, with its picture", listOf("Hi", "see this"), controller.state.value.turns.map { it.prompt })
            assertEquals(listOf("one.png"), turn.attachments.map { it.name })
            assertTrue("and says the message has not left the phone", controller.state.value.unsent)
            assertEquals("nothing goes out while the socket is down", from, h.transport.sent.size)
            assertEquals(OutboundMessage.State.Waiting, outbox.of("stored-1").single().state)
            assertEquals("its picture's file is kept before anything goes", setOf("${turn.submission!!.id}-0"), keptPictures(dir))

            h.back(this, plainRows)
            settle()
            assertEquals("put up first, and the prompt waits for it", listOf("image.attach_bytes"), h.fromThePicture())
            assertEquals("the same bytes", "AQID", h.params("image.attach_bytes").getValue("content_base64").jsonPrimitive.content)
            h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
            settle()
            assertEquals("then named, right after", listOf("image.attach_bytes", "prompt.submit"), h.fromThePicture())
            assertEquals(turn.submission!!.id, h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
            assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), h.named())
            answered(h)
            assertEquals(Submission(turn.submission!!.id, admitted = true), controller.state.value.turns.last().submission)
            assertTrue("Hermes has it: the entry and its file leave", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
        } finally {
            h.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a connection lost after the picture went up and before the submit was answered does both again under the same id`() = wired { h ->
        val controller = openChat(h)
        h.drop()
        offlinePicture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = controller.state.value.turns.last().submission!!.id

        h.back(this, plainRows)
        settle()
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
        settle()
        assertEquals(1, h.frames("prompt.submit").size)
        // the socket drops before the answer: the picture may or may not be named there
        h.drop()
        assertTrue("not ended as interrupted", controller.state.value.busy)

        // the second drop waits out a longer backoff than the first
        advanceTimeBy(1_000)
        runCurrent()
        h.back(this, plainRows)
        settle()
        assertEquals("put up again, once the socket is up", 2, h.frames("image.attach_bytes").size)
        assertEquals("the same bytes again", "AQID", h.params("image.attach_bytes").getValue("content_base64").jsonPrimitive.content)
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        val again = h.frames("prompt.submit")
        assertEquals("and submitted again", 2, again.size)
        assertEquals("under the same id", id, again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        assertEquals("naming the picture of this attempt", listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
        assertEquals("one entry still, the same message", id, h.entries().single().id)
        answered(h)
        h.transport.answerLatest("session.resume", seeThisRunning)
        settle()
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `a waiting message with a picture is not given back for a lost connection, its turn there and not sent yet, and it goes when the connection is back`() = runTest {
        val dir = Files.createTempDirectory("karga-lost").toFile()
        val outbox = GatedOutbox(dir)
        val h = Harness(this, outbox)
        h.start()
        try {
            val (controller, id) = waitingBehindReply(h)
            // the reply ends with the socket up, and the message's being kept is held until the socket is down
            val gate = CompletableDeferred<Unit>().also { outbox.gate = it }
            h.transport.frame(complete("rt-1", 22))
            runCurrent()
            h.drop()
            gate.complete(Unit)
            runCurrent()

            val turn = controller.state.value.turns.last()
            assertEquals("the turn is there, with its picture", "see this", turn.prompt)
            assertEquals(listOf("one.png"), turn.attachments.map { it.name })
            assertTrue("and says the message has not left the phone", controller.state.value.unsent)
            assertEquals(id, turn.submission?.id)
            assertEquals("not the composer's", "", controller.state.value.draft)
            assertTrue(controller.state.value.staged.isEmpty())
            assertNull("and no line about a picture", controller.state.value.composerNote)
            assertEquals(setOf("$id-0"), keptPictures(dir))

            // the socket dropped with events seen on it: the client asks for what came since, as at any reconnect
            h.back(this, plainRows)
            settle()
            h.transport.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 22, truncated = false))
            settle()
            assertEquals(1, h.frames("image.attach_bytes").size)
            h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
            settle()
            assertEquals(listOf("image/png /home/user/cache/images/upload-1.png"), h.named())
            answered(h)
            assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
            assertTrue("nothing is kept once Hermes has it", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
        } finally {
            h.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a picture the server refuses as its message goes sends nothing, the message back in the composer with the line, and its entry leaves`() = wired { h ->
        val controller = openChat(h)
        h.drop()
        offlinePicture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertEquals(1, h.entries().size)

        h.back(this, plainRows)
        settle()
        h.transport.refuseLatest("image.attach_bytes", -32602, "invalid params")
        settle()

        assertEquals("no prompt goes out for it", emptyList<JsonObject>(), h.frames("prompt.submit"))
        assertEquals("the turn does not stay", listOf("Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals("the message is back in the composer", "see this", controller.state.value.draft)
        val tile = controller.state.value.staged.single()
        assertEquals("one.png", tile.attachment.name)
        assertEquals("its tile is the failed-upload one", KargaAttachState.Failed(ATTACH_FAILED_REASON), tile.attachment.state)
        assertNull("nothing goes up for it again by itself", tile.held)
        assertEquals("with the line that says so", KargaChatCopy.ATTACH_FAILED_NOTE, controller.state.value.composerNote)
        assertTrue("and its entry leaves", h.entries().isEmpty())

        // the cross is how a person sends without it
        controller.removeAttachment(tile.id)
        controller.send()
        settle()
        assertEquals(1, h.frames("prompt.submit").size)
        assertFalse("a message without pictures carries no key", h.params("prompt.submit").containsKey("attachments"))
        answered(h)
    }

    @Test
    fun `a picture the server says it did not keep, as its message goes, sends nothing, as one it refused`() = wired { h ->
        val (controller, _) = puttingUp(h)
        h.transport.answerLatest("image.attach_bytes", """{"attached":false}""")
        settle()

        assertEquals("no prompt goes out for it", 1, h.frames("prompt.submit").size)
        assertEquals("the turn does not stay", listOf("Hi", "look"), controller.state.value.turns.map { it.prompt })
        assertEquals("the message is back in the composer", "see this", controller.state.value.draft)
        assertEquals(KargaAttachState.Failed(ATTACH_FAILED_REASON), controller.state.value.staged.single().attachment.state)
        assertEquals(KargaChatCopy.ATTACH_FAILED_NOTE, controller.state.value.composerNote)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `Edit on a message not sent yet gives its picture back Ready with its bytes, and its entry and file leave`() = runTest {
        val dir = Files.createTempDirectory("karga-edit").toFile()
        val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
        val h = Harness(this, outbox)
        h.start()
        try {
            val controller = openChat(h)
            h.drop()
            offlinePicture(controller)
            controller.edit("see this")
            controller.send()
            settle()
            assertEquals(setOf("${controller.state.value.turns.last().submission!!.id}-0"), keptPictures(dir))

            controller.takeBackUnsent()
            runCurrent()
            val tile = controller.state.value.staged.single()
            assertEquals(KargaAttachState.Ready, tile.attachment.state)
            assertNotNull("its bytes, still on the phone", tile.held)
            assertNull("nothing is up", tile.path)
            assertEquals("see this", controller.state.value.draft)
            assertTrue("nothing is kept of it", outbox.all().isEmpty() && keptPictures(dir).isEmpty())

            h.back(this, plainRows)
            settle()
            assertEquals("and nothing goes out for it again by itself", emptyList<JsonObject>(), h.frames("image.attach_bytes"))
            assertEquals(emptyList<JsonObject>(), h.frames("prompt.submit"))
        } finally {
            h.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `Stop during the upload sends nothing and keeps nothing, and Retry puts the picture up again under the same id`() = wired { h ->
        val (controller, id) = puttingUp(h)
        val from = h.transport.sent.size

        controller.stop()
        settle()
        val stopped = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Interrupted, stopped.status)
        assertEquals(Submission(id, admitted = false), stopped.submission)
        assertEquals("no prompt went out for it", emptyList<String>(), h.calls(from).filter { it == "prompt.submit" })
        assertTrue("and nothing is kept", h.entries().isEmpty())

        controller.retry()
        settle()
        assertEquals(listOf("image.attach_bytes"), h.calls(from))
        assertEquals("its bytes, again", "AQID", h.params("image.attach_bytes").getValue("content_base64").jsonPrimitive.content)
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        assertEquals(listOf("image.attach_bytes", "prompt.submit"), h.calls(from))
        assertEquals("under the same id", id, h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
        assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
        // a Retry under the id is a repeat (BL-11): the rows are read once after the admission, and name the turn the phone's own
        answered(h)
        h.transport.answerLatest("session.resume", seeThisRunning)
        settle()
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `a bot switch during the upload leaves the message its chat's, with its file, and that chat sends it once when it is opened again`() = runTest {
        val dir = Files.createTempDirectory("karga-switch").toFile()
        val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
        val h = Harness(this, outbox)
        h.start()
        try {
            val (controller, id) = puttingUp(h)
            assertEquals("kept before anything goes, and still", setOf("$id-0"), keptPictures(dir))

            controller.switchBot(null, "")
            runCurrent()
            assertTrue("nothing is on screen of it", controller.state.value.turns.isEmpty() && controller.state.value.waiting.isEmpty() && controller.state.value.staged.isEmpty())
            assertEquals("the message is still its chat's", OutboundMessage.State.Waiting, outbox.of("stored-1").single().state)
            assertEquals("with its file", setOf("$id-0"), keptPictures(dir))

            // the chat is opened again, as the drawer does
            assertTrue(controller.openChat("stored-1"))
            runCurrent()
            repeat(2) {
                h.transport.answerLatest("session.resume", plainRows)
                repeat(4) { runCurrent() }
            }
            assertEquals("sent once, as its chat opens", 2, h.frames("image.attach_bytes").size)
            assertEquals("the same bytes, from its file", "AQID", h.params("image.attach_bytes").getValue("content_base64").jsonPrimitive.content)
            h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
            repeat(4) { runCurrent() }
            assertEquals(2, h.frames("prompt.submit").size)
            assertEquals(id, h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
            assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
            answered(h)
            assertTrue("Hermes has it: nothing is kept", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
        } finally {
            h.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `New chat during the upload leaves the message its chat's, with its file, and the new chat shows nothing of it`() = runTest {
        val dir = Files.createTempDirectory("karga-new").toFile()
        val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
        val h = Harness(this, outbox)
        h.start()
        try {
            val (controller, id) = puttingUp(h)

            controller.newChat()
            runCurrent()
            assertTrue("the new chat shows nothing of it", controller.state.value.turns.isEmpty() && controller.state.value.waiting.isEmpty() && controller.state.value.staged.isEmpty())
            assertEquals(OutboundMessage.State.Waiting, outbox.of("stored-1").single().state)
            assertEquals(setOf("$id-0"), keptPictures(dir))
        } finally {
            h.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a restart during the upload sends the message once, with its picture from its file`() = runTest {
        val dir = Files.createTempDirectory("karga-restart").toFile()
        val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
        val before = Harness(this, outbox)
        before.start()
        val (_, id) = puttingUp(before)
        // the app stops while the picture is going up
        before.client.stop()
        runCurrent()
        assertEquals(OutboundMessage.State.Waiting, outbox.of("stored-1").single().state)
        assertEquals(setOf("$id-0"), keptPictures(dir))

        val again = Harness(this, outbox)
        again.start()
        try {
            openedAgain(again)
            assertEquals("sent once, as the chat opens", 1, again.frames("image.attach_bytes").size)
            assertEquals("the same bytes, from its file", "AQID", again.params("image.attach_bytes").getValue("content_base64").jsonPrimitive.content)
            again.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
            repeat(4) { runCurrent() }
            assertEquals(id, again.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
            assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), again.named())
            again.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"}""")
            repeat(4) { runCurrent() }
            assertTrue("Hermes has it: nothing is kept", again.entries().isEmpty() && keptPictures(dir).isEmpty())
        } finally {
            again.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `on the older wire a picture added with no network goes up on the session right before its prompt, and a lost answer ends the turn as today`() = wired(authority = false) { h ->
        val controller = openChat(h)
        h.drop()
        offlinePicture(controller)
        controller.edit("see this")
        val from = h.transport.sent.size
        controller.send()
        settle()
        assertTrue(controller.state.value.unsent)
        assertEquals("nothing goes out while the socket is down", from, h.transport.sent.size)

        h.back(this, plainRows)
        settle()
        assertEquals("put up on the session first, and the prompt waits for it", listOf("image.attach_bytes"), h.fromThePicture())
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
        settle()
        assertEquals("then the prompt", listOf("image.attach_bytes", "prompt.submit"), h.fromThePicture())
        assertFalse("the older wire's frame, as before", h.params("prompt.submit").containsKey("attachments") || h.params("prompt.submit").containsKey("submission_id"))
        // the socket drops before the answer: the turn ends as interrupted, as a lost answer does there
        h.drop()
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Interrupted, turn.status)
        assertNotNull("its picture is the phone's still, for a Retry", turn.staged.single().held)
        assertTrue("and nothing is owed for it", h.entries().isEmpty())

        // Retry is a new message there, as before: the picture goes up again with it (the second drop's backoff is the longer)
        advanceTimeBy(1_000)
        runCurrent()
        h.back(this, plainRows)
        settle()
        val again = h.transport.sent.size
        controller.retry()
        settle()
        // the lost send left its picture on the session, not knowing whether its prompt took it: that comes off first
        assertEquals("the picture the lost send left on the session comes off first", listOf("image.detach"), h.calls(again))
        h.transport.answerLatest("image.detach", """{"detached":true,"count":0}""")
        settle()
        assertEquals(listOf("image.detach", "image.attach_bytes"), h.calls(again))
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        assertEquals("and the new message's picture goes up, then its prompt", listOf("image.detach", "image.attach_bytes", "prompt.submit"), h.calls(again))
        assertEquals(2, h.frames("prompt.submit").size)
        assertFalse(h.params("prompt.submit").containsKey("submission_id"))
        answered(h, userRow = ""","user_row_id":5""")
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
    }

    @Test
    fun `on the older wire Stop during the upload takes the picture off the session before the next prompt there, and Retry puts it up again`() = wired(authority = false) { h ->
        val (controller, _) = puttingUp(h)
        controller.stop()
        settle()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)
        // the upload is not cut: its answer is waited for, so the server's place for the picture is known
        assertEquals("nothing more is asked of the stopped send", 1, h.frames("image.attach_bytes").size)
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
        settle()
        assertEquals("and its prompt never goes out", 1, h.frames("prompt.submit").size)
        val from = h.transport.sent.size

        controller.retry()
        settle()
        assertEquals("the picture the stopped send left on the session comes off first", listOf("image.detach"), h.calls(from))
        h.transport.answerLatest("image.detach", """{"detached":true,"count":0}""")
        settle()
        assertEquals(listOf("image.detach", "image.attach_bytes"), h.calls(from))
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        assertEquals(listOf("image.detach", "image.attach_bytes", "prompt.submit"), h.calls(from))
        assertFalse("a new message there, as before", h.params("prompt.submit").containsKey("submission_id"))
        answered(h, userRow = ""","user_row_id":5""")
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
    }

    @Test
    fun `a restart during the submit, with a picture the send put up itself, sends the message again under its id with the picture from its file`() = runTest {
        val dir = Files.createTempDirectory("karga-restart-submit").toFile()
        val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
        val before = Harness(this, outbox)
        before.start()
        val (_, id) = puttingUp(before)
        before.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
        settle()
        assertEquals("its prompt is out, and not yet answered", 2, before.frames("prompt.submit").size)
        // the app stops before any answer
        before.client.stop()
        runCurrent()
        val left = outbox.of("stored-1").single()
        assertEquals(OutboundMessage.State.Sent, left.state)
        assertNull("the entry knows no place on the server: the send keeps that to itself", left.items.single().path)
        assertEquals("and keeps the picture's file", "$id-0", left.items.single().file)

        val again = Harness(this, outbox)
        again.start()
        try {
            val controller = openedAgain(again)
            assertEquals("the picture goes up again from its file, for the message alone", 1, again.frames("image.attach_bytes").size)
            assertEquals("the same bytes", "AQID", again.params("image.attach_bytes").getValue("content_base64").jsonPrimitive.content)
            again.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
            repeat(4) { runCurrent() }
            assertEquals(listOf("image.attach_bytes", "prompt.submit"), again.calls().dropWhile { it != "image.attach_bytes" })
            assertEquals("under its id", id, again.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
            assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), again.named())
            again.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"}""")
            repeat(4) { runCurrent() }
            // a repeat's answer reads the rows once, as before
            again.transport.answerLatest("session.resume", takenAs(id))
            repeat(4) { runCurrent() }
            assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
            assertTrue("Hermes has it: nothing is kept", again.entries().isEmpty() && keptPictures(dir).isEmpty())
        } finally {
            again.client.stop()
            runCurrent()
            dir.deleteRecursively()
        }
    }

    /**
     * Where the message with its picture on the phone is when the person acts. [Upload] and [Submit] come with the socket
     * up from the start; the two after offline come as a message sent with the socket down goes once it is back, which is
     * where Edit is offered: all the while the message is not taken.
     */
    private enum class Moment { NoConnection, Upload, Submit, UploadAfterOffline, SubmitAfterOffline }

    /** What the person does meanwhile: takes the message back to edit it, stops the chat, opens a new chat or another bot's, leaving the message its chat's. */
    private enum class Act { Edit, Stop, NewChat, AnotherChat }

    /** The message "see this" with its picture on the phone, sent with the socket down: its turn is there and says so. */
    private suspend fun TestScope.sentOffline(h: Harness): Pair<TypedChatController, String> {
        val controller = openChat(h)
        h.drop()
        offlinePicture(controller)
        controller.edit("see this")
        controller.send()
        settle()
        assertTrue("the turn is there, and says the message has not left the phone", controller.state.value.unsent)
        return controller to controller.state.value.turns.last().submission!!.id
    }

    /** The chat at [moment]: "see this" sent with its picture on the phone and not yet taken by the server. The controller and the message's id. */
    private suspend fun TestScope.atMoment(h: Harness, moment: Moment): Pair<TypedChatController, String> = when (moment) {
        Moment.NoConnection -> sentOffline(h)
        Moment.Upload -> puttingUp(h)
        Moment.Submit -> {
            val (controller, id) = puttingUp(h)
            h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
            settle()
            assertEquals("its prompt is out, and not yet answered", 2, h.frames("prompt.submit").size)
            controller to id
        }
        Moment.UploadAfterOffline, Moment.SubmitAfterOffline -> {
            val (controller, id) = sentOffline(h)
            h.back(this, plainRows)
            settle()
            assertEquals("the socket is back, and its picture is going up", 1, h.frames("image.attach_bytes").size)
            if (moment == Moment.SubmitAfterOffline) {
                h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-1.png"))
                settle()
                assertEquals("its prompt is out, and not yet answered", 1, h.frames("prompt.submit").size)
            }
            controller to id
        }
    }

    /** `session.resume`'s answer as the repeat of "see this" reads it: the turn that runs is the phone's own, with its text so far, and its user row says which message it is. */
    private fun takenAs(id: String) =
        """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":3,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},""" +
            """{"role":"user","text":"see this","row_id":5,"display_metadata":{"submission_id":"$id"}}],"running":true,"info":{},"inflight":{"user":"see this","assistant":"","streaming":true}}"""

    @Test
    fun `Edit, Stop, New chat and another chat over a message with its picture not yet taken lose no picture, put none on another message, and leave no file`() = runTest {
        // the cells of BL-12's point 4 without a wire test of their own: the rest are above, one test each
        val cells = listOf(
            Act.Edit to Moment.UploadAfterOffline, Act.Edit to Moment.SubmitAfterOffline,
            Act.Stop to Moment.NoConnection, Act.Stop to Moment.Submit,
            Act.NewChat to Moment.NoConnection, Act.NewChat to Moment.Submit,
            Act.AnotherChat to Moment.NoConnection, Act.AnotherChat to Moment.Submit,
        )
        for ((act, moment) in cells) {
            val cell = "$act during $moment"
            val dir = Files.createTempDirectory("karga-cell").toFile()
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val h = Harness(this, outbox, InMemorySentImageStore())
            h.start()
            try {
                val (controller, id) = atMoment(h, moment)
                assertEquals("$cell: its picture's file is kept before anything goes", setOf("$id-0"), keptPictures(dir))
                val turnsBefore = controller.state.value.turns.map { it.prompt }.filter { it != "see this" }
                when (act) {
                    Act.Edit -> {
                        controller.takeBackUnsent()
                        runCurrent()
                    }
                    Act.Stop -> {
                        controller.stop()
                        settle()
                    }
                    Act.NewChat -> {
                        controller.newChat()
                        runCurrent()
                    }
                    Act.AnotherChat -> {
                        controller.switchBot(null, "")
                        runCurrent()
                    }
                }
                when (act) {
                    Act.Edit -> {
                        assertEquals("$cell: the turn does not stay", turnsBefore, controller.state.value.turns.map { it.prompt })
                        val tile = controller.state.value.staged.single()
                        assertEquals("$cell: the picture is the composer's, Ready", KargaAttachState.Ready, tile.attachment.state)
                        assertNotNull("$cell: with its bytes, still on the phone", tile.held)
                        assertNull("$cell: and nothing is up that a message would name", tile.path)
                        assertEquals("$cell: with its text", "see this", controller.state.value.draft)
                        assertTrue("$cell: nothing is kept of it", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
                    }
                    Act.Stop -> {
                        val stopped = controller.state.value.turns.last()
                        assertEquals("$cell: the turn is interrupted", TypedChatTurn.Status.Interrupted, stopped.status)
                        assertEquals(Submission(id, admitted = false), stopped.submission)
                        assertNotNull("$cell: its picture is the phone's still, for a Retry", stopped.staged.single().held)
                        assertTrue("$cell: nothing is kept of it", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
                    }
                    Act.NewChat, Act.AnotherChat -> {
                        val state = controller.state.value
                        assertTrue("$cell: nothing is on screen of it", state.turns.isEmpty() && state.waiting.isEmpty() && state.staged.isEmpty())
                        assertEquals(
                            "$cell: the message is still its chat's, Sent once its frame went out and Waiting before",
                            if (moment == Moment.Submit) OutboundMessage.State.Sent else OutboundMessage.State.Waiting,
                            outbox.of("stored-1").single().state,
                        )
                        assertEquals("$cell: with its file, and no other", setOf("$id-0"), keptPictures(dir))
                    }
                }
                if (moment == Moment.NoConnection) {
                    h.back(this, plainRows)
                    settle()
                }

                // its picture goes up once more, for its message: the entry of one that left while its picture was going up, or
                // its prompt was out, knows no place on the server (the send keeps that to itself), so it is put up again from its file
                val uploads = h.frames("image.attach_bytes").size
                val underItsId = act != Act.Edit
                when (act) {
                    Act.Edit -> {
                        controller.send()
                        settle()
                    }
                    Act.Stop -> {
                        controller.retry()
                        settle()
                    }
                    Act.NewChat, Act.AnotherChat -> {
                        // a message where the person went to names none of it
                        controller.edit("elsewhere")
                        controller.send()
                        runCurrent()
                        h.transport.frame(
                            TestFrames.respondTo(
                                h.transport.sent.last { it.contains("\"session.create\"") },
                                """{"session_id":"rt-7","stored_session_id":"stored-7","message_count":0,"messages":[],"info":{}}""",
                            ),
                        )
                        runCurrent()
                        assertFalse("$cell: a message in another chat names no picture of it", h.params("prompt.submit").containsKey("attachments"))
                        assertEquals("rt-7", h.params("prompt.submit").getValue("session_id").jsonPrimitive.content)
                        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"}""")
                        settle()
                        h.transport.frame(complete("rt-7", 1))
                        settle()
                        assertFalse("$cell: the reply there has ended", controller.state.value.busy)
                        // and its own chat is opened again, as the drawer does
                        assertTrue("$cell: its chat opens again", controller.openChat("stored-1"))
                        runCurrent()
                        repeat(2) {
                            h.transport.answerLatest("session.resume", plainRows)
                            settle()
                        }
                    }
                }
                assertEquals("$cell: its picture goes up once, for its message", uploads + 1, h.frames("image.attach_bytes").size)
                h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
                settle()
                assertEquals("$cell: and is named by its message, alone", listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
                val submit = h.params("prompt.submit")
                assertEquals("$cell: in its chat", "rt-1", submit.getValue("session_id").jsonPrimitive.content)
                val sentAs = submit.getValue("submission_id").jsonPrimitive.content
                if (underItsId) assertEquals("$cell: under its id", id, sentAs) else assertTrue("$cell: as the message typed again, under a new id", sentAs != id)
                // the turn on screen holds its picture as its message goes. What it shows after a repeat's rows are read is the
                // rows', with the thumbnails the send carried filed under its row: none with these bytes, which decode to no picture
                assertEquals("$cell: the turn holds its picture", listOf("one.png"), controller.state.value.turns.last().attachments.map { it.name })
                val admittedAt = h.transport.sent.size
                h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started"}""")
                settle()
                // a repeat under the id reads the rows once after its admission (BL-11): the turn that runs is the phone's own, and
                // its row says which message it is, so the pictures sent with it are filed under it
                if (h.transport.sent.drop(admittedAt).any { it.contains("\"session.resume\"") }) {
                    h.transport.answerLatest("session.resume", takenAs(sentAs))
                    settle()
                }
                val turn = controller.state.value.turns.last()
                assertEquals("$cell: Hermes has it", Submission(sentAs, admitted = true), turn.submission)
                assertTrue("$cell: nothing is kept: no entry, no file", outbox.all().isEmpty() && keptPictures(dir).isEmpty())
            } finally {
                h.client.stop()
                runCurrent()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `on the older wire a Retry sent while a stopped send still waits for its upload's answer is not held up for it`() = wired(authority = false) { h ->
        val (controller, _) = puttingUp(h)
        controller.stop()
        settle()
        val from = h.transport.sent.size

        controller.retry()
        settle()
        // the stopped send waits for its upload's answer to its end, to know the picture's place on the session; the next send
        // waits for nothing of it. What no answer has named yet cannot come off before this prompt, which takes it too
        assertEquals("the next send's upload goes out at once, behind no wait of the stopped one's", listOf("image.attach_bytes"), h.calls(from))
    }

    /** `session.resume`'s answer at an open, in Hermes' shape, for the chat [stored] as the server holds it under [session]. */
    private fun resumedAs(session: String, stored: String) =
        plainRows.replace("\"rt-1\"", "\"$session\"").replace("\"stored-1\"", "\"$stored\"")

    /** A file goes up in the open chat, and Hermes answers with the reference [ref] for it. */
    private fun TestScope.filed(h: Harness, controller: TypedChatController, name: String, ref: String) {
        val before = h.frames("file.attach").size
        controller.addAttachment(name, "12 KB", KargaAttachKind.File, "application/pdf", byteArrayOf(1, 2, 3))
        runCurrent()
        assertEquals("the file goes up at once on an idle chat", before + 1, h.frames("file.attach").size)
        h.transport.answerLatest("file.attach", """{"attached":true,"name":"$name","path":"/home/user/cache/attachments/$ref","ref_path":"attachments/$ref","ref_text":"@file:$ref","uploaded":true}""")
        settle()
        assertEquals("@file:$ref", controller.state.value.staged.last().ref)
    }

    /** The chat [stored], under [session] on the server, is opened from the drawer and read: its rows are answered, the join's too. */
    private fun TestScope.opened(h: Harness, controller: TypedChatController, stored: String, session: String) {
        assertTrue(controller.openChat(stored))
        runCurrent()
        repeat(2) {
            h.transport.answerLatest("session.resume", resumedAs(session, stored))
            settle()
        }
        assertFalse("the chat is on screen", controller.state.value.loadingChat)
    }

    /**
     * BL-63: a picture and a file staged in one chat go with the draft to another, on the wire of ids: the file goes up
     * again in the chat opened once it is open, and the picture inside its message's send there, named by its submit; the
     * chat before's next prompt names nothing of them and puts nothing up.
     */
    @Test
    fun `a picture and a file staged in one chat go with the draft to another, put up again there, and the chat before's next prompt takes neither`() = wired { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        filed(h, controller, "report.pdf", "report.pdf")
        controller.edit("see this")
        val from = h.transport.sent.size

        opened(h, controller, "stored-2", "rt-2")
        assertEquals("nothing is asked of the server for the chat before", emptyList<String>(), h.calls(from).filter { it != "session.resume" })
        assertEquals("the file goes up again in the chat opened, and only it", 2, h.frames("file.attach").size)
        assertEquals("rt-2", h.params("file.attach").getValue("session_id").jsonPrimitive.content)
        h.transport.answerLatest("file.attach", """{"attached":true,"name":"report.pdf","path":"/home/user/cache/attachments/report-2.pdf","ref_path":"attachments/report-2.pdf","ref_text":"@file:report-2.pdf","uploaded":true}""")
        settle()
        assertEquals("@file:report-2.pdf", controller.state.value.staged[1].ref)
        assertEquals("the picture is the phone's, with its bytes: nothing comes off the server", 0, h.frames("image.detach").size)
        assertNull(controller.state.value.staged[0].path)

        controller.send()
        runCurrent()
        assertEquals("the picture goes up inside its message, in that chat", 2, h.frames("image.attach_bytes").size)
        assertEquals("rt-2", h.params("image.attach_bytes").getValue("session_id").jsonPrimitive.content)
        h.transport.answerLatest("image.attach_bytes", staged("/home/user/cache/images/upload-2.png"))
        settle()
        val submit = h.params("prompt.submit")
        assertEquals("rt-2", submit.getValue("session_id").jsonPrimitive.content)
        assertEquals(listOf("image/png /home/user/cache/images/upload-2.png"), h.named())
        assertEquals("see this @file:report-2.pdf", submit.getValue("text").jsonPrimitive.content)
        answered(h)
        h.transport.frame(complete("rt-2", 1))
        settle()
        assertFalse(controller.state.value.busy)

        // back in the chat before, its next prompt takes nothing of them
        val again = h.transport.sent.size
        opened(h, controller, "stored-1", "rt-1")
        controller.edit("later")
        controller.send()
        runCurrent()
        assertEquals("no picture goes up for it", 2, h.frames("image.attach_bytes").size)
        assertFalse("and its prompt names none", h.params("prompt.submit").containsKey("attachments"))
        assertEquals("rt-1", h.params("prompt.submit").getValue("session_id").jsonPrimitive.content)
        assertEquals("later", h.params("prompt.submit").getValue("text").jsonPrimitive.content)
        assertTrue("nothing else was asked of the server", h.calls(again).none { it == "image.detach" })
    }

    /**
     * BL-63, the older wire: the picture that is up comes off the chat before's session before the other chat is read, so
     * the next prompt there takes it no more, and its tile says to attach it again; the file goes up again in the chat
     * opened, and its prompt there names no picture.
     */
    @Test
    fun `on the older wire the picture comes off the chat before's session first, and the chat before's next prompt takes none of it`() = wired(authority = false) { h ->
        val controller = openChat(h)
        attached(h, controller, "one.png", "/home/user/cache/images/upload-1.png")
        filed(h, controller, "report.pdf", "report.pdf")
        controller.edit("see this")
        val from = h.transport.sent.size

        assertTrue(controller.openChat("stored-2"))
        runCurrent()
        assertEquals("the picture comes off the chat before's session before that chat is read", listOf("image.detach", "session.resume"), h.calls(from))
        val off = h.frames("image.detach").single().getValue("params").jsonObject
        assertEquals("rt-1", off.getValue("session_id").jsonPrimitive.content)
        assertEquals("/home/user/cache/images/upload-1.png", off.getValue("path").jsonPrimitive.content)
        h.transport.answerLatest("image.detach", """{"detached":true,"count":0}""")
        repeat(2) {
            h.transport.answerLatest("session.resume", resumedAs("rt-2", "stored-2"))
            settle()
        }
        assertEquals("nothing is left to send it by", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN_OR_REMOVE), controller.state.value.staged[0].attachment.state)
        assertEquals("and nothing is said", null, controller.state.value.composerNote)
        assertEquals("the file goes up again in the chat opened", 2, h.frames("file.attach").size)
        assertEquals("rt-2", h.params("file.attach").getValue("session_id").jsonPrimitive.content)
        h.transport.answerLatest("file.attach", """{"attached":true,"name":"report.pdf","path":"/home/user/cache/attachments/report-2.pdf","ref_path":"attachments/report-2.pdf","ref_text":"@file:report-2.pdf","uploaded":true}""")
        settle()

        // the cross is how a person sends without the picture
        controller.removeAttachment(controller.state.value.staged[0].id)
        runCurrent()
        controller.send()
        runCurrent()
        assertEquals("rt-2", h.params("prompt.submit").getValue("session_id").jsonPrimitive.content)
        assertEquals("see this @file:report-2.pdf", h.params("prompt.submit").getValue("text").jsonPrimitive.content)
        assertFalse(h.params("prompt.submit").containsKey("attachments"))
        answered(h)
        h.transport.frame(complete("rt-2", 1))
        settle()
        assertFalse(controller.state.value.busy)

        // back in the chat before, its next prompt takes nothing of it: nothing is staged on another session to be moved
        opened(h, controller, "stored-1", "rt-1")
        controller.edit("later")
        controller.send()
        runCurrent()
        assertEquals("no picture goes up or is moved for it", 1, h.frames("image.attach_bytes").size)
        assertEquals("rt-1", h.params("prompt.submit").getValue("session_id").jsonPrimitive.content)
        assertEquals("later", h.params("prompt.submit").getValue("text").jsonPrimitive.content)
    }

    private companion object {
        /** The calls these tests read, in the order the wire shows them. */
        val CALLS = listOf("runtime.describe", "image.attach_bytes", "image.detach", "session.create", "session.resume", "prompt.submit")
    }
}
