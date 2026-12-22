package com.karga.android.net

import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.RpcError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What a refusal of a session verb means for the chat it names, from the words Hermes answers with: one classifier
 * for the chat port, the client and the cron channel, which each read 4001 their own way before (BL-07). The rows
 * are the wire's shapes: Hermes 1.0 answers every refusal with code 4001 and says why in `data.reason` and in
 * `message` (`gateway/session_controls.py`); older gateways said `session not found` with 4001 or 4007; 5001 is
 * Hermes' "not ready".
 */
class RefusalTest {

    private fun data(json: String?): JsonElement? = json?.let { Json.parseToJsonElement(it) }

    private fun classified(code: Int, message: String, data: String? = null): Refusal =
        RpcException(code, message, data(data)).refusal()

    @Test
    fun `a refusal is read from its code, its message and its data`() {
        val gone = listOf(
            // Hermes 1.0: the reason in the data and in the message
            Triple(4001, "not_found", """{"reason":"not_found"}"""),
            // older gateways: the words alone, under either code
            Triple(4001, "session not found", null),
            Triple(4007, "session not found", null),
            Triple(4001, "Session Not Found", null),
            // one of the two alone is enough
            Triple(4001, "no session", """{"reason":"not_found"}"""),
            Triple(4001, "session not found", """{"reason":"deleted"}"""),
        )
        val attachFirst = listOf(
            // Hermes 1.0: this socket is not attached to the chat (gateway/session_contract.py, SUBSCRIPTION_REQUIRED)
            Triple(4001, "permission_denied", """{"reason":"permission_denied","field":"subscription","detail":"resume required"}"""),
            Triple(4001, "permission_denied", """{"reason":"permission_denied","field":"subscription"}"""),
            Triple(4001, "permission_denied", """{"reason":"permission_denied","detail":"resume required"}"""),
            Triple(4001, "resume required", """{"reason":"permission_denied"}"""),
            // the chat runs under another generation: resumed, it is the current one
            Triple(4001, "stale_generation", """{"reason":"stale_generation","execution_generation":3}"""),
            Triple(4001, "stale_generation", null),
        )
        val tryLater = listOf(
            Triple(4001, "runtime_draining", """{"reason":"runtime_draining","field":"profile","detail":"the profile is still starting"}"""),
            Triple(4001, "runtime_retired", """{"reason":"runtime_retired"}"""),
            Triple(4001, "storage_unavailable", """{"reason":"storage_unavailable","cause":"disk_full"}"""),
            // Hermes' "not ready", whatever its words
            Triple(5001, "storage_unavailable", """{"reason":"storage_unavailable"}"""),
            Triple(5001, "database is locked", null),
        )
        val refused = listOf(
            Triple(4001, "invalid_params", """{"reason":"invalid_params","fields":{"text":"missing"}}"""),
            Triple(4001, "session_busy", """{"reason":"session_busy"}"""),
            // a permission that is not about the subscription is a real refusal
            Triple(4001, "permission_denied", """{"reason":"permission_denied"}"""),
            Triple(4001, "permission_denied", """{"reason":"permission_denied","field":"toolset"}"""),
            // 4001 with other words is not a session that is gone
            Triple(4001, "write failed", null),
            Triple(4001, "write failed", """{"reason":"write_failed"}"""),
            Triple(4090, "Session bot-chat already has a live owner", null),
            Triple(-32601, "method not found", """{"reason":"unknown_method"}"""),
            // 4007 with other words either
            Triple(4007, "session_key required", null),
        )
        for ((code, message, data) in gone) assertEquals("gone: $code $message $data", Refusal.Gone, classified(code, message, data))
        for ((code, message, data) in attachFirst) assertEquals("attach first: $code $message $data", Refusal.AttachFirst, classified(code, message, data))
        for ((code, message, data) in tryLater) assertEquals("try later: $code $message $data", Refusal.TryLater, classified(code, message, data))
        for ((code, message, data) in refused) assertEquals("refused: $code $message $data", Refusal.Refused, classified(code, message, data))
    }

    @Test
    fun `the same classifier reads an error object`() {
        assertEquals(Refusal.Gone, RpcError(4001, "not_found", data("""{"reason":"not_found"}""")).refusal())
        assertEquals(Refusal.AttachFirst, RpcError(4001, "permission_denied", data("""{"reason":"permission_denied","field":"subscription","detail":"resume required"}""")).refusal())
        assertEquals(Refusal.TryLater, RpcError(5001, "storage_unavailable", data("""{"reason":"storage_unavailable"}""")).refusal())
        assertEquals(Refusal.Refused, RpcError(4001, "invalid_params", data("""{"reason":"invalid_params"}""")).refusal())
    }

    @Test
    fun `the words of a refusal are Hermes' message, with the detail it named`() {
        assertEquals(
            "runtime_draining: the profile is still starting",
            RpcException(4001, "runtime_draining", data("""{"reason":"runtime_draining","detail":"the profile is still starting"}""")).refusalText(),
        )
        assertEquals("invalid_params", RpcException(4001, "invalid_params", data("""{"reason":"invalid_params","fields":{"text":"missing"}}""")).refusalText())
        assertEquals("session_busy", RpcException(4001, "session_busy").refusalText())
    }

    @Test
    fun `data it cannot read is no reason`() {
        assertEquals(Refusal.Refused, RpcException(4001, "invalid_params", Json.parseToJsonElement("""[1,2]""")).refusal())
        assertEquals(Refusal.Gone, RpcException(4001, "not_found", Json.parseToJsonElement("""{"reason":{"nested":true}}""")).refusal())
        assertEquals(Refusal.Refused, RpcException(4001, "invalid_params", Json.parseToJsonElement("""{"reason":{"nested":true}}""")).refusal())
    }
}
