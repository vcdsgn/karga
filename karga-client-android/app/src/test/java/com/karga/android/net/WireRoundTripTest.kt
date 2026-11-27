package com.karga.android.net

import com.karga.android.contract.Gateway
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.contract.resultAs
import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.ApprovalRequestParams
import com.karga.android.contract.generated.ApprovalResult
import com.karga.android.contract.generated.ClientCapabilitiesParams
import com.karga.android.contract.generated.RequestCancelPayload
import com.karga.android.contract.generated.SessionEventsSinceResult
import com.karga.android.contract.generated.ValueResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3 frame codec round-trips against the contract models: the frames this
 * transport layer now produces and consumes (srq answers, srq errors,
 * request.cancel, session.events.since results, capability/prompt calls).
 */
class WireRoundTripTest {

    private fun roundTrip(text: String): GatewayFrame {
        val decoded = GatewayWire.decode(text)
        val redecoded = GatewayWire.decode(GatewayWire.encode(decoded))
        assertEquals("decode→encode→decode is stable", decoded, redecoded)
        return decoded
    }

    @Test
    fun `approval answer is a plain response frame echoing the srq id`() {
        val wire = GatewayWire.srqAnswer(
            "srq-9f2c41ab07de",
            ApprovalResult(choice = ApprovalChoice.SESSION, all = null),
            ApprovalResult.serializer(),
        )
        val frame = roundTrip(wire) as GatewayFrame.Response
        assertEquals("srq-9f2c41ab07de", GatewayWire.srqId(frame))
        assertNull(GatewayWire.numericId(frame))
        val result = frame.resultAs(ApprovalResult.serializer())
        assertEquals(ApprovalChoice.SESSION, result.choice)
        assertNull(result.all)
    }

    @Test
    fun `masked-input answers carry ValueResult`() {
        val wire = GatewayWire.srqAnswer("srq-a", ValueResult(value = ""), ValueResult.serializer())
        val frame = roundTrip(wire) as GatewayFrame.Response
        assertEquals("", frame.resultAs(ValueResult.serializer()).value)

        val declined = GatewayWire.srqAnswer("srq-b", ValueResult(value = "no"), ValueResult.serializer())
        assertEquals("no", (roundTrip(declined) as GatewayFrame.Response).resultAs(ValueResult.serializer()).value)
    }

    @Test
    fun `srq error answers decode with their error object`() {
        val wire = GatewayWire.srqError("srq-c", -32601, "Karga has no desktop surface")
        val frame = roundTrip(wire) as GatewayFrame.Response
        assertEquals(-32601, frame.frame.error!!.code)
        assertTrue(frame.frame.error!!.message.contains("desktop"))
        assertNull(frame.frame.result)
    }

    @Test
    fun `request cancel event decodes to its payload`() {
        val text = TestFrames.requestCancel("srq-9f2c41ab07de", method = "approval", reason = "superseded")
        val frame = roundTrip(text) as GatewayFrame.Event
        val payload = Gateway.decodeRequestCancel(frame)
        assertEquals(RequestCancelPayload("srq-9f2c41ab07de", "approval", "superseded"), payload)
    }

    @Test
    fun `events since result round-trips with events, watermark and open requests`() {
        val result = SessionEventsSinceResult(
            count = 1,
            epoch = "e1",
            events = listOf(
                Json.parseToJsonElement(
                    """{"type":"message.delta","session_id":"s1","seq":6,"payload":{"text":"x"}}""",
                ).jsonObject,
            ),
            latestSeq = 6,
            openRequests = emptyList(),
            truncated = false,
        )
        val frame = GatewayFrame.Response(
            com.karga.android.contract.generated.RpcResponse(
                jsonrpc = "2.0",
                id = kotlinx.serialization.json.JsonPrimitive(9),
                result = com.karga.android.contract.GatewayJson.encodeToJsonElement(
                    SessionEventsSinceResult.serializer(),
                    result,
                ),
            ),
        )
        val encoded = GatewayWire.encode(frame)
        val decoded = (GatewayWire.decode(encoded) as GatewayFrame.Response)
        assertEquals(result, decoded.resultAs(SessionEventsSinceResult.serializer()))
        assertTrue(GatewayWire.respondsTo(decoded, 9))
    }

    @Test
    fun `capabilities call declares server_requests`() {
        val wire = Gateway.capabilities(7)
        val request = Json.parseToJsonElement(wire).jsonObject
        assertEquals("client.capabilities", request.getValue("method").jsonPrimitive.content)
        assertEquals(7, request.getValue("id").jsonPrimitive.long)
        assertTrue(
            request.getValue("params").jsonObject.getValue("server_requests").jsonPrimitive.boolean,
        )
        // the params model itself round-trips
        val params = com.karga.android.contract.GatewayJson.decodeFromJsonElement(
            ClientCapabilitiesParams.serializer(),
            request.getValue("params").jsonObject,
        )
        assertEquals(ClientCapabilitiesParams(serverRequests = true), params)
    }

    @Test
    fun `prompt submit call carries text and optional queued only when set`() {
        val wire = Gateway.promptSubmit(3, "s1", "hello")
        val params = Json.parseToJsonElement(wire).jsonObject.getValue("params").jsonObject
        assertEquals("hello", params.getValue("text").jsonPrimitive.content)
        assertTrue("queued absent when null" , "queued" !in params)
        assertTrue("session_id present", "session_id" in params)

        val queued = Gateway.promptSubmit(4, "s1", "later", queued = true)
        val queuedParams = Json.parseToJsonElement(queued).jsonObject.getValue("params").jsonObject
        assertEquals(true, queuedParams.getValue("queued").jsonPrimitive.boolean)
    }

    @Test
    fun `approval request fixture decodes through the typed prompt`() {
        val text = TestFrames.approvalRequest()
        val frame = roundTrip(text) as GatewayFrame.ServerRequest
        val prompt = AgentPrompt.decode(frame.frame.id, frame.frame.method, frame.frame.params as JsonObject)
        assertTrue(prompt is AgentPrompt.Approval)
        prompt as AgentPrompt.Approval
        assertEquals("srq-9f2c41ab07de", prompt.srqId)
        assertEquals("s-7f3a2bc41d", prompt.sessionId)
        assertEquals("rm -rf /tmp/karga-build-cache", prompt.params.command)
        assertEquals(listOf("once", "session", "always", "deny"), prompt.params.choices?.map { it.name.lowercase() })
        // params model sanity via the A2 helper too
        assertEquals(
            prompt.params,
            Gateway.decodeApproval(frame),
        )
    }
}
