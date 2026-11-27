package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ChatRenameResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class StoredChatRenameTest {
    @Test
    fun `legacy rename checks the saved identity and writes to returned runtime id`() = runTest {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (method) {
                "session.resume" -> result("""{"session_id":"runtime","session_key":"saved"}""")
                "session.title" -> result("""{"pending":false,"title":"Normalized title"}""")
                else -> error(method)
            }
        }
        assertEquals(ChatRenameResult.Renamed("Normalized title"), StoredChatRenameRpc().rename(gateway, "saved", "Title", "key"))
        assertEquals(listOf("session.resume", "session.title"), calls.map { it.first })
        assertEquals(JsonPrimitive(true), calls[0].second["omit_messages"])
        assertEquals(JsonPrimitive("runtime"), calls[1].second["session_id"])
    }

    @Test
    fun `authority rename is revision fenced and ambiguous retry repeats the exact mutation`() = runTest {
        val wire = StoredChatRenameRpc()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val gateway = GatewayClient.BoundRequests(Any()) { method, params ->
            calls += method to params
            when (calls.size) {
                1 -> result("""{"session_id":"saved","stored_session_id":"saved","revision":8,"info":{"desktop_protocol":"hermes-gateway-v1"}}""")
                2 -> result("{}")
                else -> result("""{"session_id":"saved","operation":"rename","revision":9,"title":"Title"}""")
            }
        }
        assertEquals(ChatRenameResult.Unconfirmed, wire.rename(gateway, "saved", "Title", "key"))
        val other = GatewayClient.BoundRequests(Any()) { _, _ -> error("Must not retry on a different connection") }
        assertEquals(ChatRenameResult.Unconfirmed, wire.rename(other, "saved", "Title", "key"))
        assertEquals(ChatRenameResult.Renamed("Title"), wire.rename(gateway, "saved", "Title", "key"))
        assertEquals(listOf("session.resume", "session.mutate", "session.mutate"), calls.map { it.first })
        assertEquals(calls[1], calls[2])
        assertEquals(JsonPrimitive(8), calls[1].second["expected_revision"])
        assertEquals(JsonPrimitive("key"), calls[1].second["request_id"])
        assertEquals(JsonObject(mapOf("title" to JsonPrimitive("Title"))), calls[1].second["payload"])
    }

    @Test
    fun `wrong stored identity or incomplete authority snapshot never writes`() = runTest {
        val wire = StoredChatRenameRpc()
        for (snapshot in listOf(
            """{"session_id":"runtime","session_key":"another-chat"}""",
            """{"session_id":"saved","stored_session_id":"saved","info":{"desktop_protocol":"hermes-gateway-v1"}}""",
        )) {
            val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
                assertEquals("session.resume", method)
                result(snapshot)
            }
            assertEquals(ChatRenameResult.Unavailable, wire.rename(gateway, "saved", "Title", "key"))
        }
    }

    @Test
    fun `a conflict or a pending legacy result never confirms a rename`() = runTest {
        val wire = StoredChatRenameRpc()
        val gateway = GatewayClient.BoundRequests(Any()) { method, _ ->
            if (method == "session.resume") result("""{"session_id":"runtime","session_key":"saved"}""")
            else result("""{"pending":true,"title":"Title"}""")
        }
        assertEquals(ChatRenameResult.Unconfirmed, wire.rename(gateway, "saved", "Title", "pending-key"))
        val authority = GatewayClient.BoundRequests(Any()) { method, _ ->
            if (method == "session.resume") {
                result("""{"session_id":"saved","stored_session_id":"saved","revision":8,"info":{"desktop_protocol":"hermes-gateway-v1"}}""")
            } else {
                assertEquals("session.mutate", method)
                decode(""""error":{"code":409,"message":"revision conflict"}""")
            }
        }
        assertEquals(ChatRenameResult.Rejected, wire.rename(authority, "saved", "Title", "conflict-key"))
    }

    private fun result(json: String) = decode("\"result\":$json")
    private fun decode(body: String) = GatewayWire.decode("""{"jsonrpc":"2.0","id":1,$body}""") as GatewayFrame.Response
}
