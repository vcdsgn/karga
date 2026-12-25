package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.contract.RpcException
import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ChatBranchResult
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * BL-21: Branch from here is one fenced write on the session authority (`session.mutate`, `operation: "branch"`, the
 * reply's row as `through_message_id`), with the request id retained for a repeat under the same key, one retry on a
 * fence refusal with fresh fences, one after the chat is resumed, and no fallback of any kind.
 */
class ReplyBranchRpcTest {

    /** The server's answers, one per frame, as the test scripts them. */
    private class Socket {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var answers: (Int) -> GatewayFrame.Response = { error("no answer scripted") }
        val bound = GatewayClient.BoundRequests(this) { method, params ->
            calls += method to params
            answers(calls.size)
        }

        fun ok(result: String): GatewayFrame.Response = decode("\"result\":$result")

        fun refused(code: Int, message: String, data: String? = null): GatewayFrame.Response =
            decode("\"error\":{\"code\":$code,\"message\":\"$message\"${data?.let { ",\"data\":$it" } ?: ""}}")

        fun lost(): GatewayFrame.Response = throw IOException("socket reset")

        /** Answers the first frame with [first] and the rest with [then]; both are made as asked, so one may throw. */
        fun firstThen(first: () -> GatewayFrame.Response, then: () -> GatewayFrame.Response) {
            answers = { if (it == 1) first() else then() }
        }

        fun decode(body: String) = GatewayWire.decode("""{"jsonrpc":"2.0","id":1,$body}""") as GatewayFrame.Response

        /** A whole frame, as the server sent it. */
        fun frame(text: String) = GatewayWire.decode(text) as GatewayFrame.Response
    }

    /** What the write needs of the port: the fence the client holds, and the chat's id after a read or a resume. */
    private class Fences : ReplyBranchRpc.Fences {
        val held = mutableMapOf<String, GatewayClient.SessionFence>("s-1" to GatewayClient.SessionFence(2, 1))

        /** Each learning of counters, as it came: a refusal's, then the answer's. */
        val learned = mutableListOf<Triple<String, Long, Long>>()
        var rereads = 0
        var recoveries = 0

        /** What a read names for the chat: null when the gateway names none. */
        var rereadGives: GatewayClient.SessionFence? = GatewayClient.SessionFence(7, 4)

        /** A refusal of that read, when the test gives one. */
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

        override suspend fun recover(): String {
            recoveries++
            held["rt-2"] = GatewayClient.SessionFence(3, 3)
            return "rt-2"
        }
    }

    private val branched = """{"session_id":"s-1","operation":"branch","revision":3,"execution_generation":2,"branched_session_id":"child-1","copied_messages":4}"""

    private fun params(socket: Socket, at: Int): JsonObject = socket.calls[at].second

    private fun rowOf(write: JsonObject) = (write["payload"] as JsonObject)["through_message_id"]

    @Test
    fun `the write names the chat, a request id of its own, the fences, the operation and the reply's row`() = runTest {
        val socket = Socket().apply { answers = { ok(branched) } }
        assertEquals(ChatBranchResult.Created("child-1"), ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", Fences()))
        val (method, write) = socket.calls.single()
        assertEquals("session.mutate", method)
        assertEquals(
            mapOf(
                "session_id" to JsonPrimitive("s-1"),
                "expected_revision" to JsonPrimitive(2),
                "expected_generation" to JsonPrimitive(1),
                "operation" to JsonPrimitive("branch"),
                "payload" to JsonObject(mapOf("through_message_id" to JsonPrimitive(41))),
            ),
            write.filterKeys { it != "request_id" },
        )
        assertNotEquals("the key names the attempt on the phone; the wire carries an id of its own, kept for a repeat", "key-1", write.getValue("request_id").jsonPrimitive.content)
    }

    @Test
    fun `a lost answer keeps the write, and the next tap with the same key replays the very same frame`() = runTest {
        val socket = Socket().apply { firstThen({ lost() }) { ok(branched) } }
        val rpc = ReplyBranchRpc()
        assertEquals(ChatBranchResult.Unconfirmed, rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences()))
        assertEquals(ChatBranchResult.Created("child-1"), rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences()))
        assertEquals(2, socket.calls.size)
        assertEquals("the same write, as it went", socket.calls[0], socket.calls[1])
    }

    @Test
    fun `an answered write is not kept, and another reply is another write`() = runTest {
        val socket = Socket().apply { answers = { ok(branched) } }
        val rpc = ReplyBranchRpc()
        rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences())
        rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences())
        assertNotEquals(params(socket, 0).getValue("request_id"), params(socket, 1).getValue("request_id"))
        rpc.branch(socket.bound, "s-1", 42L, "key-2", Fences())
        assertEquals(JsonPrimitive(42), rowOf(params(socket, 2)))
        rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences())
        assertNotEquals("and the same reply again is a new write too", params(socket, 3).getValue("request_id"), params(socket, 2).getValue("request_id"))
    }

    @Test
    fun `a fence refusal is retried once with the fresh fences the refusal carried, under a new request id`() = runTest {
        val socket = Socket().apply {
            firstThen({ refused(4001, "revision_conflict", """{"reason":"revision_conflict","revision":5,"execution_generation":3}""") }) { ok(branched) }
        }
        val fences = Fences()
        assertEquals(ChatBranchResult.Created("child-1"), ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", fences))
        assertEquals("the refusal's counters, then the answer's", listOf(Triple("s-1", 5L, 3L), Triple("s-1", 3L, 2L)), fences.learned)
        val again = params(socket, 1)
        assertEquals(5L, again.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(3L, again.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertNotEquals("a refused write is not replayed", params(socket, 0).getValue("request_id"), again.getValue("request_id"))
        assertEquals("the row is the same", JsonPrimitive(41), rowOf(again))
    }

    @Test
    fun `a fence refusal without counters reads the chat again, and asks once more`() = runTest {
        val socket = Socket().apply { firstThen({ refused(4001, "stale_generation", """{"reason":"stale_generation"}""") }) { ok(branched) } }
        val fences = Fences()
        assertEquals(ChatBranchResult.Created("child-1"), ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", fences))
        assertEquals(1, fences.rereads)
        assertEquals(7L, params(socket, 1).getValue("expected_revision").jsonPrimitive.longOrNull)
    }

    @Test
    fun `two refusals on the fences end Rejected`() = runTest {
        val socket = Socket().apply { answers = { refused(4001, "revision_conflict", """{"reason":"revision_conflict","revision":${it + 4},"execution_generation":3}""") } }
        assertEquals(ChatBranchResult.Rejected, ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", Fences()))
        assertEquals("one retry, no more", 2, socket.calls.size)
    }

    @Test
    fun `a chat the server does not hold under that id, or a socket not attached to it, is resumed once and asked again`() = runTest {
        for (data in listOf("""{"reason":"not_found"}""", """{"reason":"permission_denied","field":"subscription"}""")) {
            val socket = Socket().apply { firstThen({ refused(4001, "refused", data) }) { ok(branched.replace("s-1", "rt-2")) } }
            val fences = Fences()
            assertEquals(ChatBranchResult.Created("child-1"), ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", fences))
            assertEquals("resumed once", 1, fences.recoveries)
            assertEquals("under the id the server gives the chat now", JsonPrimitive("rt-2"), params(socket, 1)["session_id"])
            assertEquals(3L, params(socket, 1).getValue("expected_revision").jsonPrimitive.longOrNull)
        }
    }

    @Test
    fun `no session authority for the write is Unsupported, and so is a gateway without the method`() = runTest {
        val refusals = listOf(
            """{"jsonrpc":"2.0","id":1,"error":{"code":4001,"message":"runtime_coordination_required","data":{"reason":"runtime_coordination_required"}}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""",
        )
        for (refusal in refusals) {
            val socket = Socket().apply { answers = { frame(refusal) } }
            assertEquals(ChatBranchResult.Unsupported, ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", Fences()))
            assertEquals("nothing is retried", 1, socket.calls.size)
        }
    }

    @Test
    fun `any other refusal is Rejected, and nothing else is asked`() = runTest {
        for (reason in listOf("invalid_params", "session_busy", "permission_denied")) {
            val socket = Socket().apply { answers = { refused(4001, reason, """{"reason":"$reason"}""") } }
            assertEquals(ChatBranchResult.Rejected, ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", Fences()))
            assertEquals(1, socket.calls.size)
        }
    }

    @Test
    fun `an answer that names no child, or another chat, is Unconfirmed and the write stays for a repeat`() = runTest {
        val notBranched = listOf(
            """{"session_id":"s-1","operation":"branch","revision":3,"execution_generation":2}""",
            """{"session_id":"other","operation":"branch","revision":3,"execution_generation":2,"branched_session_id":"child-1"}""",
            """{"session_id":"s-1","operation":"model","revision":3,"execution_generation":2}""",
        )
        for (answer in notBranched) {
            val socket = Socket().apply { answers = { decode(if (it == 1) "\"result\":$answer" else "\"result\":$branched") } }
            val rpc = ReplyBranchRpc()
            assertEquals(ChatBranchResult.Unconfirmed, rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences()))
            assertEquals(ChatBranchResult.Created("child-1"), rpc.branch(socket.bound, "s-1", 41L, "key-1", Fences()))
            assertEquals("replayed as it went", socket.calls[0], socket.calls[1])
        }
    }

    @Test
    fun `a client that holds no fence for the chat yet reads it once, and the write goes under the fences the read named`() = runTest {
        val socket = Socket().apply { answers = { ok(branched) } }
        val fences = Fences().apply { held.clear() }
        assertEquals(ChatBranchResult.Created("child-1"), ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", fences))
        assertEquals("read once, for the fences", 1, fences.rereads)
        val write = params(socket, 0)
        assertEquals(7L, write.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(4L, write.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertEquals("and written once", 1, socket.calls.size)
    }

    @Test
    fun `a read that names no fence leaves it Unsupported, and a refused one Rejected, with nothing written`() = runTest {
        val namesNone: Fences.() -> Unit = { rereadGives = null }
        val refused: Fences.() -> Unit = { rereadRefusal = RpcException(4001, "session not found", JsonObject(mapOf("reason" to JsonPrimitive("not_found")))) }
        for ((read, expected) in listOf(namesNone to ChatBranchResult.Unsupported, refused to ChatBranchResult.Rejected)) {
            val socket = Socket().apply { answers = { ok(branched) } }
            val fences = Fences().apply { held.clear(); read() }
            assertEquals(expected, ReplyBranchRpc().branch(socket.bound, "s-1", 41L, "key-1", fences))
            assertEquals("nothing is written", emptyList<Pair<String, JsonObject>>(), socket.calls)
            assertEquals("read once", 1, fences.rereads)
        }
    }
}
