package com.karga.android.contract

import com.karga.android.contract.generated.ApprovalRespondParams
import com.karga.android.contract.generated.ClientCapabilitiesParams
import com.karga.android.contract.generated.FileAttachParams
import com.karga.android.contract.generated.ImageAttachBytesParams
import com.karga.android.contract.generated.PromptSubmitParams
import com.karga.android.contract.generated.RequestAnswerParams
import com.karga.android.contract.generated.SessionEventsSinceParams
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A15 wire-format pins: the app's ACTUAL outbound bytes carry the OpenRPC
 * property names EXACTLY — no case transformation anywhere in the stack
 * (models → GatewayJson → Gateway builders). Expected key sets are frozen
 * from gateway-contract.openrpc.json sha 4b9af68ba24eba30 (the same source
 * the generator reads; regeneration against it produces zero diff).
 *
 * Context: the live 4000 "Extra inputs are not permitted" replication used
 * hand-written camelCase probe payloads ({sessionId}, {capabilities}) —
 * this suite proves the app never emits those shapes. session.most_recent
 * worked live because its only property is `profile` (no underscore) and
 * we omit the null default, so that call sends exactly what the schema
 * allows.
 */
class WireContractSnakeCaseTest {

    private fun paramKeys(wire: String) =
        GatewayJson.parseToJsonElement(wire).jsonObject.getValue("params").jsonObject.keys

    private fun assertKeys(wire: String, expected: Set<String>, message: String = "exact wire keys") {
        assertEquals(message, expected, paramKeys(wire))
    }

    @Test
    fun `session create params carry source and profile on the wire`() {
        val wire = GatewayWire.request(
            15,
            "session.create",
            com.karga.android.contract.generated.SessionCreateParams(
                source = "karga",
                profile = com.karga.android.net.ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
            ),
            com.karga.android.contract.generated.SessionCreateParams.serializer(),
        )
        assertKeys(wire, setOf("source", "profile"))
        assertEquals(
            "profile value rides the wire verbatim",
            "default",
            GatewayJson.parseToJsonElement(wire).jsonObject.getValue("params").jsonObject["profile"]?.let { (it as JsonPrimitive).content },
        )
    }

    @Test
    fun `prompt submit params carry exactly the openrpc keys`() {
        val wire = Gateway.promptSubmit(id = 7, sessionId = "s1", text = "hello", queued = true)
        assertKeys(
            wire,
            setOf("session_id", "text", "queued"),
            "emitted keys must be the snake_case schema names, present-when-set only",
        )
        // every optional null is absent (explicitNulls=false), nothing camelCase leaks
        val quiet = Gateway.promptSubmit(id = 8, sessionId = "s1", text = "x")
        assertKeys(quiet, setOf("session_id", "text"), "unset optionals stay off the wire")
    }

    @Test
    fun `client capabilities params are exactly server_requests`() {
        assertKeys(
            Gateway.capabilities(9),
            setOf("server_requests"),
            "the live 4000 probe shape {capabilities:[]} is impossible from this app",
        )
    }

    @Test
    fun `session events since params carry last_seen and session_id`() {
        assertKeys(
            Gateway.eventsSince(10, "s1", 42),
            setOf("session_id", "last_seen"),
        )
    }

    @Test
    fun `approval respond params carry the snake_case keys`() {
        val wire = GatewayWire.request(
            11,
            "approval.respond",
            ApprovalRespondParams(sessionId = "s1", requestId = "r", choice = "once", all = false),
            ApprovalRespondParams.serializer(),
        )
        assertKeys(wire, setOf("session_id", "request_id", "choice", "all"))
    }

    @Test
    fun `request answer params carry id and result`() {
        val wire = GatewayWire.request(
            12,
            "request.answer",
            RequestAnswerParams(id = "srq-x", result = kotlinx.serialization.json.JsonObject(emptyMap())),
            RequestAnswerParams.serializer(),
        )
        assertKeys(wire, setOf("id", "result"))
    }

    @Test
    fun `image attach bytes and file attach params carry their snake_case keys`() {
        val image = GatewayWire.request(
            13,
            "image.attach_bytes",
            ImageAttachBytesParams(sessionId = "s1", contentBase64 = "AAE", ext = "png"),
            ImageAttachBytesParams.serializer(),
        )
        assertKeys(image, setOf("session_id", "content_base64", "ext"))

        val file = GatewayWire.request(
            14,
            "file.attach",
            FileAttachParams(sessionId = "s1", dataUrl = "data:text/plain;base64,AA=="),
            FileAttachParams.serializer(),
        )
        assertKeys(file, setOf("session_id", "data_url"))
    }

    @Test
    fun `the full prompt submit property surface round-trips with exact names`() {
        // all-fields form: every schema property appears with its exact wire name
        val params = PromptSubmitParams(
            sessionId = "s1",
            text = JsonPrimitive("hello"),
            profile = "p",
            queued = true,
            interrupted = false,
            surface = "karga",
            displayKind = "user",
            titlePreview = "t",
            voiceContext = "v",
        )
        val encoded = GatewayJson.encodeToJsonElement(PromptSubmitParams.serializer(), params).jsonObject
        assertEquals(
            setOf(
                "session_id", "text", "profile", "queued", "interrupted",
                "surface", "display_kind", "title_preview", "voice_context",
            ),
            encoded.keys,
        )
    }
}
