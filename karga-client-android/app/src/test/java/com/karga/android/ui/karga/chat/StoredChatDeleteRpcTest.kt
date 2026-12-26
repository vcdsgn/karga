package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ChatDeleteResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-24: deleting a stored chat on both wires. On the session authority's (Hermes 1.0) `session.delete` does not exist:
 * the delete is `session.mutate operation=delete` behind the revision and the generation, read by a resume whose rows
 * are left out. On an older gateway it is `session.delete` by the saved key.
 */
class StoredChatDeleteRpcTest {
    /** `session.resume`'s answer on the authority's wire: the fences, the protocol, no rows needed. */
    private val fences = """{"session_id":"saved","stored_session_id":"saved","revision":8,"execution_generation":3,"info":{"desktop_protocol":"hermes-gateway-v1"}}"""

    /** `session.mutate operation=delete`'s answer (`_mutation.py`: the listed id, the revision after, the ids taken). */
    private val deleted = """{"session_id":"saved","revision":9,"execution_generation":3,"operation":"delete","deleted_ids":["saved"]}"""

    /** A fence refusal: the fresh fences ride on it (`gateway/session_controls.py` `mutate`). */
    private val conflict = """{"code":4001,"message":"revision_conflict","data":{"reason":"revision_conflict","field":"expected_revision","revision":9,"execution_generation":4}}"""

    private val stale = """{"code":4001,"message":"stale_generation","data":{"reason":"stale_generation","revision":8,"execution_generation":4}}"""

    private val busy = """{"code":4001,"message":"session_busy","data":{"reason":"session_busy"}}"""

    private val gone = """{"code":4001,"message":"not_found","data":{"reason":"not_found"}}"""

    private val write = JsonObject(
        mapOf(
            "session_id" to JsonPrimitive("saved"),
            "request_id" to JsonPrimitive("key"),
            "expected_revision" to JsonPrimitive(8),
            "expected_generation" to JsonPrimitive(3),
            "operation" to JsonPrimitive("delete"),
            "payload" to JsonObject(emptyMap()),
        ),
    )

    @Test
    fun `on the authority's wire the delete is session_mutate behind the revision and the generation`() = runTest {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (method) {
                "session.resume" -> result(fences)
                "session.mutate" -> result(deleted)
                else -> error(method)
            }
        }
        assertEquals(ChatDeleteResult.Deleted, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
        assertEquals(listOf("session.resume", "session.mutate"), calls.map { it.first })
        assertEquals("the fences are read with the rows and the history left out", setOf("session_id", "defer_history", "omit_messages"), calls[0].second.keys)
        assertEquals(JsonPrimitive("saved"), calls[0].second["session_id"])
        assertEquals(write, calls[1].second)
    }

    @Test
    fun `on the older wire the delete is session_delete by the saved key`() = runTest {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (method) {
                "session.resume" -> result("""{"session_id":"runtime","session_key":"saved"}""")
                else -> result("""{"deleted":"saved"}""")
            }
        }
        assertEquals(ChatDeleteResult.Deleted, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
        assertEquals(listOf("session.resume", "session.delete"), calls.map { it.first })
        assertEquals(JsonObject(mapOf("session_id" to JsonPrimitive("saved"))), calls[1].second)
    }

    @Test
    fun `on the older wire a chat Hermes is in is Busy, and one it no longer has is Deleted`() = runTest {
        val wire = StoredChatDeleteRpc()
        val active = GatewayClient.BoundRequests(Any()) { method, _ ->
            if (method == "session.resume") result("""{"session_id":"runtime","session_key":"saved"}""") else decode(""""error":{"code":4023,"message":"cannot delete an active session"}""")
        }
        assertEquals(ChatDeleteResult.Busy, wire.delete(active, "saved", "key-1"))
        val missing = GatewayClient.BoundRequests(Any()) { method, _ ->
            if (method == "session.resume") result("""{"session_id":"runtime","session_key":"saved"}""") else decode(""""error":{"code":4007,"message":"session not found"}""")
        }
        assertEquals(ChatDeleteResult.Deleted, wire.delete(missing, "saved", "key-2"))
    }

