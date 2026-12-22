package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.domain.ModelPicker
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.ui.chat.ModelSwitch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Canonical model switch and default model writes on Hermes 1.0.0 (karga-dev #12):
 * - chat switch sends `session.mutate` (`operation: "model"`) with bare model id, provider, optional reasoning,
 *   retained `request_id`, and `expected_revision` / `expected_generation`;
 * - deferred picks while a turn runs settle as `Switched(..., deferred = true)`;
 * - guarded picks echo Hermes' one-time `confirm` token on resend;
 * - `revision_conflict` / `stale_revision` / `stale_generation` and `4001 not_found` refresh once and retry;
 * - refusals name the cause in the toast (including `model_resolution_failed`);
 * - default model writes through `profiles.configure` + `config.set reasoning scope=global`, with legacy fallback.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ModelSwitchMutationTest {

    private class Harness(val scope: TestScope, profileName: String = "karga") {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val sessions = InMemorySessionStore()
        val port = GatewayChatPort(
            clients = MutableStateFlow(client),
            sessions = sessions,
            scope = scope.backgroundScope,
            profile = { profileName },
        )

        fun canonicalReady(epoch: String): String =
            TestFrames.gatewayReady(epoch)
                .replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true")

        fun start(sessionAuthority: Boolean = true) {
            client.start()
            scope.runCurrent()
            val ready = if (sessionAuthority) canonicalReady("e2") else TestFrames.gatewayReady("e2")
            transport.frame(ready)
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun params(frame: JsonObject): JsonObject = frame.getValue("params").jsonObject

        fun answerLatest(method: String, result: String) {
            val wire = transport.sent.last { it.contains("\"$method\"") }
            transport.frame(TestFrames.respondTo(wire, result))
        }

        fun answerLatestError(method: String, code: Int, message: String, dataJson: String? = null) {
            val wire = transport.sent.last { it.contains("\"$method\"") }
            val id = Json.parseToJsonElement(wire).jsonObject.getValue("id")
            val data = dataJson?.let { ""","data":$it""" } ?: ""
            transport.frame("""{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"$message"$data}}""")
        }
    }

    private fun wired(sessionAuthority: Boolean = true, body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.start(sessionAuthority = sessionAuthority)
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    @Test
    fun `mutationPayload keeps only bare model and non-blank canonical keys`() {
        val full = ModelPicker.mutationPayload("  opus-4.1 ", " anthropic ", "high", "tok-1")
        assertEquals(setOf("model", "provider", "reasoning", "confirm"), full.keys)
        assertEquals("opus-4.1", full.getValue("model").jsonPrimitive.content)
        assertEquals("anthropic", full.getValue("provider").jsonPrimitive.content)
        assertEquals("high", full.getValue("reasoning").jsonPrimitive.content)
        assertEquals("tok-1", full.getValue("confirm").jsonPrimitive.content)

        val minimal = ModelPicker.mutationPayload("gpt-5", "  ", "bogus", " ")
        assertEquals(setOf("model"), minimal.keys)
        assertEquals("gpt-5", minimal.getValue("model").jsonPrimitive.content)
    }

    @Test
    fun `canonical model switch sends session mutate with bare model and updates fence for the next pick`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))

        val first = async { h.port.switchModel("claude-sonnet-4.5", "anthropic", "high", confirm = false) }
        runCurrent()

        // First pick reads the current fence via lightweight session.resume (omit_messages)
        val resume = h.params(h.frames("session.resume").single())
        assertEquals("s-1", resume.getValue("session_id").jsonPrimitive.content)
        assertEquals(true, resume.getValue("omit_messages").jsonPrimitive.booleanOrNull)
        h.answerLatest(
            "session.resume",
            """{"session_id":"s-1","stored_session_id":"s-1","revision":2,"execution_generation":1,"message_count":0,"messages":[],"info":{"desktop_protocol":"hermes-gateway-v1"}}""",
        )
        runCurrent()

        assertTrue("config.set must never be sent on canonical wire", h.frames("config.set").isEmpty())
        val mut1 = h.params(h.frames("session.mutate").single())
        assertEquals("s-1", mut1.getValue("session_id").jsonPrimitive.content)
        assertEquals("model", mut1.getValue("operation").jsonPrimitive.content)
        assertEquals(2L, mut1.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(1L, mut1.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertTrue(mut1.getValue("request_id").jsonPrimitive.content.isNotBlank())
        val payload1 = mut1.getValue("payload").jsonObject
        assertEquals(setOf("model", "provider", "reasoning"), payload1.keys)
        assertEquals("claude-sonnet-4.5", payload1.getValue("model").jsonPrimitive.content)
        assertEquals("anthropic", payload1.getValue("provider").jsonPrimitive.content)
        assertEquals("high", payload1.getValue("reasoning").jsonPrimitive.content)

        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":3,"execution_generation":2,"model":"claude-sonnet-4.5","provider":"anthropic","effort":"high"}""",
        )
        assertEquals(ModelSwitch.Switched("claude-sonnet-4.5", deferred = false), first.await())

        // Second pick uses the learned fence (3, 2) without another session.resume
        val second = async { h.port.switchModel("claude-opus-4.1", "anthropic", null, confirm = false) }
        runCurrent()
        assertEquals(1, h.frames("session.resume").size)
        val mut2 = h.params(h.frames("session.mutate").last())
        assertEquals(3L, mut2.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(2L, mut2.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertEquals(setOf("model", "provider"), mut2.getValue("payload").jsonObject.keys)
        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":4,"execution_generation":3,"model":"claude-opus-4.1","provider":"anthropic"}""",
        )
        assertEquals(ModelSwitch.Switched("claude-opus-4.1", deferred = false), second.await())
    }

    @Test
    fun `pick while a reply runs maps status deferred onto Switched deferred`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))
        h.client.updateSessionFence("s-1", revision = 4, executionGeneration = 2, authoritative = true)

        val pick = async { h.port.switchModel("gpt-5", "openai", null, confirm = false) }
        runCurrent()
        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","status":"deferred","model":"gpt-5","revision":4,"execution_generation":2}""",
        )
        assertEquals(ModelSwitch.Switched("gpt-5", deferred = true), pick.await())
        assertEquals("gpt-5 applies when this reply ends.", KargaModelCopy.switchedDeferredToast("gpt-5"))
    }

    @Test
    fun `guarded model switch caches confirm token and resends it on confirmation`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))
        h.client.updateSessionFence("s-1", revision = 5, executionGeneration = 3, authoritative = true)

        val first = async { h.port.switchModel("opus-4.1", "anthropic", "high", confirm = false) }
        runCurrent()
        val p1 = h.params(h.frames("session.mutate").single()).getValue("payload").jsonObject
        assertNull(p1["confirm"])

        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","status":"confirmation_required","confirm_required":true,"confirm":"sha256-tok-1","confirm_message":"Expensive model warning"}""",
        )
        assertEquals(ModelSwitch.NeedsConfirmation("Expensive model warning"), first.await())

        val second = async { h.port.switchModel("opus-4.1", "anthropic", "high", confirm = true) }
        runCurrent()
        val p2 = h.params(h.frames("session.mutate").last()).getValue("payload").jsonObject
        assertEquals("sha256-tok-1", p2.getValue("confirm").jsonPrimitive.content)

        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":6,"execution_generation":4,"model":"opus-4.1","provider":"anthropic","effort":"high"}""",
        )
        assertEquals(ModelSwitch.Switched("opus-4.1", deferred = false), second.await())
    }

    @Test
    fun `stale_generation updates fence from refusal data and retries once with a fresh request_id`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))
        h.client.updateSessionFence("s-1", revision = 1, executionGeneration = 1, authoritative = true)

        val pick = async { h.port.switchModel("gpt-5", "openai", null, confirm = false) }
        runCurrent()
        val firstParams = h.params(h.frames("session.mutate").single())
        val firstReqId = firstParams.getValue("request_id").jsonPrimitive.content

        h.answerLatestError(
            "session.mutate",
            4001,
            "stale_generation",
            """{"reason":"stale_generation","revision":3,"execution_generation":2}""",
        )
        runCurrent()

        val retryParams = h.params(h.frames("session.mutate").last())
        assertEquals(2, h.frames("session.mutate").size)
        assertNotEquals(firstReqId, retryParams.getValue("request_id").jsonPrimitive.content)
        assertEquals(3L, retryParams.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(2L, retryParams.getValue("expected_generation").jsonPrimitive.longOrNull)

        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":4,"execution_generation":3,"model":"gpt-5","provider":"openai"}""",
        )
        assertEquals(ModelSwitch.Switched("gpt-5", deferred = false), pick.await())
    }

    @Test
    fun `stale_revision without inline counters re-reads via session resume and retries once`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))
        h.client.updateSessionFence("s-1", revision = 1, executionGeneration = 0, authoritative = true)

        val pick = async { h.port.switchModel("gpt-5", "openai", null, confirm = false) }
        runCurrent()
        h.answerLatestError("session.mutate", 4001, "stale_revision", """{"reason":"stale_revision"}""")
        runCurrent()

        assertEquals(1, h.frames("session.resume").size)
        h.answerLatest(
            "session.resume",
            """{"session_id":"s-1","stored_session_id":"s-1","revision":7,"execution_generation":4,"message_count":0,"messages":[],"info":{}}""",
        )
        runCurrent()

        val retryParams = h.params(h.frames("session.mutate").last())
        assertEquals(7L, retryParams.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(4L, retryParams.getValue("expected_generation").jsonPrimitive.longOrNull)
        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":8,"execution_generation":5,"model":"gpt-5","provider":"openai"}""",
        )
        assertEquals(ModelSwitch.Switched("gpt-5", deferred = false), pick.await())
    }

    @Test
    fun `4001 not_found on session mutate resumes the stored chat once and retries`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-stale"))
        h.client.updateSessionFence("rt-stale", revision = 1, executionGeneration = 1, authoritative = true)

        val pick = async { h.port.switchModel("gpt-5", "openai", null, confirm = false) }
        runCurrent()
        h.answerLatestError("session.mutate", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()

        val resume = h.params(h.frames("session.resume").single())
        assertEquals("stored-1", resume.getValue("session_id").jsonPrimitive.content)
        h.answerLatest(
            "session.resume",
            """{"session_id":"rt-fresh","stored_session_id":"stored-1","revision":2,"execution_generation":2,"message_count":0,"messages":[],"info":{}}""",
        )
        runCurrent()

        val retry = h.params(h.frames("session.mutate").last())
        assertEquals("rt-fresh", retry.getValue("session_id").jsonPrimitive.content)
        assertEquals(2L, retry.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(2L, retry.getValue("expected_generation").jsonPrimitive.longOrNull)

        h.answerLatest(
            "session.mutate",
            """{"session_id":"rt-fresh","operation":"model","revision":3,"execution_generation":3,"model":"gpt-5","provider":"openai"}""",
        )
        assertEquals(ModelSwitch.Switched("gpt-5", deferred = false), pick.await())
        assertEquals("rt-fresh", h.sessions.own()?.runtimeSessionId)
    }

    @Test
    fun `model_resolution_failed returns Refused and names the model in the toast`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))
        h.client.updateSessionFence("s-1", revision = 0, executionGeneration = 0, authoritative = true)

        val pick = async { h.port.switchModel("missing-model", "openai", null, confirm = false) }
        runCurrent()
        h.answerLatestError(
            "session.mutate",
            4001,
            "model_resolution_failed",
            """{"reason":"model_resolution_failed"}""",
        )
        val result = pick.await()
        assertEquals(ModelSwitch.Refused(reason = "model_resolution_failed", detail = null), result)
        val refused = result as ModelSwitch.Refused
        val toast = KargaModelCopy.switchFailedToast("missing-model", refused.reason, refused.detail)
        assertTrue("toast must name the model: $toast", toast.contains("missing-model"))
        assertFalse("toast must not be generic Try again: $toast", toast == KargaModelCopy.SWITCH_FAILED)
    }

    @Test
    fun `retried pick after lost reply keeps the exact same request_id and fences`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val first = async { h.port.switchModel("gpt-5", "openai", "medium", confirm = false) }
        runCurrent()
        val sent1 = h.params(h.frames("session.mutate").single())
        val reqId1 = sent1.getValue("request_id").jsonPrimitive.content

        // Drop the socket so the first pick returns Unconfirmed
        h.transport.fail(java.io.IOException("socket reset"))
        runCurrent()
        assertEquals(ModelSwitch.Unconfirmed, first.await())

        // Reconnect after backoff and retry the same pick: must keep the exact same request_id and fences
        advanceTimeBy(2_000)
        runCurrent()
        h.transport.frame(h.canonicalReady("e3"))
        runCurrent()
        // BL-03: a new gateway epoch is a restarted backend, and the stored chat survives that on Hermes 1.0: the port
        // re-attaches the open chat, so its resume goes out beside the capabilities. Each is answered by name
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"client.capabilities\"") }, """{"server_requests":[]}"""))
        h.answerLatest("session.resume", """{"session_id":"s-1","stored_session_id":"s-1","message_count":0,"messages":[],"info":{}}""")
        runCurrent()
        assertTrue("reconnected", h.client.status.value is com.karga.android.net.TransportStatus.Online)

        val second = async { h.port.switchModel("gpt-5", "openai", "medium", confirm = false) }
        runCurrent()
        assertEquals(2, h.frames("session.mutate").size)
        val sent2 = h.params(h.frames("session.mutate").last())
        assertEquals(reqId1, sent2.getValue("request_id").jsonPrimitive.content)
        assertEquals(2L, sent2.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(1L, sent2.getValue("expected_generation").jsonPrimitive.longOrNull)

        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":3,"execution_generation":2,"model":"gpt-5","provider":"openai","effort":"medium"}""",
        )
        assertEquals(ModelSwitch.Switched("gpt-5", deferred = false), second.await())
    }

    @Test
    fun `legacy server returning use_session_mutation_model upgrades cleanly to session mutate`() = wired(sessionAuthority = false) { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))

        val pick = async { h.port.switchModel("gpt-5", "openai", null, confirm = false) }
        runCurrent()
        h.answerLatestError(
            "config.set",
            4001,
            "use_session_mutation_model",
            """{"reason":"use_session_mutation_model"}""",
        )
        runCurrent()

        assertEquals(1, h.frames("session.resume").size)
        h.answerLatest(
            "session.resume",
            """{"session_id":"s-1","stored_session_id":"s-1","revision":0,"execution_generation":0,"message_count":0,"messages":[],"info":{}}""",
        )
        runCurrent()

        val mut = h.params(h.frames("session.mutate").single())
        assertEquals("model", mut.getValue("operation").jsonPrimitive.content)
        assertEquals("gpt-5", mut.getValue("payload").jsonObject.getValue("model").jsonPrimitive.content)
        h.answerLatest(
            "session.mutate",
            """{"session_id":"s-1","operation":"model","revision":1,"execution_generation":1,"model":"gpt-5","provider":"openai"}""",
        )
        assertEquals(ModelSwitch.Switched("gpt-5", deferred = false), pick.await())
    }

    @Test
    fun `default model uses profiles configure, asks on guard, and reads back via profiles describe`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))

        // Guarded write asks first and does not write global reasoning yet
        val guarded = async { h.port.setDefaultModel("opus-4.1", "anthropic", "high", confirm = false) }
        runCurrent()
        val req1 = h.params(h.frames("profiles.configure").single())
        assertEquals("karga", req1.getValue("name").jsonPrimitive.content)
        assertEquals("opus-4.1", req1.getValue("model").jsonPrimitive.content)
        assertEquals("anthropic", req1.getValue("provider").jsonPrimitive.content)
        assertEquals(false, req1.getValue("confirm_expensive_model").jsonPrimitive.booleanOrNull)
        h.answerLatest(
            "profiles.configure",
            """{"ok":true,"applied":{},"confirm_required":true,"confirm_message":"Opus is expensive."}""",
        )
        assertEquals(ModelSwitch.NeedsConfirmation("Opus is expensive."), guarded.await())
        assertTrue("reasoning must not be written before confirm", h.frames("config.set").isEmpty())

        // Confirmed write persists model then global reasoning
        val confirmed = async { h.port.setDefaultModel("opus-4.1", "anthropic", "high", confirm = true) }
        runCurrent()
        assertEquals(true, h.params(h.frames("profiles.configure").last()).getValue("confirm_expensive_model").jsonPrimitive.booleanOrNull)
        h.answerLatest("profiles.configure", """{"ok":true,"applied":{"model":true}}""")
        runCurrent()
        val effortReq = h.params(h.frames("config.set").single())
        assertEquals("reasoning", effortReq.getValue("key").jsonPrimitive.content)
        assertEquals("global", effortReq.getValue("scope").jsonPrimitive.content)
        assertEquals("high", effortReq.getValue("value").jsonPrimitive.content)
        h.answerLatest("config.set", """{"key":"reasoning","value":"high","scope":"global"}""")
        assertEquals(ModelSwitch.Switched("opus-4.1", deferred = false), confirmed.await())

        // defaultModel reads fresh value from profiles.describe
        val read = async { h.port.defaultModel() }
        runCurrent()
        assertEquals("karga", h.params(h.frames("profiles.describe").single()).getValue("name").jsonPrimitive.content)
        h.answerLatest("profiles.describe", """{"name":"karga","model":{"provider":"anthropic","default":"opus-4.1"}}""")
        assertEquals("opus-4.1", read.await())
    }

    @Test
    fun `default model falls back to legacy config set when profiles configure is unsupported`() = wired(sessionAuthority = false) { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1"))

        val write = async { h.port.setDefaultModel("glm-4.7", "zai", "medium", confirm = false) }
        runCurrent()
        h.answerLatestError("profiles.configure", -32601, "Method not found")
        runCurrent()

        val legacy = h.params(h.frames("config.set").single())
        assertEquals("model", legacy.getValue("key").jsonPrimitive.content)
        assertEquals("glm-4.7 --provider zai --reasoning medium --global", legacy.getValue("value").jsonPrimitive.content)
        h.answerLatest("config.set", """{"key":"model","value":"glm-4.7","scope":"global"}""")
        assertEquals(ModelSwitch.Switched("glm-4.7", deferred = false), write.await())
    }
}
