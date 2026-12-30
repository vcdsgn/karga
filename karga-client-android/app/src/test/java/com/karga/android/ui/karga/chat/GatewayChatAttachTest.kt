package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.TestFrames
import com.karga.android.ui.chat.AttachOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Refuses the newest frame of [method], as Hermes would, once. */
private fun ScriptedTransport.refuseLatest(method: String, code: Int, message: String) {
    val request = sent.last { it.contains("\"$method\"") }
    frame(TestFrames.respondErrorTo(request, code, message))
}

/**
 * The cross on a picture's chip, across the wire (karga-dev #21): it is believed only when the server says the picture
 * is off. Hermes answers `image.detach` with `ok` in every case, `detached` true or false, and `4001 session not found`
 * for a chat it no longer knows, a new one that has not spoken yet among them. Seen on a phone on 2026-12-16: the
 * cross said "Removed, here and on the server." after such a 4001, and the picture went with the next message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatAttachTest {

    private class Harness(val scope: TestScope) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val clients = MutableStateFlow<GatewayClient?>(client)
        val port = GatewayChatPort(clients, InMemorySessionStore(), scope = scope.backgroundScope)

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue(client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun answerLatest(method: String, result: String) = transport.answerLatest(method, result)

        fun refuseLatest(method: String, code: Int, message: String) = transport.refuseLatest(method, code, message)

        /** The order of the session-bound calls on the wire from [mark] on, by method. */
        fun calls(mark: Int): List<String> =
            transport.sent.drop(mark).mapNotNull { wire ->
                METHOD_ORDER.firstOrNull { wire.contains("\"$it\"") }
            }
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

    /** A picture is attached to a new chat: `rt-1` is its runtime id, `stored-1` the one the phone keeps. */
    private suspend fun TestScope.attached(h: Harness, path: String): String {
        val attaching = backgroundScope.async { h.port.attach("shot.png", "image/png", byteArrayOf(1, 2, 3)) }
        runCurrent()
        h.answerLatest("session.create", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"messages":[],"info":{}}""")
        runCurrent()
        h.answerLatest("image.attach_bytes", """{"attached":true,"path":"$path","count":1}""")
        runCurrent()
        assertEquals(path, (attaching.await() as AttachOutcome.Up).path)
        return path
    }

    /**
     * A prompt whose session the server no longer knows: the phone asks for the stored chat first (BL-07), hears that
     * it is gone too, opens another (`rt-9`) and asks there.
     */
    private fun TestScope.promptOnANewChat(h: Harness, restaged: String?) {
        backgroundScope.launch { h.port.send("Hi").collect { } }
        runCurrent()
        h.refuseLatest("prompt.submit", 4001, "session not found")
        runCurrent()
        h.refuseLatest("session.resume", 4001, "session not found")
        runCurrent()
        h.answerLatest("session.create", """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""")
        runCurrent()
        if (restaged != null) {
            h.answerLatest("image.attach_bytes", """{"attached":true,"path":"$restaged","count":1}""")
            runCurrent()
        }
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
    }

    @Test
    fun `the cross is believed when the server says the picture is off`() = wired {
        attached(it, PICTURE)

        val detaching = backgroundScope.async { it.port.detach(PICTURE) }
        runCurrent()
        it.answerLatest("image.detach", """{"detached":true,"count":0}""")
        runCurrent()

        assertTrue(detaching.await())
        val asked = it.frames("image.detach").single()["params"]!!.jsonObject
        assertEquals("rt-1", asked["session_id"]!!.jsonPrimitive.content)
        assertEquals(PICTURE, asked["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a chat the server no longer knows is resumed and asked again`() = wired {
        attached(it, PICTURE)

        val mark = it.transport.sent.size
        val detaching = backgroundScope.async { it.port.detach(PICTURE) }
        runCurrent()
        it.refuseLatest("image.detach", 4001, "session not found")
        runCurrent()
        it.answerLatest("session.resume", """{"session_id":"rt-2","stored_session_id":"stored-1"}""")
        runCurrent()
        it.answerLatest("image.detach", """{"detached":true,"count":0}""")
        runCurrent()

        assertTrue("the second answer says the picture is off", detaching.await())
        val asked = it.frames("image.detach")
        assertEquals(2, asked.size)
        assertEquals("the resumed chat is asked", "rt-2", asked.last()["params"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        assertEquals(PICTURE, asked.last()["params"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals(listOf("image.detach", "session.resume", "image.detach"), it.calls(mark))
    }

    @Test
    fun `a refusal that stays is not a removal`() = wired {
        attached(it, PICTURE)

        val mark = it.transport.sent.size
        val detaching = backgroundScope.async { it.port.detach(PICTURE) }
        runCurrent()
        it.refuseLatest("image.detach", 5027, "write failed")
        runCurrent()

        assertFalse(detaching.await())
        assertEquals("asked once, and no resume", listOf("image.detach"), it.calls(mark))
    }

    @Test
    fun `an answer that does not confirm the removal keeps the picture`() = wired {
        attached(it, PICTURE)

        val detaching = backgroundScope.async { it.port.detach(PICTURE) }
        runCurrent()
        it.answerLatest("image.detach", """{"detached":false,"count":1}""")
        runCurrent()

        assertFalse(detaching.await())
        // the phone still holds it: a prompt that moves to another chat attaches it there first
        promptOnANewChat(it, restaged = "/home/user/again.png")
        val again = it.frames("image.attach_bytes").last()["params"]!!.jsonObject
        assertEquals("rt-9", again["session_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a picture the server took off is not attached again`() = wired {
        attached(it, PICTURE)

        val detaching = backgroundScope.async { it.port.detach(PICTURE) }
        runCurrent()
        it.answerLatest("image.detach", """{"detached":true,"count":0}""")
        runCurrent()

        assertTrue(detaching.await())
        promptOnANewChat(it, restaged = null)
        assertEquals("attached once, on the first chat", 1, it.frames("image.attach_bytes").size)
    }

    @Test
    fun `with no socket up a picture is not asked for, and the answer is that the upload was lost`() = wired {
        it.transport.close(1001, "idle timeout")
        runCurrent()
        assertTrue(it.client.status.value is com.karga.android.net.TransportStatus.WaitingToRetry)
        val from = it.transport.sent.size

        assertEquals(AttachOutcome.Lost, it.port.attach("shot.png", "image/png", byteArrayOf(1, 2, 3)))
        assertEquals("nothing went out for it", from, it.transport.sent.size)
    }

    private companion object {
        const val PICTURE = "/home/user/pictures/one.png"

        /** The calls these tests read, in the order the wire shows them. */
        val METHOD_ORDER = listOf("image.attach_bytes", "image.detach", "session.create", "session.resume", "prompt.submit")
    }
}
