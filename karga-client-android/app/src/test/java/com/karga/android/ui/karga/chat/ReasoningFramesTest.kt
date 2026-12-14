package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.TestFrames
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The reasoning level on the wire (K74, V 2026-12-02), through the real client: a pick is Hermes' own session-scoped
 * `config.set key=reasoning` on the chat's session, never a model switch and never the profile default (Hermes writes
 * its config for every chat when that frame names no live session); the level is read from the same session; a model
 * pick carries the chat's level with it; the default sheet's `--global` write is untouched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReasoningFramesTest {

    /** The chat port over a scripted socket: the test answers every request exactly once. */
    private class Harness(val scope: TestScope) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val sessions = InMemorySessionStore()
        val port = GatewayChatPort(MutableStateFlow(client), sessions, scope = scope.backgroundScope)

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun params(frame: JsonObject): JsonObject = frame.getValue("params").jsonObject

        /** Answers every frame of [method] once with [result] (Hermes' answer, as its setter returns it). */
        fun answer(method: String, result: String) {
            transport.sent.filter { it.contains("\"$method\"") }.forEach { wire ->
                transport.frame(TestFrames.respondTo(wire, result))
            }
        }

        fun answerError(method: String, code: Int, message: String) {
            transport.sent.filter { it.contains("\"$method\"") }.forEach { wire ->
                transport.frame(TestFrames.respondErrorTo(wire, code, message))
            }
        }
    }

    /** A wired harness for one case; the client is stopped at the end, as the real one is when the chat closes. */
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

    @Test
    fun `an effort pick is Hermes' own session-scoped reasoning set, on the chat's session`() = wired { h ->
        h.sessions.save(com.karga.android.net.SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))

        val set = async { h.port.setReasoningEffort("high") }
        runCurrent()

        val frame = h.frames("config.set").single()
        assertEquals(setOf("key", "session_id", "value"), h.params(frame).keys)
        assertEquals("reasoning", h.params(frame).getValue("key").jsonPrimitive.content)
        assertEquals("rt-1", h.params(frame).getValue("session_id").jsonPrimitive.content)
        assertEquals("high", h.params(frame).getValue("value").jsonPrimitive.content)
        assertNull("no scope: the profile default is never written", h.params(frame)["scope"])

        h.answer("config.set", """{"key":"reasoning","value":"high"}""")
        assertEquals(com.karga.android.ui.chat.SettingResult.Taken, set.await())
    }

    @Test
    fun `with no chat session yet the pick opens one first, and is never sent without a session id`() = wired { h ->
        assertEquals("no session on this phone yet", null, h.sessions.own())

        val set = async { h.port.setReasoningEffort("low") }
        runCurrent()
        val create = h.frames("session.create").single()
        assertEquals("karga", h.params(create).getValue("source").jsonPrimitive.content)
        assertTrue("nothing is set before the session exists", h.frames("config.set").isEmpty())

        h.answer("session.create", """{"session_id":"rt-2","stored_session_id":"stored-2","message_count":0,"messages":[],"info":{}}""")
        runCurrent()
        val frame = h.frames("config.set").single()
        assertEquals("reasoning", h.params(frame).getValue("key").jsonPrimitive.content)
        assertEquals("rt-2", h.params(frame).getValue("session_id").jsonPrimitive.content)
        assertEquals("low", h.params(frame).getValue("value").jsonPrimitive.content)

        h.answer("config.set", """{"key":"reasoning","value":"low"}""")
        assertEquals(com.karga.android.ui.chat.SettingResult.Taken, set.await())
        assertEquals("rt-2", h.sessions.own()?.runtimeSessionId)
    }

    @Test
    fun `a stale session resumes once and retries, and refuses if the retry still fails`() = wired { h ->
        h.sessions.save(com.karga.android.net.SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-gone"))

        val set = async { h.port.setReasoningEffort("high") }
        runCurrent()
        h.answerError("config.set", 4001, "session not found")
        runCurrent()

        val resume = h.frames("session.resume").single()
        assertEquals("stored-1", h.params(resume).getValue("session_id").jsonPrimitive.content)
        h.answer("session.resume", """{"session_id":"rt-live","stored_session_id":"stored-1","message_count":0,"messages":[],"info":{}}""")
        runCurrent()

        val retried = h.frames("config.set").last()
        assertEquals("rt-live", h.params(retried).getValue("session_id").jsonPrimitive.content)
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"config.set\"") }, """{"key":"reasoning","value":"high"}"""))
        assertEquals(com.karga.android.ui.chat.SettingResult.Taken, set.await())
        assertEquals("rt-live", h.sessions.own()?.runtimeSessionId)

        // if the server still refuses after resume, it is answered as a refusal
        val set2 = async { h.port.setReasoningEffort("low") }
        runCurrent()
        h.transport.frame(TestFrames.respondErrorTo(h.transport.sent.last { it.contains("\"config.set\"") }, 4001, "invalid_params"))
        assertEquals(com.karga.android.ui.chat.SettingResult.Refused, set2.await())
    }

    @Test
    fun `the level is read from the chat's session`() = wired { h ->
        h.sessions.save(com.karga.android.net.SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))

        val read = async { h.port.reasoningEffort() }
        runCurrent()
        val frame = h.frames("config.get").single()
        assertEquals(setOf("key", "session_id"), h.params(frame).keys)
        assertEquals("reasoning", h.params(frame).getValue("key").jsonPrimitive.content)
        assertEquals("rt-1", h.params(frame).getValue("session_id").jsonPrimitive.content)

        h.answer("config.get", """{"value":"high","display":"show"}""")
        assertEquals("high", read.await())
    }

    @Test
    fun `a model pick carries the chat's level behind the session flag`() = wired { h ->
        h.sessions.save(com.karga.android.net.SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))

        val switch = async { h.port.switchModel("glm-4.7", "zai", "high", confirm = false) }
        runCurrent()
        val p = h.params(h.frames("config.set").single())
        assertEquals("model", p.getValue("key").jsonPrimitive.content)
        assertEquals("rt-1", p.getValue("session_id").jsonPrimitive.content)
        assertEquals("glm-4.7 --provider zai --session --reasoning high", p.getValue("value").jsonPrimitive.content)
        assertEquals(false, p.getValue("confirm_expensive_model").jsonPrimitive.booleanOrNull)

        h.answer("config.set", """{"key":"model","value":"glm-4.7","warning":"","confirm_required":false,"scope":"session"}""")
        assertEquals(com.karga.android.ui.chat.ModelSwitch.Switched("glm-4.7", deferred = false), switch.await())
    }

    @Test
    fun `the default sheet writes the profile model via profiles configure and the effort globally`() = wired { h ->
        h.sessions.save(com.karga.android.net.SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))

        val write = async { h.port.setDefaultModel("glm-4.7", "zai", "high", confirm = false) }
        runCurrent()
        val configure = h.params(h.frames("profiles.configure").single())
        assertEquals("default", configure.getValue("name").jsonPrimitive.content)
        assertEquals("glm-4.7", configure.getValue("model").jsonPrimitive.content)
        assertEquals("zai", configure.getValue("provider").jsonPrimitive.content)
        assertEquals(false, configure.getValue("confirm_expensive_model").jsonPrimitive.booleanOrNull)

        h.answer("profiles.configure", """{"ok":true,"applied":{"model":true}}""")
        runCurrent()
        val effort = h.params(h.frames("config.set").single())
        assertEquals("reasoning", effort.getValue("key").jsonPrimitive.content)
        assertEquals("rt-1", effort.getValue("session_id").jsonPrimitive.content)
        assertEquals("high", effort.getValue("value").jsonPrimitive.content)
        assertEquals("global", effort.getValue("scope").jsonPrimitive.content)

        h.answer("config.set", """{"key":"reasoning","value":"high","scope":"global"}""")
        assertEquals(com.karga.android.ui.chat.ModelSwitch.Switched("glm-4.7", deferred = false), write.await())
    }
}
