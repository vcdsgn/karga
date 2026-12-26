package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.contract.RpcException
import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ContextCompression
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * BL-65: Compress conversation is one fenced write on the session authority (`session.mutate`, `operation: "compress"`,
 * an empty payload), waited for in its own time; one retry on a fence refusal; a lost answer is Unconfirmed and goes
 * nowhere again; two taps while one is under way are one frame.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ContextCompressRpcTest {

    /** The server's answers, one per frame, as the test scripts them. */
    private class Socket {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val timeouts = mutableListOf<Long>()
        var answers: (Int) -> GatewayFrame.Response = { error("no answer scripted") }
        val wire = object : ContextCompressRpc.Wire {
            override suspend fun request(method: String, params: JsonObject, timeoutMs: Long): GatewayFrame.Response {
                calls += method to params
                timeouts += timeoutMs
                return answers(calls.size)
            }
        }

        fun ok(result: String): GatewayFrame.Response = decode("\"result\":$result")

        fun refused(code: Int, message: String, data: String? = null): GatewayFrame.Response =
            decode("\"error\":{\"code\":$code,\"message\":\"$message\"${data?.let { ",\"data\":$it" } ?: ""}}")

        fun lost(): GatewayFrame.Response = throw IOException("socket reset")

        fun firstThen(first: () -> GatewayFrame.Response, then: () -> GatewayFrame.Response) {
            answers = { if (it == 1) first() else then() }
        }

        fun decode(body: String) = GatewayWire.decode("""{"jsonrpc":"2.0","id":1,$body}""") as GatewayFrame.Response
    }

    /** What the write needs of the port: the fence the client holds, the chat's id after a read, and a lost answer. */
    private class Fences : ContextCompressRpc.Fences {
        val held = mutableMapOf<String, GatewayClient.SessionFence>("s-1" to GatewayClient.SessionFence(2, 1))
        val learned = mutableListOf<Triple<String, Long, Long>>()
        val lostWrites = mutableListOf<Pair<String, Long>>()
        var rereads = 0
        var rereadGives: GatewayClient.SessionFence? = GatewayClient.SessionFence(7, 4)
        var rereadRefusal: RpcException? = null

        override fun fence(sessionId: String): GatewayClient.SessionFence? = held[sessionId]

        override fun learn(sessionId: String, revision: Long, generation: Long) {
            learned += Triple(sessionId, revision, generation)
            held[sessionId] = GatewayClient.SessionFence(revision, generation)
        }

        override suspend fun reread(sessionId: String): String {
            rereads++
            rereadRefusal?.let { throw it }
            rereadGives?.let { held[sessionId] = it }
            return sessionId
        }

        override fun lost(sessionId: String, generation: Long) {
            lostWrites += sessionId to generation
        }
    }

    private val done = """{"session_id":"s-1","operation":"compress","revision":3,"execution_generation":2,"target_session_id":"s-1","previous_target_session_id":"s-1","message_count":9,"summary":{"headline":"Compressed: 41 → 9 messages","token_line":"Approx request size: ~90,000 → ~20,000 tokens","note":null,"noop":false}}"""

    private fun params(socket: Socket, at: Int): JsonObject = socket.calls[at].second

    @Test
    fun `the write names the chat, a request id of its own, the fences, the operation and an empty payload, and waits minutes`() = runTest {
        val socket = Socket().apply { answers = { ok(done) } }
        assertEquals(ContextCompression.Done(null, null, null), ContextCompressRpc().compress(socket.wire, "s-1", Fences()))
        val (method, write) = socket.calls.single()
        assertEquals("session.mutate", method)
        assertEquals(
            mapOf(
                "session_id" to JsonPrimitive("s-1"),
                "expected_revision" to JsonPrimitive(2),
                "expected_generation" to JsonPrimitive(1),
                "operation" to JsonPrimitive("compress"),
                "payload" to JsonObject(emptyMap()),
            ),
            write.filterKeys { it != "request_id" },
        )
        assertEquals("five minutes, not the client's limit", 5 * 60_000L, socket.timeouts.single())
    }

    @Test
    fun `Done learns the fence the answer carries`() = runTest {
        val socket = Socket().apply { answers = { ok(done) } }
        val fences = Fences()
        ContextCompressRpc().compress(socket.wire, "s-1", fences)
        assertEquals(listOf(Triple("s-1", 3L, 2L)), fences.learned)
    }

    @Test
    fun `nothing to compress is Noop, with no fence learned and nothing written again`() = runTest {
        val socket = Socket().apply { answers = { ok("""{"session_id":"s-1","operation":"compress","status":"noop","summary":{"headline":"No changes from compression: 4 messages","token_line":"Approx request size: ~9,000 tokens (unchanged)","note":null,"noop":true}}""") } }
        val fences = Fences()
        assertEquals(ContextCompression.Noop, ContextCompressRpc().compress(socket.wire, "s-1", fences))
        assertEquals("a noop carries no revision: nothing is learned", emptyList<Triple<String, Long, Long>>(), fences.learned)
        assertEquals(1, socket.calls.size)
    }

    @Test
    fun `a reply that runs is Busy, and nothing else is asked`() = runTest {
        val socket = Socket().apply { answers = { refused(4001, "session_busy", """{"reason":"session_busy"}""") } }
        assertEquals(ContextCompression.Busy, ContextCompressRpc().compress(socket.wire, "s-1", Fences()))
        assertEquals(1, socket.calls.size)
    }

    @Test
    fun `a summary the model could not write is Failed with Hermes' headline`() = runTest {
        for (flag in listOf("aborted", "blocked_by_data_policy", "refused_would_grow")) {
            val headline = "Compression aborted: 41 messages preserved"
            val socket = Socket().apply {
                answers = { ok("""{"session_id":"s-1","operation":"compress","revision":3,"execution_generation":2,"message_count":41,"summary":{"headline":"$headline","token_line":"~90,000 tokens (unchanged)","note":"Summary generation failed; no messages were removed.","$flag":true,"noop":false}}""") }
            }
            assertEquals(ContextCompression.Failed(headline), ContextCompressRpc().compress(socket.wire, "s-1", Fences()))
        }
    }

    @Test
    fun `a fence refusal is retried once under the fresh fences, under a new request id`() = runTest {
        val socket = Socket().apply {
            firstThen({ refused(4001, "revision_conflict", """{"reason":"revision_conflict","revision":5,"execution_generation":3}""") }) { ok(done) }
        }
        val fences = Fences()
        assertEquals(ContextCompression.Done(null, null, null), ContextCompressRpc().compress(socket.wire, "s-1", fences))
        val again = params(socket, 1)
        assertEquals(5L, again.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(3L, again.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertNotEquals("a refused write is not replayed", params(socket, 0).getValue("request_id"), again.getValue("request_id"))
    }

    @Test
    fun `a fence refusal without counters reads the chat once, and two refusals end Failed`() = runTest {
        val socket = Socket().apply {
            answers = { if (it == 1) refused(4001, "stale_generation", """{"reason":"stale_generation"}""") else refused(4001, "revision_conflict", """{"reason":"revision_conflict","revision":9,"execution_generation":9}""") }
        }
        val fences = Fences()
        assertEquals(ContextCompression.Failed(null), ContextCompressRpc().compress(socket.wire, "s-1", fences))
        assertEquals(1, fences.rereads)
        assertEquals(7L, params(socket, 1).getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals("one retry, no more", 2, socket.calls.size)
    }

    @Test
    fun `a gateway without the write, and any other refusal, is Failed with no words`() = runTest {
        val refusals = listOf(
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":4001,"message":"compression_checkpoint_required","data":{"reason":"compression_checkpoint_required"}}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":4001,"message":"permission_denied","data":{"reason":"permission_denied"}}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":4001,"message":"runtime_coordination_required","data":{"reason":"runtime_coordination_required"}}}""",
        )
        for (refusal in refusals) {
            val socket = Socket().apply { answers = { GatewayWire.decode(refusal) as GatewayFrame.Response } }
            assertEquals(ContextCompression.Failed(null), ContextCompressRpc().compress(socket.wire, "s-1", Fences()))
            assertEquals("nothing is retried", 1, socket.calls.size)
        }
    }

    @Test
    fun `a lost answer is Unconfirmed, kept under the generation it was fenced by, and sent again by nobody`() = runTest {
        val socket = Socket().apply { answers = { lost() } }
        val rpc = ContextCompressRpc()
        val fences = Fences()
        assertEquals(ContextCompression.Unconfirmed, rpc.compress(socket.wire, "s-1", fences))
        assertEquals(listOf("s-1" to 1L), fences.lostWrites)
        // a second tap is a new write under the fences the client holds, never a repeat of the first
        socket.answers = { socket.ok(done) }
        assertEquals(ContextCompression.Done(null, null, null), rpc.compress(socket.wire, "s-1", fences))
        assertEquals(2, socket.calls.size)
        assertNotEquals(params(socket, 0).getValue("request_id"), params(socket, 1).getValue("request_id"))
    }

    @Test
    fun `an answer that is not the compression's says nothing of the write`() = runTest {
        val others = listOf(
            """{"session_id":"other","operation":"compress","revision":3,"execution_generation":2}""",
            """{"session_id":"s-1","operation":"model","revision":3,"execution_generation":2}""",
        )
        for (answer in others) {
            val socket = Socket().apply { answers = { ok(answer) } }
            val fences = Fences()
            assertEquals(ContextCompression.Unconfirmed, ContextCompressRpc().compress(socket.wire, "s-1", fences))
            assertEquals(listOf("s-1" to 1L), fences.lostWrites)
        }
    }

    @Test
    fun `two taps while one is under way are one frame, answered alike`() = runTest {
        val socket = Socket()
        val answer = CompletableDeferred<GatewayFrame.Response>()
        val wire = object : ContextCompressRpc.Wire {
            override suspend fun request(method: String, params: JsonObject, timeoutMs: Long): GatewayFrame.Response {
                socket.calls += method to params
                return answer.await()
            }
        }
        val rpc = ContextCompressRpc()
        val fences = Fences()
        val first = async { rpc.compress(wire, "s-1", fences) }
        runCurrent()
        val second = async { rpc.compress(wire, "s-1", fences) }
        runCurrent()
        assertEquals("one write for two taps, the second waits on the first", 1, socket.calls.size)
        answer.complete(socket.ok(done))
        assertEquals(ContextCompression.Done(null, null, null), first.await())
        assertEquals(ContextCompression.Done(null, null, null), second.await())
        assertEquals(1, socket.calls.size)
    }

    @Test
    fun `a client that holds no fence for the chat yet reads it once, and a refused read is Failed with nothing written`() = runTest {
        val socket = Socket().apply { answers = { decode("\"result\":$done") } }
        val fences = Fences().apply { held.clear() }
        assertEquals(ContextCompression.Done(null, null, null), ContextCompressRpc().compress(socket.wire, "s-1", fences))
        assertEquals(1, fences.rereads)
        assertEquals(4L, params(socket, 0).getValue("expected_generation").jsonPrimitive.longOrNull)

        val refused = Fences().apply { held.clear(); rereadRefusal = RpcException(4001, "session not found") }
        val nothing = Socket().apply { answers = { decode("\"result\":$done") } }
        assertEquals(ContextCompression.Failed(null), ContextCompressRpc().compress(nothing.wire, "s-1", refused))
        assertEquals(emptyList<Pair<String, JsonObject>>(), nothing.calls)
    }
}
