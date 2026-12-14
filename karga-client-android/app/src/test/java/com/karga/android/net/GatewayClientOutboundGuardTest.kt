package com.karga.android.net

import com.karga.android.contract.generated.ApprovalChoice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Link stability (BRIEF "Link stability", 2026-12-02): [GatewayClient] keeps every frame it sends within
 * [OutboundRateGuard]'s limit per connection. A flood of calls is held to the limit a second — the rest waits for
 * room and then goes out, in order — an answer (one tap of the user's) is counted but never held back, and the
 * burst gets one line naming the method. Virtual time, the client on the test scheduler, as in [GatewayClientTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientOutboundGuardTest {

    private val config = ConnectionConfig(
        host = "test",
        port = 1,
        heartbeatIntervalMs = 0,
        readyTimeoutMs = 5_000,
        rpcTimeoutMs = 60_000,
        pongTimeoutMs = 10_000,
    )

    private val backoff = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)

    private val limit = OutboundRateGuard.LIMIT_PER_SECOND

    private val options = """{"model":"m","provider":"p","providers":[],"options":[]}"""

    /** A client on the test scheduler, its clock the scheduler's, driven through ready → capabilities. */
    private fun TestScope.newClient(transport: ScriptedTransport, lines: MutableList<String>) = GatewayClient(
        transport = transport,
        watermarks = InMemoryWatermarks(),
        config = config,
        scope = this,
        backoff = backoff,
        now = { testScheduler.currentTime },
        onLinkWarning = { lines += it },
    ).also { client ->
        client.start()
        runCurrent()
        transport.frame(TestFrames.gatewayReady("e1"))
        runCurrent()
        val caps = transport.sent.last()
        assertTrue("capabilities is the first frame after ready", caps.contains("capabilities"))
        transport.frame(TestFrames.respondTo(caps, """{"server_requests":["approval","clarify"]}"""))
        runCurrent()
    }

    /** Answer every frame the transport sent from [from] on, in order, with [result]. */
    private fun answerAll(transport: ScriptedTransport, from: Int, result: String) {
        transport.sent.drop(from).forEach { transport.frame(TestFrames.respondTo(it, result)) }
    }

    @Test
    fun `a flood of calls is held to the limit a second and gets its line`() = runTest {
        val transport = ScriptedTransport()
        val lines = mutableListOf<String>()
        val client = newClient(transport, lines)
        try {
            val before = transport.sent.size // capabilities: an RPC, so it took the second's first token
            val flood = limit + 5
            val calls = (1..flood).map { async { client.ping() } }
            runCurrent()
            assertEquals("the limit goes out at once; the rest waits for room", before + limit - 1, transport.sent.size)
            assertEquals(1, client.outbound.bursts)
            assertEquals("capabilities and the flood share the second", flood + 1, client.outbound.peakPerSecond)
            assertEquals("one line for the burst", 1, lines.size)
            val line = lines.single()
            assertTrue(line, line.startsWith("outbound burst: ${limit + 1} frames in 1 s on this connection (limit $limit);"))
            assertTrue(line, line.contains("first methods: client.capabilities, ping, ping"))
            assertFalse("method names only: never an id or a param", line.contains("\""))
            assertEquals(6, client.outbound.waited)

            // the answers come for what went out; the six held back follow once the bucket refills
            answerAll(transport, from = before, result = """{"pong":true}""")
            runCurrent()
            assertEquals(before + limit - 1, transport.sent.size)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(before + flood, transport.sent.size)
            answerAll(transport, from = before + limit - 1, result = """{"pong":true}""")
            runCurrent()
            calls.forEach { assertEquals(com.karga.android.contract.generated.PingResult(pong = true), it.await()) }
            assertEquals(0, client.outbound.refused)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `an answer goes out at once even when the bucket is spent`() = runTest {
        val transport = ScriptedTransport()
        val lines = mutableListOf<String>()
        val client = newClient(transport, lines)
        try {
            transport.frame(TestFrames.approvalRequest())
            runCurrent()
            val prompt = client.openPrompts().filterIsInstance<AgentPrompt.Approval>().single()

            val before = transport.sent.size
            val pings = (1..limit).map { async { client.ping() } }
            runCurrent()
            assertEquals("the second's first token went to capabilities", before + limit - 1, transport.sent.size)

            // the bucket is spent, but a tap is never refused by the guard: the answer goes out now
            assertTrue(client.respondApproval(prompt, ApprovalChoice.ONCE))
            assertEquals(0, client.outbound.refused)
            assertTrue(client.openPrompts().isEmpty())
            assertTrue("the answer was sent", transport.sent.last().contains("\"choice\""))

            // the ping that waited goes out once the bucket refills; every ping (never the approval's answer) is answered
            advanceTimeBy(1_100)
            runCurrent()
            transport.sent.drop(before).filter { it.contains("\"method\":\"ping\"") }
                .forEach { transport.frame(TestFrames.respondTo(it, """{"pong":true}""")) }
            runCurrent()
            pings.forEach { it.await() }
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a new connection gets a fresh guard and the client keeps the totals`() = runTest {
        val transport = ScriptedTransport()
        val lines = mutableListOf<String>()
        val client = newClient(transport, lines)
        try {
            val before = transport.sent.size
            val calls = (1..limit + 1).map { async { client.request("model.options") } }
            runCurrent()
            assertEquals(before + limit - 1, transport.sent.size)
            assertEquals(1, client.outbound.bursts)
            answerAll(transport, from = before, result = options)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(before + limit + 1, transport.sent.size)
            answerAll(transport, from = before + limit - 1, result = options)
            runCurrent()
            calls.forEach { it.await() }
            assertEquals(limit + 2, client.outbound.peakPerSecond)

            // the connection drops and comes back after the backoff: the new attempt's guard starts empty…
            transport.close(1001, "idle timeout")
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            runCurrent()
            assertEquals(2, transport.connectCount.get())
            assertEquals("the new guard has no burst", 0, client.outbound.bursts)
            assertEquals("it counts the new connection's capabilities frame, nothing else", 1, client.outbound.peakPerSecond)
            // …and the client's totals hold the last connection's (capabilities included in its peak)
            assertEquals(1L, client.outboundBursts.get())
            assertEquals((limit + 2).toLong(), client.outboundPeakPerSecond.get())
        } finally {
            client.stop()
            runCurrent()
        }
    }
}
