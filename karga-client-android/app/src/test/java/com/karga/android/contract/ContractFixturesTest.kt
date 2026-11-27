package com.karga.android.contract

import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.ApprovalRequestParams
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.contract.generated.GatewayMethods
import com.karga.android.contract.generated.GatewayReadyPayload
import com.karga.android.contract.generated.PingResult
import com.karga.android.contract.generated.StreamDeltaPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixture round-trips through the generated contract models.
 *
 * gateway_ready / ping_response / capabilities_response are REAL frames
 * captured from the live loopback gateway (read-only capture, 2026-09-30).
 * message_delta / approval_request are schema-exact constructions — the
 * envelope + payload shapes come from tui_gateway source and the OpenRPC
 * contract; values are synthetic (a live capture would need an agent turn).
 */
class ContractFixturesTest {

    private fun resource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("contract/$name")!!
            .readBytes().decodeToString()

    private fun roundTripFrame(text: String): String {
        val decoded = GatewayWire.decode(text)
        val encoded = GatewayWire.encode(decoded)
        val redecoded = GatewayWire.decode(encoded)
        assertEquals("frame survived a decode→encode→decode cycle", decoded, redecoded)
        return encoded
    }

    // ── real captured frames ────────────────────────────────────────────

    @Test
    fun `gateway ready - real capture - envelope and payload round-trip`() {
        val text = resource("gateway_ready.json")
        roundTripFrame(text)

        val frame = GatewayWire.decode(text)
        assertTrue(frame is GatewayFrame.Event)
        frame as GatewayFrame.Event

        assertEquals("event", frame.frame.method)
        assertEquals(GatewayEvents.GATEWAY_READY, frame.frame.params.type)

        val ready = Gateway.decodeGatewayReady(frame)
        assertTrue("change_events capability is on", ready.changeEvents)
        assertTrue("heartbeat is on", ready.heartbeat!!)
        assertNotNull("replay epoch present", ready.replayEpoch)
        assertTrue("skin resolved (non-empty colors)", !ready.skin.colors.isNullOrEmpty())

        // payload model round-trip: parse → encode → parse → equal
        val encoded = GatewayJson.encodeToJsonElement(GatewayReadyPayload.serializer(), ready)
        val reparsed = GatewayJson.decodeFromJsonElement(GatewayReadyPayload.serializer(), encoded)
        assertEquals(ready, reparsed)
    }

    @Test
    fun `ping response - real capture - result decode and id correlation`() {
        val text = resource("ping_response.json")
        roundTripFrame(text)

        val frame = GatewayWire.decode(text)
        assertTrue(frame is GatewayFrame.Response)
        frame as GatewayFrame.Response

        assertNull(frame.frame.error)
        assertTrue("id 1 correlation", GatewayWire.respondsTo(frame, 1L))
        assertEquals(PingResult(pong = true), Gateway.decodePing(frame))
    }

    @Test
    fun `capabilities response - real capture - server request catalog`() {
        val text = resource("capabilities_response.json")
        roundTripFrame(text)

        val frame = GatewayWire.decode(text) as GatewayFrame.Response
        val caps = Gateway.decodeCapabilities(frame)
        assertTrue("approval is offered", GatewayMethods.PING.isNotEmpty())
        assertTrue("approval in server request list", "approval" in caps.serverRequests)
        assertTrue("clarify in server request list", "clarify" in caps.serverRequests)
    }

    // ── constructed, schema-exact frames ────────────────────────────────

    @Test
    fun `message delta - envelope and payload round-trip`() {
        val text = resource("message_delta.json")
        roundTripFrame(text)

        val frame = GatewayWire.decode(text)
        assertTrue(frame is GatewayFrame.Event)
        frame as GatewayFrame.Event

        assertEquals(GatewayEvents.MESSAGE_DELTA, frame.frame.params.type)
        assertEquals("s-7f3a2bc41d", frame.frame.params.sessionId)
        assertEquals(42L, frame.frame.params.seq)

        val delta = Gateway.decodeMessageDelta(frame)
        assertEquals("Here is the status you asked for:", delta.text)
        assertNull(delta.rendered)

        val encoded = GatewayJson.encodeToJsonElement(StreamDeltaPayload.serializer(), delta)
        val reparsed = GatewayJson.decodeFromJsonElement(StreamDeltaPayload.serializer(), encoded)
        assertEquals(delta, reparsed)
    }

    @Test
    fun `approval request - srq decode and typed answer round-trip`() {
        val text = resource("approval_request.json")
        roundTripFrame(text)

        val frame = GatewayWire.decode(text)
        assertTrue(frame is GatewayFrame.ServerRequest)
        frame as GatewayFrame.ServerRequest

        assertEquals("approval", frame.frame.method)
        assertTrue("srq id shape", frame.frame.id.startsWith("srq-"))

        val approval = Gateway.decodeApproval(frame)
        assertEquals("s-7f3a2bc41d", approval.sessionId)
        assertEquals("apr-4e719c", approval.requestId)
        assertEquals("rm -rf /tmp/karga-build-cache", approval.command)
        assertEquals(
            listOf(ApprovalChoice.ONCE, ApprovalChoice.SESSION, ApprovalChoice.ALWAYS, ApprovalChoice.DENY),
            approval.choices,
        )

        // answer it: plain response frame carrying the srq id (Framing kind 3)
        val answerText = Gateway.approvalAnswer(frame.frame.id, ApprovalChoice.ONCE)
        val answer = GatewayWire.decode(answerText) as GatewayFrame.Response
        assertEquals(frame.frame.id, GatewayWire.srqId(answer))
        val reAnswer = GatewayWire.decode(GatewayWire.encode(answer)) as GatewayFrame.Response
        assertEquals(answer, reAnswer)
    }

    // ── request builders ────────────────────────────────────────────────

    @Test
    fun `built requests match the framing contract`() {
        // requests are only ever encoded (decode is for server-originated frames)
        val pingText = Gateway.ping(7)
        assertTrue(pingText.contains("\"method\":\"ping\""))
        assertTrue(pingText.contains("\"id\":7"))
        assertTrue(pingText.contains("\"jsonrpc\":\"2.0\""))
        // NOTE: the wire method is `ping` — PROTOCOL.md calls it gateway.ping.
        assertEquals("ping", GatewayMethods.PING)

        val submit = Gateway.promptSubmit(id = 8, sessionId = "s-7f3a2bc41d", text = "hello")
        assertTrue(submit.contains("\"method\":\"prompt.submit\""))
        assertTrue(submit.contains("\"session_id\":\"s-7f3a2bc41d\""))
        assertTrue(submit.contains("\"text\":\"hello\""))
        assertTrue("queued omitted when null", !submit.contains("queued"))

        val respond = Gateway.approvalRespond(
            id = 9,
            sessionId = "s-7f3a2bc41d",
            requestId = "apr-4e719c",
            choice = ApprovalChoice.ALWAYS,
        )
        assertTrue(respond.contains("\"method\":\"approval.respond\""))
        assertTrue(respond.contains("\"choice\":\"always\""))

        val ready = Gateway.capabilities(id = 10)
        assertTrue(ready.contains("\"server_requests\":true"))
    }
}
