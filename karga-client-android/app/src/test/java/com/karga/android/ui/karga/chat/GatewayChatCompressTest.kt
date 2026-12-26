package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.TypedChatController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-65: Compress conversation through the real port and client over a scripted socket. On Hermes 1.0's session
 * authority it is one `session.mutate` with `operation: "compress"`, fenced as the client knows the chat, with the
 * counters read before and after and the transcript read again after Done; on the older wire it is `session.compress`,
 * read as that gateway answers it. A lost answer is Unconfirmed and goes again by nobody: a read that moved the chat's
 * generation says it was done, and the next tap is answered by that; else a new write goes. Two taps while one is under
 * way are one frame.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatCompressTest {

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
        val port = GatewayChatPort(
            clients = MutableStateFlow(client),
            sessions = sessions,
            scope = scope.backgroundScope,
            outbox = InMemoryMessageOutbox(),
            server = { "192.0.2.10" },
        )

        /** BL-09: Hermes 1.0's first frame says the chats are behind a session authority, each counted in an epoch of its own. */
        var sessionAuthority = true

        private fun ready(epoch: String): String =
            TestFrames.gatewayReady(epoch).let { if (sessionAuthority) it.replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else it }

        fun start(epoch: String = "e2") {
            client.start()
            scope.runCurrent()
            transport.frame(ready(epoch))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun params(method: String): JsonObject = frames(method).last().getValue("params").jsonObject

        fun answerLatest(method: String, result: String) {
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"$method\"") }, result))
        }

        fun refuseLatest(method: String, code: Int, message: String, dataJson: String? = null) {
            val id = Json.parseToJsonElement(transport.sent.last { it.contains("\"$method\"") }).jsonObject.getValue("id")
            val data = dataJson?.let { ""","data":$it""" } ?: ""
            transport.frame("""{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"$message"$data}}""")
        }

        /** The requests answered so far, as sent. */
        val answered = mutableSetOf<String>()

        /** Every request of [methods] not answered yet, oldest first. */
        fun pending(vararg methods: String): List<String> =
            transport.sent.filter { raw -> methods.any { raw.contains("\"$it\"") } && raw !in answered }

        /** Answers each pending request with its method's result; what came in is answered in its turn. */
        fun answerPending(vararg results: Pair<String, String>) {
            for (raw in pending(*results.map { it.first }.toTypedArray())) {
                val method = results.first { raw.contains("\"${it.first}\"") }.second
                answered += raw
                transport.frame(TestFrames.respondTo(raw, method))
            }
        }

        /** The socket drops with a code the client retries. */
        fun drop() {
            transport.fail(java.io.IOException("socket reset"))
            scope.runCurrent()
        }

        /** The backoff runs out, the socket is up again, and the chat is re-attached: [rows] answers the re-attach's resume. */
        fun back(scope: TestScope, rows: String) = with(scope) {
            advanceTimeBy(2_000)
            runCurrent()
            transport.frame(ready("e3"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"client.capabilities\"") }, """{"server_requests":[]}"""))
            answerLatest("session.resume", rows)
            runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
        }

    }

    private fun wired(sessionAuthority: Boolean = true, body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.sessionAuthority = sessionAuthority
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

    private val own = SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1")
    private val snapshot = """{"session_id":"s-1","stored_session_id":"s-1","revision":2,"execution_generation":1,"message_count":0,"messages":[],"info":{}}"""
    private val done = """{"session_id":"s-1","operation":"compress","revision":3,"execution_generation":2,"target_session_id":"s-1","previous_target_session_id":"s-1","message_count":9,"summary":{"headline":"Compressed: 41 → 9 messages","token_line":"Approx request size: ~90,000 → ~20,000 tokens","note":null,"noop":false}}"""
    /** The transcript after a compression, with the fences of the write that committed it. */
    private fun compressed(session: String = "s-1", stored: String = "s-1", revision: Int = 3, generation: Int = 2): String =
        """{"session_id":"$session","stored_session_id":"$stored","revision":$revision,"execution_generation":$generation,"message_count":2,"messages":[{"role":"user","text":"Summary of the older turns","row_id":90},{"role":"assistant","text":"Kept word for word","row_id":91}],"running":false,"pending":[],"info":{}}"""

    @Test
    fun `on the authority the compression is one session mutate with an empty payload, fenced as the client knows the chat`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val compress = async { h.port.compressContext() }
        runCurrent()
        h.answerLatest("session.stats", stats(90_000, compressions = 1))
        runCurrent()
        val write = h.params("session.mutate")
        assertEquals("s-1", write.getValue("session_id").jsonPrimitive.content)
        assertEquals("compress", write.getValue("operation").jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), write["payload"])
        assertEquals(2L, write.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(1L, write.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertTrue("the chat is not read again before the write", h.frames("session.resume").isEmpty())
        assertTrue("nothing of the older wire", h.frames("session.compress").isEmpty())

        h.answerLatest("session.mutate", done)
        runCurrent()
        assertEquals("the transcript is read again as a reconnect reads it, with its rows", "s-1", h.params("session.resume").getValue("session_id").jsonPrimitive.content)
        assertNull(h.params("session.resume")["omit_messages"])
        h.answerLatest("session.resume", compressed())
        runCurrent()
        h.answerLatest("session.stats", stats(20_000, compressions = 2))

        assertEquals(ContextCompression.Done(before = 90_000L, after = 20_000L, removed = null), compress.await())
        assertEquals("the answer's fence is the client's now", GatewayClient.SessionFence(3, 2), h.client.sessionFence("s-1"))
        assertEquals("the counters, before and after", 2, h.frames("session.stats").size)
    }

    @Test
    fun `the rows on screen come from the read after Done`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        h.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","revision":2,"execution_generation":1,"message_count":2,"messages":[{"role":"user","text":"Hi","row_id":2},{"role":"assistant","text":"Hello","row_id":3}],"running":false,"pending":[],"info":{}}""")
        settle()
        assertEquals(3L, controller.state.value.turns.last().replyRow)
        assertEquals(2, h.frames("session.resume").size)

        val compress = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        assertEquals("rt-1", h.params("session.mutate").getValue("session_id").jsonPrimitive.content)
        h.answerLatest("session.mutate", done.replace("s-1", "rt-1"))
        runCurrent()
        assertEquals("the chat is read with its rows once more", 3, h.frames("session.resume").size)
        h.answerLatest("session.resume", compressed(session = "rt-1", stored = "stored-1"))
        settle()
