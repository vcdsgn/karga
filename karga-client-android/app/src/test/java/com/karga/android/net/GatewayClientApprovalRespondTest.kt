package com.karga.android.net

import com.karga.android.contract.generated.ApprovalChoice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An approval answered through Hermes' own `approval.respond` (M2.0, A2): the request is withdrawn for every attached
 * device, where the plain answer frame reaches the agent through this socket only. The shape is Hermes' method
 * (`methods_prompt.py`): `session_id`, `request_id`, `choice`; its answer `{resolved: n}`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GatewayClientApprovalRespondTest {

    private class Harness(val scope: TestScope) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
        }

        fun frames(method: String) = transport.sent.filter { it.contains("\"$method\"") }

        fun answerLatest(method: String, result: String) {
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"$method\"") }, result))
        }

        fun failLatest(method: String, code: Int, message: String) {
            transport.frame(TestFrames.respondErrorTo(transport.sent.last { it.contains("\"$method\"") }, code, message))
        }
    }

    private fun wired(body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    /** The captured approval request (contract fixture), as the typed prompt the chat answers. */
    private suspend fun Harness.approval(): AgentPrompt.Approval {
        val prompts = mutableListOf<AgentPrompt>()
        val collector = scope.launch { client.prompts.collect { prompts += it } }
        transport.frame(TestFrames.approvalRequest())
        scope.runCurrent()
        collector.cancel()
        return prompts.filterIsInstance<AgentPrompt.Approval>().single()
    }

    @Test
    fun `the answer goes as approval respond with the session, the request and the choice`() = wired { h ->
        val approval = h.approval()
        val outcome = async { h.client.answerApproval(approval, ApprovalChoice.ONCE) }
        runCurrent()

        val frame = Json.parseToJsonElement(h.frames("approval.respond").single()).jsonObject
        assertEquals("approval.respond", frame.getValue("method").jsonPrimitive.content)
        val params = frame.getValue("params").jsonObject
        assertEquals(setOf("session_id", "request_id", "choice"), params.keys)
        assertEquals("s-7f3a2bc41d", params.getValue("session_id").jsonPrimitive.content)
        assertEquals("the approval's own id, not the request frame's", "apr-4e719c", params.getValue("request_id").jsonPrimitive.content)
        assertEquals("once", params.getValue("choice").jsonPrimitive.content)
        assertEquals("no answer frame next to it", 0, h.transport.sent.count { it.contains("\"id\":\"" + approval.srqId + "\"") })

        h.answerLatest("approval.respond", """{"resolved":1}""")
        assertEquals(GatewayClient.ApprovalOutcome.Delivered, outcome.await())
    }

    @Test
    fun `an answer Hermes did not take leaves the request open`() = wired { h ->
        val approval = h.approval()

        val late = async { h.client.answerApproval(approval, ApprovalChoice.ALWAYS) }
        runCurrent()
        h.answerLatest("approval.respond", """{"resolved":0}""")
        assertEquals(GatewayClient.ApprovalOutcome.Settled, late.await())

        val failed = async { h.client.answerApproval(approval, ApprovalChoice.DENY) }
        runCurrent()
        h.failLatest("approval.respond", 5004, "approval tool failed")
        assertEquals(GatewayClient.ApprovalOutcome.Refused, failed.await())

        val gone = async { h.client.answerApproval(approval, ApprovalChoice.DENY) }
        runCurrent()
        h.failLatest("approval.respond", 4001, "session not found")
        assertEquals(GatewayClient.ApprovalOutcome.Settled, gone.await())
    }

    @Test
    fun `a Hermes without the method gets the answer frame, as before`() = wired { h ->
        val approval = h.approval()
        val outcome = async { h.client.answerApproval(approval, ApprovalChoice.SESSION) }
        runCurrent()
        h.failLatest("approval.respond", -32601, "method not found")
        runCurrent()

        assertEquals(GatewayClient.ApprovalOutcome.Delivered, outcome.await())
        val answer = Json.parseToJsonElement(h.transport.sent.last()).jsonObject
        assertEquals(approval.srqId, answer.getValue("id").jsonPrimitive.content)
        assertEquals("session", answer.getValue("result").jsonObject.getValue("choice").jsonPrimitive.content)
        assertTrue("no method key on answers", "method" !in answer)
    }
}
