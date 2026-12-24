package com.karga.android.net

import com.karga.android.contract.Gateway
import com.karga.android.contract.GatewayWire
import com.karga.android.contract.generated.PromptSubmitStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * BL-11: a message goes out under the phone's own `submission_id`, so Hermes 1.0 answers a repeat with the same
 * admission. Its answer is read as a word: Hermes' own beside `status` (`admission`, as karga-core puts it), else
 * `status` itself, also one this contract does not know (`terminal`, `unknown`, or the word a karga-core from before
 * passed through as `status`). Before, that word failed the decode and the send ended as interrupted, with the user
 * left to guess whether the bot had the message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubmissionWireTest {

    private fun params(wire: String) = Json.parseToJsonElement(wire).jsonObject.getValue("params").jsonObject

    @Test
    fun `the submission id is on the frame when the phone sends one, and not otherwise`() {
        val plain = params(Gateway.promptSubmit(3, "s1", "hello"))
        assertFalse("the older wire's contract refuses a key it does not know", "submission_id" in plain)

        val under = params(Gateway.promptSubmit(3, "s1", "hello", submissionId = "6f1c2a34"))
        assertEquals("6f1c2a34", under.getValue("submission_id").jsonPrimitive.content)
        assertEquals("hello", under.getValue("text").jsonPrimitive.content)
        // BL-41: the keys are the generated model's, in its order (the contract's fields sorted), as on the wire before
        assertEquals(setOf("session_id", "text", "submission_id"), under.keys.toSet())
    }

    private fun answer(result: String) = Gateway.decodeAdmission(GatewayWire.decode("""{"jsonrpc":"2.0","id":1,"result":$result}""") as com.karga.android.contract.GatewayFrame.Response)

    @Test
    fun `the admission is Hermes' own word beside status, else the status itself`() {
        // karga-core: Hermes said `started`, which the apps read as streaming, with its word beside
        val started = answer("""{"status":"streaming","admission":"started","user_row_id":5}""")
        assertEquals("started", started.word)
        assertEquals(PromptSubmitStatus.STREAMING, started.result.status)
        assertEquals(5L, started.result.userRowId)

        // a repeat that came back terminal or unknown reads as queued, with the word beside
        assertEquals("terminal", answer("""{"status":"queued","admission":"terminal"}""").word)
        assertEquals("unknown", answer("""{"status":"queued","admission":"unknown"}""").word)

        // no word beside: the status is the word
        val queued = answer("""{"status":"queued"}""")
        assertEquals("queued", queued.word)
        assertEquals(PromptSubmitStatus.QUEUED, queued.result.status)
    }

    @Test
    fun `a word this contract does not know is still an answer`() {
        // a karga-core from before passed Hermes' word through as the status
        val terminal = answer("""{"status":"terminal"}""")
        assertEquals("terminal", terminal.word)
        assertNull("nothing is claimed about a turn that is over", terminal.result.status)

        val old = answer("""{"status":"deferred","outcome":"completed"}""")
        assertEquals("deferred", old.word)
        assertNull(old.result.status)

        // BL-41: `cancelled` was such a word; Hermes 1.1.0's contract declares it, and it reads as the status now
        val cancelled = answer("""{"status":"cancelled","outcome":"completed"}""")
        assertEquals("cancelled", cancelled.word)
        assertEquals(PromptSubmitStatus.CANCELLED, cancelled.result.status)

        // a word the contract knows, in a result that has others: the rest is read as before
        val steered = answer("""{"status":"steered","user_row_id":9}""")
        assertEquals("steered", steered.word)
        assertEquals(PromptSubmitStatus.STEERED, steered.result.status)
        assertEquals(9L, steered.result.userRowId)
    }

    @Test
    fun `an answer with nothing the contract knows and no word is refused, as before`() {
        // BL-41: `sequence` was this fixture; Hermes 1.1.0's contract declares it in prompt.submit's answer
        // (AdmissionStatus), so the model knows it now. This key is declared nowhere.
        try {
            answer("""{"karga_probe":1}""")
            fail("an ack with only unknown keys is not a success")
        } catch (refused: com.karga.android.contract.RpcException) {
            assertEquals(4000, refused.code)
        }
    }

    /** A client on the test scheduler over a scripted socket, started and left offline. */
    private fun TestScope.offlineClient(transport: ScriptedTransport) = GatewayClient(
        transport = transport,
        watermarks = InMemoryWatermarks(),
        config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
        scope = this,
        backoff = BackoffPolicy(jitterRatio = 0.0),
    ).also { it.start(); runCurrent() }

    @Test
    fun `a submit under an id is never parked`() = runTest {
        val transport = ScriptedTransport()
        val client = offlineClient(transport)
        try {
            val submit = async { runCatching { client.submitPrompt("s1", "one", "sub-1") } }
            runCurrent()
            assertTrue("nothing is sent while offline", transport.sent.none { it.contains("prompt.submit") })
            // parked, it would wait for a reconnect that flushes it: here it ends at once, and the caller sends it again
            val failure = submit.await().exceptionOrNull()
            assertTrue("refused at once, not parked: $failure", failure is NotConnectedException)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `the submission id reaches the wire`() = runTest {
        val transport = ScriptedTransport()
        val client = offlineClient(transport)
        try {
            client.start()
            runCurrent()
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            runCurrent()
            val answer = async { client.submitPrompt("s1", "one", "sub-1") }
            runCurrent()
            val sent = transport.sent.single { it.contains("prompt.submit") }
            assertEquals("sub-1", params(sent).getValue("submission_id").jsonPrimitive.content)
            transport.frame(TestFrames.respondTo(sent, """{"status":"terminal"}"""))
            runCurrent()
            assertEquals("terminal", answer.await().word)
        } finally {
            client.stop()
            runCurrent()
        }
    }
}