h.answerLatest("session.stats", stats(20000, compressions = 2))
        assertTrue(compress.await() is ContextCompression.Done)
        assertEquals("the transcript is another one now, and its rows' ids with it", listOf("Summary of the older turns"), controller.state.value.turns.map { it.prompt })
        assertEquals("Kept word for word", controller.state.value.turns.last().reply)
        assertEquals(91L, controller.state.value.turns.last().replyRow)
    }

    @Test
    fun `nothing to compress is Noop, and the chat is not read again`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val compress = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(9000, compressions = 0))
        runCurrent()
        h.answerLatest("session.mutate", """{"session_id":"s-1","operation":"compress","status":"noop","summary":{"headline":"No changes from compression: 4 messages","token_line":"Approx request size: ~9,000 tokens (unchanged)","note":null,"noop":true}}""")
        assertEquals(ContextCompression.Noop, compress.await())
        assertTrue("nothing was written: nothing to read again", h.frames("session.resume").isEmpty())
        assertEquals("and the fence is the one before", GatewayClient.SessionFence(2, 1), h.client.sessionFence("s-1"))
    }

    @Test
    fun `a reply that runs is Busy, and nothing else is asked`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val compress = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        h.refuseLatest("session.mutate", 4001, "session_busy", """{"reason":"session_busy"}""")
        assertEquals(ContextCompression.Busy, compress.await())
        assertEquals(1, h.frames("session.mutate").size)
    }

    @Test
    fun `a conflict on the fences is retried once under the fresh ones`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val compress = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        h.refuseLatest("session.mutate", 4001, "revision_conflict", """{"reason":"revision_conflict","revision":5,"execution_generation":3}""")
        settle()
        val again = h.params("session.mutate")
        assertEquals(5L, again.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(3L, again.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertNotEquals(h.frames("session.mutate")[0].getValue("params").jsonObject.getValue("request_id"), again.getValue("request_id"))
        h.answerLatest("session.mutate", done.replace("\"revision\":3,\"execution_generation\":2", "\"revision\":6,\"execution_generation\":4"))
        runCurrent()
        h.answerLatest("session.resume", compressed(revision = 6, generation = 4))
        runCurrent()
h.answerLatest("session.stats", stats(20000, compressions = 2))
        assertTrue(compress.await() is ContextCompression.Done)
        assertEquals(GatewayClient.SessionFence(6, 4), h.client.sessionFence("s-1"))
    }

    @Test
    fun `a summary the model could not write is Failed with Hermes' headline`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val compress = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        h.answerLatest("session.mutate", """{"session_id":"s-1","operation":"compress","revision":3,"execution_generation":2,"message_count":41,"summary":{"headline":"Compression aborted: 41 messages preserved","token_line":"Approx request size: ~90,000 tokens (unchanged)","note":"Summary generation failed; no messages were removed.","aborted":true,"noop":false}}""")
        assertEquals(ContextCompression.Failed("Compression aborted: 41 messages preserved"), compress.await())
        assertTrue("nothing was compressed: the transcript stands", h.frames("session.resume").isEmpty())
    }

    @Test
    fun `a timeout is Unconfirmed, and a read that moved the generation says it was done`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val compress = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        assertEquals("the write went out", 1, h.frames("session.mutate").size)
        advanceTimeBy(5 * 60_000L + 1)
        runCurrent()
        assertEquals(ContextCompression.Unconfirmed, compress.await())
        assertEquals("nothing is sent again by itself", 1, h.frames("session.mutate").size)

        // the socket drops and comes back: the re-attach's read carries another generation than the one fenced
        h.drop()
        h.back(this, compressed())
        assertEquals(GatewayClient.SessionFence(3, 2), h.client.sessionFence("s-1"))

        val again = async { h.port.compressContext() }
        runCurrent()
        assertEquals("the next tap is told by the read: no write", 1, h.frames("session.mutate").size)
        assertEquals("the transcript is read again, for it is another one now", 2, h.frames("session.resume").size)
        h.answerLatest("session.resume", compressed())
        runCurrent()