    @Test
    fun `a fence refusal with the fresh fences on it is tried once more, under a request id of its own`() = runTest {
        for ((refusal, freshRevision) in listOf(conflict to 9L, stale to 8L)) {
            val wire = StoredChatDeleteRpc()
            val calls = mutableListOf<Pair<String, JsonObject>>()
            val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
                calls += method to params
                when (calls.size) {
                    1 -> result(fences)
                    2 -> decode(""""error":$refusal""")
                    else -> result(deleted)
                }
            }
            assertEquals(ChatDeleteResult.Deleted, wire.delete(gateway, "saved", "key"))
            assertEquals("the fences are read once", listOf("session.resume", "session.mutate", "session.mutate"), calls.map { it.first })
            assertEquals(JsonPrimitive(freshRevision), calls[2].second["expected_revision"])
            assertEquals(JsonPrimitive(4), calls[2].second["expected_generation"])
            assertNotEquals("a new request id", calls[1].second.getValue("request_id"), calls[2].second.getValue("request_id"))
            assertTrue(calls[2].second.getValue("request_id").jsonPrimitive.content.isNotBlank())
            assertEquals(write.keys, calls[2].second.keys)
        }
    }

    @Test
    fun `a fence refusal twice is Rejected`() = runTest {
        val calls = mutableListOf<String>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
            calls += method
            if (method == "session.resume") result(fences) else decode(""""error":$conflict""")
        }
        assertEquals(ChatDeleteResult.Rejected, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
        assertEquals(listOf("session.resume", "session.mutate", "session.mutate"), calls)
    }

    @Test
    fun `a fence refusal without fresh fences on it is Rejected at once`() = runTest {
        val calls = mutableListOf<String>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
            calls += method
            if (method == "session.resume") result(fences) else decode(""""error":{"code":4001,"message":"revision_conflict","data":{"reason":"revision_conflict"}}""")
        }
        assertEquals(ChatDeleteResult.Rejected, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
        assertEquals(listOf("session.resume", "session.mutate"), calls)
    }

    @Test
    fun `busy is Busy, and any other refusal is Rejected`() = runTest {
        for ((refusal, expected) in listOf(
            busy to ChatDeleteResult.Busy,
            """{"code":4001,"message":"unknown_execution","data":{"reason":"unknown_execution"}}""" to ChatDeleteResult.Busy,
            """{"code":4001,"message":"permission_denied","data":{"reason":"permission_denied"}}""" to ChatDeleteResult.Rejected,
            """{"code":4001,"message":"runtime_draining","data":{"reason":"runtime_draining"}}""" to ChatDeleteResult.Rejected,
            """{"code":-32601,"message":"Method not found"}""" to ChatDeleteResult.Rejected,
        )) {
            val calls = mutableListOf<String>()
            val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
                calls += method
                if (method == "session.resume") result(fences) else decode(""""error":$refusal""")
            }
            assertEquals("$refusal", expected, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
            assertEquals("one write, whatever it said", listOf("session.resume", "session.mutate"), calls)
        }
    }

    @Test
    fun `a chat the server no longer has is Deleted on the resume, and nothing is written`() = runTest {
        val calls = mutableListOf<String>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
            calls += method
            decode(""""error":$gone""")
        }
        assertEquals(ChatDeleteResult.Deleted, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
        assertEquals(listOf("session.resume"), calls)
    }

    @Test
    fun `a chat the server no longer has is Deleted on the write too`() = runTest {
        for (refusal in listOf(gone, """{"code":4007,"message":"session not found"}""")) {
            val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
                if (method == "session.resume") result(fences) else decode(""""error":$refusal""")
            }
            assertEquals(ChatDeleteResult.Deleted, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
        }
    }

    @Test
    fun `a lost answer keeps the write, and the same key sends it again word for word`() = runTest {
        val wire = StoredChatDeleteRpc()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (calls.size) {
                1 -> result(fences)
                2 -> result("{}")
                3 -> result(deleted)
                4 -> result(fences)
                else -> result(deleted)
            }
        }
        assertEquals(ChatDeleteResult.Unconfirmed, wire.delete(gateway, "saved", "key"))
        assertEquals(ChatDeleteResult.Deleted, wire.delete(gateway, "saved", "key"))
        assertEquals("the write again, word for word, and no resume", listOf("session.resume", "session.mutate", "session.mutate"), calls.map { it.first })
        assertEquals(calls[1], calls[2])
        // answered, the write is not kept any more: the same key reads the fences again
        assertEquals(ChatDeleteResult.Deleted, wire.delete(gateway, "saved", "key"))
        assertEquals(listOf("session.resume", "session.mutate", "session.mutate", "session.resume", "session.mutate"), calls.map { it.first })
    }

    @Test
    fun `the same key on another connection is a new write, as the fences are read again`() = runTest {
        val wire = StoredChatDeleteRpc()
        val first = GatewayClient.BoundRequests(Any()) { method, _ -> if (method == "session.resume") result(fences) else result("{}") }
        assertEquals(ChatDeleteResult.Unconfirmed, wire.delete(first, "saved", "key"))
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val second = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            if (method == "session.resume") result(fences) else result(deleted)
        }
        assertEquals(ChatDeleteResult.Deleted, wire.delete(second, "saved", "key"))
        assertEquals(listOf("session.resume", "session.mutate"), calls.map { it.first })
        assertNotEquals("under a request id of its own", "key", calls[1].second.getValue("request_id").jsonPrimitive.content)
    }

    @Test
    fun `a different key is a new write`() = runTest {
        val wire = StoredChatDeleteRpc()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (calls.size) {
                1 -> result(fences)
                2 -> result("{}")
                3 -> result(fences.replace("\"revision\":8", "\"revision\":9"))
                else -> result(deleted)
            }
        }
        assertEquals(ChatDeleteResult.Unconfirmed, wire.delete(gateway, "saved", "key-1"))
        assertEquals(ChatDeleteResult.Deleted, wire.delete(gateway, "saved", "key-2"))
        assertEquals(listOf("session.resume", "session.mutate", "session.resume", "session.mutate"), calls.map { it.first })
        assertEquals(JsonPrimitive(9), calls[3].second["expected_revision"])
    }

    @Test
    fun `an incomplete snapshot or a chat another than the one named writes nothing`() = runTest {
        for (snapshot in listOf(
            """{"session_id":"saved","stored_session_id":"saved","revision":8,"info":{"desktop_protocol":"hermes-gateway-v1"}}""",
            """{"session_id":"saved","stored_session_id":"saved","execution_generation":3,"info":{"desktop_protocol":"hermes-gateway-v1"}}""",
            """{"session_id":"runtime","stored_session_id":"saved","revision":8,"execution_generation":3,"info":{"desktop_protocol":"hermes-gateway-v1"}}""",
            """{"session_id":"saved","session_key":"another-chat"}""",
            """{"session_id":"saved","session_key":"saved","revision":8}""",
        )) {
            val calls = mutableListOf<String>()
            val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
                calls += method
                result(snapshot)
            }
            assertEquals(snapshot, ChatDeleteResult.Rejected, StoredChatDeleteRpc().delete(gateway, "saved", "key"))
            assertEquals("nothing is written", listOf("session.resume"), calls)
        }
    }

    @Test
    fun `an answer that confirms nothing is Unconfirmed, and the write stays for the same key`() = runTest {
        val wire = StoredChatDeleteRpc()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (calls.size) {
                1 -> result(fences)
                2 -> result("""{"session_id":"saved","operation":"delete","revision":9,"execution_generation":3}""")
                3 -> result("""{"session_id":"another","operation":"delete","deleted_ids":["saved"]}""")
                4 -> result(deleted)
                else -> error("${calls.size}")
            }
        }
        assertEquals("no ids taken", ChatDeleteResult.Unconfirmed, wire.delete(gateway, "saved", "key"))
        assertEquals("another chat's answer", ChatDeleteResult.Unconfirmed, wire.delete(gateway, "saved", "key"))
        assertEquals(ChatDeleteResult.Deleted, wire.delete(gateway, "saved", "key"))
        assertEquals(calls[1], calls[2])
        assertEquals(calls[1], calls[3])
    }

    private fun result(json: String) = decode("\"result\":$json")
    private fun decode(body: String) = GatewayWire.decode("""{"jsonrpc":"2.0","id":1,$body}""") as GatewayFrame.Response
}
