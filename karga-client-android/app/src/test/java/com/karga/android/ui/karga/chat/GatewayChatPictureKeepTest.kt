package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySentImageStore
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * BL-12: the pictures of the phone's own message are kept with the row the server files it under, so that a reopened
 * chat draws their thumbnails again (F19.05, issue #4). On the wire of ids Hermes 1.0's answer to a submit names no row
 * (`user_row_id`), so nothing could be kept; its rows do name it, by the id the message went out under
 * (`display_metadata.submission_id`), and the first rows that hold the message file the pictures. Robolectric's native
 * graphics make the thumbnails.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class GatewayChatPictureKeepTest {

    private class Harness(val scope: TestScope) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val clients = kotlinx.coroutines.flow.MutableStateFlow<GatewayClient?>(client)
        val sessions = InMemorySessionStore()
        val pictures = InMemorySentImageStore()

        private fun ready() =
            TestFrames.gatewayReady("e2").replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true")

        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, sentPictures = pictures, outbox = InMemoryMessageOutbox())

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(ready())
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
        }

        fun back(scope: TestScope, rows: String) = with(scope) {
            advanceTimeBy(500)
            runCurrent()
            transport.frame(ready())
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"client.capabilities\"") }, """{"server_requests":[]}"""))
            // the chat's events were followed before the drop: the reconnect asks for its replay, answered as truncated
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"session.events.since\"") }, TestFrames.eventsSinceResult(epoch = "e2", latestSeq = 22, truncated = true)))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"session.resume\"") }, rows))
            runCurrent()
        }

        fun params(method: String): JsonObject =
            transport.sent.last { it.contains("\"$method\"") }.let { Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject }
    }

    private fun wired(body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    private fun TestScope.settle() = repeat(4) { runCurrent() }

    /** A JPEG the way a camera writes one. */
    private fun picture(width: Int, height: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF3B6BC4.toInt())
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
        return out.toByteArray()
    }

    @Test
    fun `the pictures of an own message are kept with its row, which the rows name by the message's id`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.loadHistory()
        settle()
        val idle = """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":1,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"}],"running":false,"info":{}}"""
        h.transport.frame(TestFrames.respondTo(h.transport.sent.first { Regex("\"id\":2[,}]").containsMatchIn(it) }, idle))
        h.transport.frame(TestFrames.respondTo(h.transport.sent.first { Regex("\"id\":3[,}]").containsMatchIn(it) }, idle))
        settle()

        controller.addAttachment("IMG_0004.jpg", "2.4 MB", KargaAttachKind.Image, "image/jpeg", picture(320, 240))
        runCurrent()
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"image.attach_bytes\"") }, """{"attached":true,"path":"/home/user/cache/images/upload-1.jpg","mime":"image/jpeg"}"""))
        settle()
        assertEquals(KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content
        // the same two keys and values as before the cut from 1.1.0, in whatever order of keys (BL-41)
        assertEquals(
            Json.parseToJsonElement("""[{"path":"/home/user/cache/images/upload-1.jpg","mime":"image/jpeg"}]"""),
            h.params("prompt.submit").getValue("attachments"),
        )

        // the admission names no row on this wire
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"prompt.submit\"") }, """{"status":"streaming","admission":"started"}"""))
        settle()
        assertTrue("nothing can be kept by a row the answer does not name", h.pictures.kept("stored-1").isEmpty())
        assertTrue("the turn on screen shows the thumbnail from its own tile", controller.state.value.turns.last().attachments.single().preview != null)
        h.transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"rt-1","seq":20,"payload":{"turn_id":"t20"}}}""")
        h.transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"rt-1","seq":21,"payload":{"text":"A blue square"}}}""")
        h.transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt-1","seq":22,"payload":{"text":"done","status":"complete"}}}""")
        settle()

        // a new socket: the rows are read again, and the user's row says which message it is
        h.transport.close(1001, "idle timeout")
        runCurrent()
        val rows = """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":4,"messages":[""" +
            """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},""" +
            """{"role":"user","text":"see this\\n[screenshot]","row_id":5,"display_metadata":{"submission_id":"$id"}},{"role":"assistant","text":"A blue square"}],""" +
            """"running":false,"info":{}}"""
        h.back(this, rows)
        settle()
        val kept = h.pictures.kept("stored-1")
        assertEquals("filed under the row the server gave the message", setOf(5L), kept.keys)
        assertEquals(listOf("IMG_0004.jpg"), kept.getValue(5L).map { it.name })
        val turn = controller.state.value.turns.last { it.prompt == "see this" }
        assertEquals("the reopened chat draws the thumbnail again", 1, turn.attachments.size)
        assertTrue(turn.attachments.single().preview != null)
    }
}