h.answerLatest("session.stats", stats(20000, compressions = 2))
        assertEquals(ContextCompression.Done(before = null, after = 20_000L, removed = null), again.await())
    }

    @Test
    fun `a lost socket is Unconfirmed, and the next tap is a new write, never a repeat`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val first = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        val sent = h.frames("session.mutate").single().getValue("params").jsonObject
        h.drop()
        assertEquals(ContextCompression.Unconfirmed, first.await())

        // the chat is re-attached with the same generation: the first write was not done
        h.back(this, snapshot)
        val second = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        val again = h.params("session.mutate")
        assertNotEquals("sent anew under an id of its own", sent.getValue("request_id"), again.getValue("request_id"))
        h.answerLatest("session.mutate", done)
        runCurrent()
        h.answerLatest("session.resume", compressed())
        runCurrent()
h.answerLatest("session.stats", stats(20000, compressions = 2))
        assertTrue(second.await() is ContextCompression.Done)
    }

    @Test
    fun `two taps while one is under way are one frame, answered alike`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)
        val first = async { h.port.compressContext() }
        runCurrent()
h.answerLatest("session.stats", stats(90000, compressions = 1))
        runCurrent()
        assertEquals("the first tap's write is out", 1, h.frames("session.mutate").size)
        // the second tap comes while the first is under way: no counters read, no write
        val second = async { h.port.compressContext() }
        runCurrent()
        assertEquals(1, h.frames("session.stats").size)
        assertEquals(1, h.frames("session.mutate").size)
        h.answerLatest("session.mutate", done)
        // both taps read the transcript and the counters again; each request is answered as it comes
        repeat(6) {
            runCurrent()
            h.answerPending("session.resume" to compressed(), "session.stats" to stats(20_000, compressions = 2))
        }
        settle()
        assertTrue("the transcript is read again (once: a read that repeats one under way is not made)", h.frames("session.resume").size in 1..2)
        assertTrue(first.await() is ContextCompression.Done)
        assertTrue(second.await() is ContextCompression.Done)
        assertEquals("one write for two taps", 1, h.frames("session.mutate").size)
    }

    @Test
    fun `on the older wire the compression is session compress, read as that gateway answers it`() = wired(sessionAuthority = false) { h ->
        h.sessions.save(own)
        val compress = async { h.port.compressContext() }
        runCurrent()
        assertEquals(JsonObject(mapOf("session_id" to JsonPrimitive("s-1"))), h.params("session.compress"))
        assertTrue("nothing of the authority's write", h.frames("session.mutate").isEmpty())
        h.answerLatest("session.compress", """{"status":"compressed","removed":32,"before_messages":41,"after_messages":9,"before_tokens":90000,"after_tokens":20000,"summary":{"headline":"Compressed: 41 → 9 messages","token_line":"~90,000 → ~20,000 tokens","note":null,"noop":false},"usage":{},"info":{},"messages":[{"role":"user","text":"Summary"}]}""")
        runCurrent()
        assertEquals("the transcript is read again here too", 1, h.frames("session.resume").size)
        h.answerLatest("session.resume", compressed())
        assertEquals(ContextCompression.Done(before = 90_000L, after = 20_000L, removed = 32), compress.await())
    }

    @Test
    fun `on the older wire a lock held elsewhere is Busy, and a lost answer is Unconfirmed`() = wired(sessionAuthority = false) { h ->
        h.sessions.save(own)
        val held = async { h.port.compressContext() }
        runCurrent()
        h.answerLatest("session.compress", """{"compressed":false,"lock_held":true,"message":"Compression already in progress"}""")
        assertEquals(ContextCompression.Busy, held.await())

        val lost = async { h.port.compressContext() }
        runCurrent()
        h.drop()
        assertEquals(ContextCompression.Unconfirmed, lost.await())
    }

    // ── the counters (BL-65, round 2): on the authority's wire session.stats, on the older one session.usage ──

    /** Hermes' `session.stats` for a chat (`gateway/session_usage.py`, `usage_stats`): the frozen dict, as Hermes 1.1.0 answers it. */
    private fun stats(used: Int, length: Int? = 200_000, source: String? = "provider_usage", compressions: Int = 1): String = listOf(
        "\"input_tokens\":120", "\"output_tokens\":40", "\"cache_read_tokens\":0", "\"cache_write_tokens\":0",
        "\"prompt_tokens\":120", "\"completion_tokens\":40", "\"total_tokens\":160", "\"reasoning_tokens\":0", "\"api_calls\":3",
        "\"last_prompt_tokens\":$used", "\"context_tokens\":$used", "\"context_length\":${length ?: "null"}",
        "\"config_context_length\":null", "\"context_source\":${source?.let { "\"$it\"" } ?: "null"}", "\"compression_count\":$compressions",
        "\"avg_latency_s\":null", "\"tokens_per_s\":null", "\"last_turn_tokens\":0", "\"rate_limit\":null", "\"active_subagents\":0",
        "\"model\":\"glm-5.4\"", "\"provider\":\"zai\"", "\"fallback_model\":null",
    ).joinToString(",", prefix = "{", postfix = "}")

    @Test
    fun `on the authority the counters are read by session stats, and the percentage follows Hermes' own arithmetic`() = wired { h ->
        h.sessions.save(own)
        val usage = async { h.port.contextUsage() }
        runCurrent()
        assertEquals(JsonObject(mapOf("session_id" to JsonPrimitive("s-1"))), h.params("session.stats"))
        assertTrue("not the older wire's read", h.frames("session.usage").isEmpty())
        h.answerLatest("session.stats", stats(180_000, length = 200_000))
        assertEquals(ContextUsage("glm-5.4", used = 180_000L, max = 200_000L, percent = 90, compressions = 1), usage.await())
        // over the limit, clamped as tui_usage clamps it; an estimate names the same numbers
        val over = async { h.port.contextUsage() }
        runCurrent()
        h.answerLatest("session.stats", stats(260_000, length = 200_000, source = "local_estimate"))
        assertEquals(ContextUsage("glm-5.4", used = 200_000L, max = 200_000L, percent = 100, compressions = 1), over.await())
    }

    @Test
    fun `zeros before a first turn are unknown, not zero percent`() = wired { h ->
        h.sessions.save(own)
        // no agent built yet (Hermes' own zeros with no length and no source); a length but no prompt; a prompt but no length
        val unknown = listOf(stats(0, length = null, source = null, compressions = 0), stats(0, compressions = 0), stats(90_000, length = null, compressions = 0))
        for (zeros in unknown) {
            val usage = async { h.port.contextUsage() }
            runCurrent()
            h.answerLatest("session.stats", zeros)
            assertEquals(ContextUsage("glm-5.4", used = null, max = null, percent = null, compressions = 0), usage.await())
        }
    }

    @Test
    fun `a refused or unreadable count is null, on either wire`() = wired { h ->
        h.sessions.save(own)
        val refused = async { h.port.contextUsage() }
        runCurrent()
        h.refuseLatest("session.stats", 4001, "not_found", """{"reason":"not_found"}""")
        assertNull(refused.await())
        val nothing = async { h.port.contextUsage() }
        runCurrent()
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last { it.contains("\"session.stats\"") }, "{}"))
        assertEquals("no figures at all: unknown, not zero, and no model named", ContextUsage("", null, null, null, 0), nothing.await())
    }

    @Test
    fun `on the older wire the counters stay session usage`() = wired(sessionAuthority = false) { h ->
        h.sessions.save(own)
        val usage = async { h.port.contextUsage() }
        runCurrent()
        assertEquals(JsonObject(mapOf("session_id" to JsonPrimitive("s-1"))), h.params("session.usage"))
        assertTrue("nothing of the authority's read", h.frames("session.stats").isEmpty())
        h.answerLatest("session.usage", """{"model":"glm-5.4","context_used":171500,"context_max":200000,"context_percent":86,"compressions":2}""")
        assertEquals(ContextUsage("glm-5.4", used = 171_500L, max = 200_000L, percent = 86, compressions = 2), usage.await())
    }
}
