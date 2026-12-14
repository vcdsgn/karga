package com.karga.android.qa

import com.karga.android.contract.Gateway
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayWire
import com.karga.android.domain.MessageParser
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.TestFrames
import com.karga.android.net.ConnectionConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A7 QA robustness probes (findings-only; no product code changed).
 * Each probe documents whether hostile input crashes, silently corrupts,
 * or is contained. A failing probe here is a filed finding in
 * docs/QA-ANDROID.md.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QaRobustnessProbesTest {

    private val mainDispatcher = UnconfinedTestDispatcher()
    private val harnesses = mutableListOf<Harness>()

    @org.junit.Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @org.junit.After
    fun tearDown() {
        harnesses.forEach { it.client.stop() }
        harnesses.clear()
        Dispatchers.resetMain()
    }

    private fun harness(): Harness = Harness().also { harnesses.add(it) }

    // ── probe 1: malformed JSON into the frame codec ───────────────────

    @Test
    fun `probe - garbage frames through the client are counted and contained`() = runTest {
        val harness = harness()
        harness.online()
        val before = harness.client.malformedFrames.get()

        harness.transport.frame("not json at all {{{")
        harness.transport.frame("")
        harness.transport.frame("{\"jsonrpc\":\"2.0\"}") // neither method nor id
        harness.transport.frame("[1,2,3]") // not an object
        harness.pump()

        assertEquals("every malformed frame counted", before + 4, harness.client.malformedFrames.get())

        // A8 (A7-F1 closed): an id-only frame with neither result nor error
        // is JSON-RPC-invalid and now lands in the malformed counter.
        harness.transport.frame("{\"jsonrpc\":\"2.0\",\"id\":\"str-no-method\"}")
        harness.transport.frame("{\"jsonrpc\":\"2.0\",\"id\":42}")
        harness.pump()
        assertEquals("id-only frames counted", before + 6, harness.client.malformedFrames.get())

        // the connection stays usable afterwards
        val ping = async { harness.client.ping() }
        harness.pump()
        harness.transport.frame(TestFrames.respondTo(harness.transport.sent.last(), """{"pong":true}"""))
        harness.pump()
        assertTrue(ping.isCompleted && !ping.isCancelled)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `probe - raw decode of garbage throws by contract (documented, caught by the pump)`() {
        GatewayWire.decode("<<<>>>")
    }

    // ── probe 2: unknown event types flow through untouched ────────────

    @Test
    fun `probe - unknown event type emits into the event flow without crashing`() = runTest {
        val harness = harness()
        harness.online()
        val seen = mutableListOf<GatewayFrame.Event>()
        val collector = harness.scope.launch { harness.client.events.toList(seen) }
        harness.pump()

        harness.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"session.future_thing","session_id":"s-live","seq":50,"payload":{"x":1}}}""",
        )
        harness.pump()

        assertEquals(1, seen.size)
        assertEquals("session.future_thing", seen[0].frame.params.type)
    }

    @Test
    fun `probe - known event with missing payload does not crash and is skipped`() = runTest {
        val harness = harness()
        harness.online()
        val seen = mutableListOf<GatewayFrame.Event>()
        harness.scope.launch { harness.client.events.toList(seen) }
        harness.pump()

        // payload-less delta: cannot decode StreamDeltaPayload — must be skipped silently
        harness.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s-live","seq":51}}""",
        )
        harness.pump()
        assertTrue("emitted as raw event, no crash", seen.size == 1)
    }

    // ── probe 3: srq frames with unknown/shapeless methods ─────────────

    @Test
    fun `probe - unknown srq method becomes a Generic prompt answerable as unsupported`() = runTest {
        val harness = harness()
        harness.online()
        val prompts = mutableListOf<com.karga.android.net.AgentPrompt>()
        harness.scope.launch { harness.client.prompts.toList(prompts) }
        harness.pump()

        harness.transport.frame(
            """{"jsonrpc":"2.0","id":"srq-future00001","method":"display.install.sudo","params":{"session_id":"s-live"}}""",
        )
        harness.pump()

        val prompt = prompts.single() as com.karga.android.net.AgentPrompt.Generic
        assertEquals("display.install.sudo", prompt.method)
        assertTrue(harness.client.respondUnsupported(prompt))
        assertTrue(
            harness.transport.sent.last().contains("\"id\":\"srq-future00001\"") &&
                harness.transport.sent.last().contains("-32601"),
        )
    }

    @Test
    fun `probe - srq with non-object params is counted malformed, not crashed`() = runTest {
        val harness = harness()
        harness.online()
        val before = harness.client.malformedFrames.get()
        harness.transport.frame(
            """{"jsonrpc":"2.0","id":"srq-bad00000001","method":"approval","params":"not-an-object"}""",
        )
        harness.pump()
        assertEquals(before + 1, harness.client.malformedFrames.get())
        assertTrue(harness.client.openPrompts().isEmpty())
    }

    // ── probe 4: message parser hostile inputs ─────────────────────────

    @Test
    fun `probe - empty and pathological parser inputs do not throw`() {
        assertEquals(emptyList<Any>(), MessageParser.parse(""))
        // only separators
        MessageParser.parse("|---|---|\n|---|---|")
        // a single 2 MB unclosed fence line
        val huge = "```kotlin\n" + "x".repeat(2_000_000)
        val parts = MessageParser.parse(huge)
        assertEquals(1, parts.size)
        assertTrue(parts[0] is com.karga.android.domain.MessagePart.CodeBlock)
        // 2 MB single-line paragraph
        val wall = "word ".repeat(400_000)
        assertEquals(1, MessageParser.parse(wall).size)
        // alternating fence markers that never close each other
        MessageParser.parse("```\n~~~\n```\n~~~")
    }

    // ── harness ─────────────────────────────────────────────────────────

    // ── probe 4 (PF2-4): the event bus's silent-loss path has a counter ──

    /**
     * PF2-4 (docs/research/PF2-app-performance.md): `_events` is a
     * DROP_OLDEST bus — a frame emitted while NOBODY collects it can never be
     * delivered (replay = 0), which is a provable lost frame, and it is
     * counted in `client.droppedEvents` exactly like `malformedFrames`.
     * A frame emitted WITH a live collector is never counted. (True
     * per-subscriber DROP_OLDEST displacement is not observable through
     * kotlinx' public API — see the PF2-4 note in GatewayClient.)
     */
    @Test
    fun `probe - uncollected events are counted as dropped, collected ones are not`() = runTest {
        val h = harness()
        // Online transport with NO ViewModel: nothing collects client.events.
        h.client.start()
        h.pump()
        h.transport.frame(TestFrames.gatewayReady("e1"))
        h.pump()
        h.transport.frame(TestFrames.respondTo(h.transport.sent.last(), """{"server_requests":[]}"""))
        h.pump()

        val before = h.client.droppedEvents.get()
        h.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s-live","seq":50}}""",
        )
        h.pump()
        assertEquals(
            "a frame routed with no collector is a provable lost frame — counted",
            before + 1,
            h.client.droppedEvents.get(),
        )

        // with a live collector the same frame is delivered, not counted
        val seen = mutableListOf<GatewayFrame.Event>()
        val job = launch { h.client.events.collect { seen += it } }
        runCurrent()
        h.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s-live","seq":51}}""",
        )
        h.pump()
        runCurrent()
        assertEquals("a collected frame is not a drop", before + 1, h.client.droppedEvents.get())
        assertTrue("the frame was actually delivered", seen.isNotEmpty())
        job.cancel()
    }

    private class Harness(val scope: TestScope = TestScope(UnconfinedTestDispatcher())) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "t", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )

        fun pump() = scope.runCurrent()

        /** Brings the client online: gateway.ready, then the handshake's reply. */
        fun online() {
            client.start()
            pump()
            transport.frame(TestFrames.gatewayReady("e1"))
            pump()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            pump()
        }
    }
}
