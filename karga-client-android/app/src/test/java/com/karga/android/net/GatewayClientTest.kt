package com.karga.android.net

import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.PingResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GatewayClient protocol behavior against a scripted transport: connect
 * handshake, correlation, event partitioning, server requests, replay,
 * offline queue, reconnect policy. All timing is virtual (runTest); the
 * backoff runs jitter-free for determinism.
 *
 * The client runs ON the test scheduler (scope = `this`), so every step is
 * deterministic under [advanceUntilIdle]; [GatewayClient.stop] in `finally`
 * keeps runTest's "no active coroutines" contract.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientTest {

    private val config = ConnectionConfig(
        host = "test",
        port = 1,
        heartbeatIntervalMs = 0, // heartbeat is exercised separately
        readyTimeoutMs = 5_000,
        rpcTimeoutMs = 60_000,
        pongTimeoutMs = 10_000,
    )

    private val backoff = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)

    private fun TestScope.newClient(
        transport: ScriptedTransport,
        watermarks: WatermarkStore = InMemoryWatermarks(),
        cfg: ConnectionConfig = config,
        network: NetworkMonitor? = null,
        isForeground: () -> Boolean = { true },
        onForegroundGained: ((() -> Unit) -> Unit)? = null,
        now: () -> Long = System::currentTimeMillis,
        onPhase: (String) -> Unit = {},
    ) = GatewayClient(
        transport = transport,
        watermarks = watermarks,
        config = cfg,
        scope = this,
        backoff = backoff,
        network = network,
        isForeground = isForeground,
        onForegroundGained = onForegroundGained,
        now = now,
        onPhase = onPhase,
    )

    /** Drive a scripted transport through connect → ready → capabilities ack. */
    private fun TestScope.goOnline(transport: ScriptedTransport, epoch: String) {
        transport.frame(TestFrames.gatewayReady(epoch))
        runCurrent()
        val caps = transport.sent.last()
        assertTrue("capabilities is the first frame after ready", caps.contains("client.capabilities"))
        transport.frame(TestFrames.respondTo(caps, """{"server_requests":["approval","clarify"]}"""))
        runCurrent()
    }

    /**
     * FX1-8: the connect-phase marks feed the VxConnect line — connect at
     * attempt start, ready when gateway.ready lands (Online), online when
     * the settle gate opens (caps + resync + outbox done).
     */
    @Test
    fun `a clean connect marks connect ready online in order`() = runTest {
        val transport = ScriptedTransport()
        val phases = mutableListOf<String>()
        val client = newClient(transport, onPhase = phases::add)
        try {
            client.start()
            runCurrent()
            assertEquals(listOf("connect"), phases)
            goOnline(transport, "e1")
            assertEquals("ready precedes online (ready = gateway.ready)", listOf("connect", "ready", "online"), phases)
        } finally {
            client.stop()
        }
    }

    // ── connect handshake ───────────────────────────────────────────────

    @Test
    fun `a ready delayed 12s is one attempt and goes online without a ladder`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(
            transport,
            cfg = config.copy(readyTimeoutMs = ConnectionConfig.DEFAULT_READY_TIMEOUT_MS),
        )
        try {
            client.start()
            runCurrent() // socket up; the dashboard is slow to say ready

            // FX1-2 (AUD1 F1): 12 s to gateway.ready is exactly the field
            // measurement that used to trip the 10 s ready timeout and walk
            // the backoff ladder (7 attempts ≈ 2.5 min of "Connecting…").
            // With the 20 s budget it is ONE attempt: no disconnect, no
            // WaitingToRetry, Online at 12 s.
            advanceTimeBy(12_000)
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertEquals(1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `status goes online on ready before capabilities is answered`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        val events = mutableListOf<String>()
        val collector = launch {
            client.events.collect { events.add(it.frame.params.type) }
        }
        try {
            client.start()
            runCurrent()

            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            // FX1-2: Online is the TRANSPORT truth — it fires on ready,
            // not after the whole phase-2 chain. capabilities went out but
            // is still unanswered.
            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertTrue(transport.sent.last().contains("client.capabilities"))

            // Consumer ordering is preserved: an event that arrives before
            // phase 2 settles is buffered, not delivered; and a public RPC
            // (the VM's resume lane) queues behind the settle gate so replay
            // can never interleave with a fresh bind.
            transport.frame("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s1","seq":1,"payload":{"text":"hi"}}}""")
            runCurrent()
            assertTrue("event buffered until settle", events.isEmpty())
            val ping = async { client.ping() }
            runCurrent()
            assertTrue("public rpc queues behind phase 2", ping.isActive)
            assertTrue(transport.sent.none { it.contains("\"method\":\"ping\"") })

            val caps = transport.sent.last { it.contains("client.capabilities") }
            transport.frame(TestFrames.respondTo(caps, """{"server_requests":["approval","clarify"]}"""))
            runCurrent()
            assertEquals(listOf("message.delta"), events)
            assertTrue(ping.isActive) // ping frame goes out after settle…
            val pingWire = transport.sent.last { it.contains("\"method\":\"ping\"") }
            val id = Json.parseToJsonElement(pingWire).jsonObject.getValue("id").jsonPrimitive.long
            transport.frame("""{"jsonrpc":"2.0","id":$id,"result":{"pong":true}}""")
            assertEquals(PingResult(pong = true), ping.await())
        } finally {
            collector.cancel(); client.stop(); runCurrent()
        }
    }

    @Test
    fun `capabilities go out right after gateway ready and status goes online`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = newClient(transport, watermarks)
        val resyncSignals = mutableListOf<ResyncSignal>()
        val collector = launch { client.resync.toList(resyncSignals) }
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            // BL-10 r2: the replays of the connection are over (there was nothing to replay), said once, with no verdict
            assertEquals(listOf<ResyncSignal>(ResyncSignal.Fresh, ResyncSignal.Settled(emptyMap())), resyncSignals)
            assertEquals("e1", watermarks.snapshot().epoch)
            assertTrue("no events.since on a fresh connect", transport.sent.none { it.contains("session.events.since") })
        } finally {
            collector.cancel(); client.stop(); runCurrent()
        }
    }

    @Test
    fun `persistent pairing rejection retries with backoff then halts`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            transport.nextConnectFailure = PairingRejectedException("device key not paired (401)")
            client.start()
            runCurrent()
            val first = client.status.value
            assertTrue("first 401 must retry, was $first", first is TransportStatus.WaitingToRetry)

            // keep rejecting: the loop must eventually give up and surface Halted
            // one rejected attempt per step: re-arm, then outlast the (<=30 s) backoff
            repeat(GatewayClient.MAX_AUTH_RETRIES) {
                transport.nextConnectFailure = PairingRejectedException("device key not paired (401)")
                advanceTimeBy(31_000); runCurrent()
            }
            val status = client.status.value
            assertTrue("halted, was $status", status is TransportStatus.Halted)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `first 401 right after pairing is retried and the next attempt connects`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            transport.nextConnectFailure = PairingRejectedException("device key not paired (401)")
            client.start()
            runCurrent()
            assertTrue(client.status.value is TransportStatus.WaitingToRetry)
            advanceTimeBy(600); runCurrent() // first backoff is 500 ms
            assertEquals(2, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── request/response correlation ────────────────────────────────────

    @Test
    fun `responses correlate by numeric id and decode typed results`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            val ping = async { client.ping() }
            runCurrent()
            val wire = transport.sent.last()
            assertTrue(wire.contains("\"method\":\"ping\""))
            val id = Json.parseToJsonElement(wire).jsonObject.getValue("id").jsonPrimitive.long

            // an srq-string id response must NOT satisfy a numeric call…
            transport.frame("""{"jsonrpc":"2.0","id":"srq-zz","result":{"pong":true}}""")
            // …nor a response for an unknown numeric id
            transport.frame("""{"jsonrpc":"2.0","id":${id + 500},"result":{"pong":true}}""")
            runCurrent()
            assertTrue("ping still pending", ping.isActive)

            transport.frame("""{"jsonrpc":"2.0","id":$id,"result":{"pong":true}}""")
            assertEquals(PingResult(pong = true), ping.await())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `error frames surface as RpcException with code and message`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            val ping = async { runCatching { client.ping() } }
            runCurrent()
            transport.frame(TestFrames.respondErrorTo(transport.sent.last(), 4000, "params.text: extra key"))
            val failure = ping.await().exceptionOrNull()
            assertTrue("RpcException, was $failure", failure is RpcException)
            assertEquals(4000, (failure as RpcException).code)
            assertTrue(failure.message!!.contains("extra key"))
        } finally {
            client.stop(); runCurrent()
        }
    }

    /**
     * S9, 2026-11-27: a session.resume Hermes took more than 30 s to answer threw `withTimeout`'s own exception, a
     * CancellationException; the chat rethrew it as cancellation and its skeleton stayed up for good. An unanswered
     * call is now an ordinary failure, and the caller's coroutine is still alive to handle it.
     */
    @Test
    fun `an unanswered call fails with RpcTimeoutException, not a cancellation`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            val ping = async { runCatching { client.ping() } }
            runCurrent()
            advanceTimeBy(config.rpcTimeoutMs + 1)
            runCurrent()
            val failure = ping.await().exceptionOrNull()
            assertTrue("a plain failure, was $failure", failure is RpcTimeoutException)
            assertTrue(failure !is kotlinx.coroutines.CancellationException)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `in-flight calls fail on disconnect`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            val ping = async { runCatching { client.ping() } }
            runCurrent()
            transport.close(1001, "idle timeout")
            runCurrent()
            val failure = ping.await().exceptionOrNull()
            assertTrue("connection lost, was $failure", failure is ConnectionLostException)
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── events + watermarks ─────────────────────────────────────────────

    @Test
    fun `events partition by session id and watermarks advance`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = newClient(transport, watermarks)
        val forA = mutableListOf<GatewayFrame.Event>()
        val forB = mutableListOf<GatewayFrame.Event>()
        val collectors = listOf(
            launch { client.eventsFor("s-A").toList(forA) },
            launch { client.eventsFor("s-B").toList(forB) },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            runCurrent()

            transport.frame(TestFrames.messageDelta("s-A", 1))
            transport.frame(TestFrames.messageDelta("s-B", 2))
            transport.frame(TestFrames.messageDelta("s-A", 3))
            transport.frame(TestFrames.messageComplete("s-A", 4))
            runCurrent()

            assertEquals(listOf(1L, 3L, 4L), forA.map { it.frame.params.seq })
            assertEquals(listOf(2L), forB.map { it.frame.params.seq })
            assertEquals(mapOf("s-A" to 4L, "s-B" to 2L), watermarks.snapshot().seqs)
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    @Test
    fun `delta watermark persistence throttles within the window`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        var clock = 100_000L
        val client = GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = config,
            scope = this,
            backoff = backoff,
            now = { clock },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            clock += 5 // elapsed since "never persisted" is huge → first delta persists
            transport.frame(TestFrames.messageDelta("s-A", 1))
            runCurrent()
            assertEquals(mapOf("s-A" to 1L), watermarks.snapshot().seqs)

            clock += 100 // inside the throttle window → delta not persisted…
            transport.frame(TestFrames.messageDelta("s-A", 2))
            runCurrent()
            assertEquals("throttled", mapOf("s-A" to 1L), watermarks.snapshot().seqs)

            clock += 3_000 // window elapsed → persists
            transport.frame(TestFrames.messageDelta("s-A", 3))
            runCurrent()
            assertEquals(mapOf("s-A" to 3L), watermarks.snapshot().seqs)

            // non-delta always persists, even inside the window
            clock += 10
            transport.frame(TestFrames.messageComplete("s-A", 4))
            runCurrent()
            assertEquals(mapOf("s-A" to 4L), watermarks.snapshot().seqs)
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── server requests ─────────────────────────────────────────────────

    @Test
    fun `server requests surface typed, answer as plain response frames, and withdraw on cancel`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        val prompts = mutableListOf<AgentPrompt>()
        val collector = launch { client.prompts.toList(prompts) }
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            runCurrent()

            // approval: typed decode + answer
            transport.frame(TestFrames.approvalRequest())
            runCurrent()
            val approval = prompts.filterIsInstance<AgentPrompt.Approval>().single()
            assertEquals("s-7f3a2bc41d", approval.sessionId)
            assertEquals(listOf<AgentPrompt.Active>(approval), client.openPrompts())

            assertTrue(client.respondApproval(approval, ApprovalChoice.ONCE))
            val answerJson = Json.parseToJsonElement(transport.sent.last()).jsonObject
            assertEquals("srq-9f2c41ab07de", answerJson.getValue("id").jsonPrimitive.content)
            assertEquals("once", answerJson.getValue("result").jsonObject.getValue("choice").jsonPrimitive.content)
            assertTrue("no method key on answers", "method" !in answerJson)
            assertTrue("prompt closed after answering", client.openPrompts().isEmpty())

            // desktop bridge: unsupported → error result, never a stall
            transport.frame(TestFrames.srqFrame("srq-terminal01", "terminal.read", """{"session_id":"s-x","n":10}"""))
            runCurrent()
            val bridge = client.openPrompts().single()
            assertTrue(client.respondUnsupported(bridge))
            val bridgeJson = Json.parseToJsonElement(transport.sent.last()).jsonObject
            assertEquals(-32601, bridgeJson.getValue("error").jsonObject.getValue("code").jsonPrimitive.long)

            // request.cancel withdraws an open prompt
            transport.frame(TestFrames.approvalRequest())
            runCurrent()
            val second = client.openPrompts().single()
            transport.frame(TestFrames.requestCancel(second.srqId))
            runCurrent()
            assertTrue("withdrawn", client.openPrompts().isEmpty())
            val cancelled = prompts.filterIsInstance<AgentPrompt.Cancelled>().single()
            assertEquals(second.srqId, cancelled.srqId)
            assertEquals("superseded", cancelled.reason)
            val sentBefore = transport.sent.size
            assertTrue(
                "answering a withdrawn prompt is refused, never thrown",
                !client.respondApproval(second as AgentPrompt.Approval, ApprovalChoice.DENY),
            )
            assertEquals("nothing goes on the wire", sentBefore, transport.sent.size)
        } finally {
            collector.cancel(); client.stop(); runCurrent()
        }
    }

    // ── replay / resync ─────────────────────────────────────────────────

    @Test
    fun `same epoch replays each watermarked session via events since`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val resyncSignals = mutableListOf<ResyncSignal>()
        val forS1 = mutableListOf<GatewayFrame.Event>()
        val prompts = mutableListOf<AgentPrompt>()
        val collectors = listOf(
            launch { client.resync.toList(resyncSignals) },
            launch { client.eventsFor("s1").toList(forS1) },
            launch { client.prompts.toList(prompts) },
        )
        try {
            client.start()
            runCurrent()
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()

            // X1-B: capabilities and the replay are in flight together — name them.
            assertTrue(transport.sent.any { it.contains("client.capabilities") })
            transport.frame(
                TestFrames.respondTo(
                    transport.sent.first { it.contains("client.capabilities") },
                    """{"server_requests":["sudo"]}""",
                ),
            )
            runCurrent()

            // events.since carries the persisted watermark
            val since = transport.sent.first { it.contains("session.events.since") }
            assertTrue(since.contains("session.events.since"))
            assertTrue(since.contains("\"last_seen\":5"))
            assertTrue(since.contains("\"session_id\":\"s1\""))
            transport.frame(
                TestFrames.respondTo(
                    since,
                    TestFrames.eventsSinceResult(
                        epoch = "e1",
                        latestSeq = 7,
                        eventsJson = """[
                            {"type":"message.delta","session_id":"s1","seq":6,"payload":{"text":"replayed"}},
                            {"type":"message.complete","session_id":"s1","seq":7,"payload":{"text":"done","status":"ok"}}
                        ]""",
                        openRequestsJson = """[
                            {"id":"srq-sudo000001","method":"sudo","params":{"session_id":"s1","command":"apt update"}}
                        ]""",
                    ),
                ),
            )
            runCurrent()

            assertEquals(listOf(6L, 7L), forS1.map { it.frame.params.seq })
            assertEquals(mapOf("s1" to 7L), watermarks.snapshot().seqs)
            assertTrue(
                "open sudo request re-delivered",
                prompts.any { it is AgentPrompt.Sudo && it.srqId == "srq-sudo000001" },
            )
            assertEquals(
                ResyncSignal.Replayed("s1", 2, false),
                resyncSignals.filterIsInstance<ResyncSignal.Replayed>().single(),
            )
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    /** BL-62: a refusal that is one chat's own, known or not, leaves the connection up, and that chat reads itself again. */
    @Test
    fun `a replay refused for a reason of the chat's own counts as cut, and the connect comes online`() = runTest {
        for (message in listOf("permission_denied", "a_reason_of_tomorrow")) {
            val transport = ScriptedTransport()
            val watermarks = InMemoryWatermarks()
            watermarks.setEpoch("e1")
            watermarks.setSeq("s1", 5)
            val client = newClient(transport, watermarks)
            val signals = mutableListOf<ResyncSignal>()
            val collector = launch { client.resync.toList(signals) }
            try {
                client.start()
                runCurrent()
                transport.frame(TestFrames.gatewayReady("e1"))
                runCurrent()
                transport.frame(TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
                runCurrent()
                transport.frame(TestFrames.respondErrorTo(transport.sent.first { it.contains("session.events.since") }, 4001, message))
                runCurrent()
                assertTrue(message, client.status.value is TransportStatus.Online)
                assertTrue(message, ResyncSignal.Replayed("s1", 0, true) in signals)
                assertEquals("the seq stays", 5L, watermarks.snapshot().seqs["s1"])
            } finally {
                collector.cancel()
                client.stop()
                runCurrent()
            }
        }
    }

    /**
     * karga-dev #26: the drawer lists a bot's stored chats, and opening one watermarks it. Hermes keeps a session's
     * replay only while it holds that session (it detaches one on disconnect, and reaps or tears it down after its
     * idle time), so by the next reconnect it refuses the replay of such a chat. One refused session must cost its
     * watermark, not the connection: read as a failed setup, it tore the connect down, and the phone asked again
     * every backoff and never came online.
     */
    @Test
    fun `a replay refused as not found is forgotten, and the connect comes online`() = runTest {
        // Hermes' own wording, and the class karga-core names it by
        for ((code, message) in listOf(4001 to "not_found", 4001 to "session not found")) {
            val transport = ScriptedTransport()
            val watermarks = InMemoryWatermarks()
            watermarks.setEpoch("e1")
            watermarks.setSeq("a-stored-chat", 3)
            watermarks.setSeq("s1", 5)
            val client = newClient(transport, watermarks)
            val resyncSignals = mutableListOf<ResyncSignal>()
            val forS1 = mutableListOf<GatewayFrame.Event>()
            val collectors = listOf(
                launch { client.resync.toList(resyncSignals) },
                launch { client.eventsFor("s1").toList(forS1) },
            )
            try {
                client.start()
                runCurrent()
                transport.frame(TestFrames.gatewayReady("e1"))
                runCurrent()
                transport.frame(
                    TestFrames.respondTo(
                        transport.sent.first { it.contains("client.capabilities") },
                        """{"server_requests":[]}""",
                    ),
                )
                runCurrent()

                transport.frame(
                    TestFrames.respondErrorTo(
                        transport.sent.first { it.contains("\"session_id\":\"a-stored-chat\"") },
                        code,
                        message,
                    ),
                )
                transport.frame(
                    TestFrames.respondTo(
                        transport.sent.first { it.contains("\"session_id\":\"s1\"") },
                        TestFrames.eventsSinceResult(
                            epoch = "e1",
                            latestSeq = 7,
                            eventsJson = """[{"type":"message.complete","session_id":"s1","seq":7,"payload":{"text":"done","status":"ok"}}]""",
                        ),
                    ),
                )
                runCurrent()

                assertEquals("'$message': the session is forgotten, the other kept", mapOf("s1" to 7L), watermarks.snapshot().seqs)
                assertEquals(listOf(7L), forS1.map { it.frame.params.seq })
                assertEquals(
                    listOf(ResyncSignal.Replayed("s1", 1, false)),
                    resyncSignals.filterIsInstance<ResyncSignal.Replayed>(),
                )
                // BL-10 r2: the refused session has no verdict; the one answered has
                assertEquals(
                    listOf(ResyncSignal.Settled(mapOf("s1" to ReplayVerdict("s1", count = 1, truncated = false, latestSeq = 7)))),
                    resyncSignals.filterIsInstance<ResyncSignal.Settled>(),
                )
                assertTrue("'$message': one refused session is no failed setup", transport.up)
                assertEquals("'$message': the socket stays up", 1, transport.connectCount.get())
            } finally {
                collectors.forEach { it.cancel() }; client.stop(); runCurrent()
            }
        }
    }

    /**
     * BL-10 r2: the signal that the replays of a connection are over comes once they are, before the connection settles,
     * and carries what that connection's replays answered. A second connection hands out nothing of the first's.
     */
    @Test
    fun `settled says what this connection's replays answered, once they are over, and never an earlier connection's`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val signals = mutableListOf<ResyncSignal>()
        val collector = launch { client.resync.toList(signals) }
        try {
            client.start()
            runCurrent()
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
            runCurrent()
            assertTrue("not said while a replay is unanswered", signals.filterIsInstance<ResyncSignal.Settled>().isEmpty())
            transport.frame(
                TestFrames.respondTo(
                    transport.sent.first { it.contains("session.events.since") },
                    TestFrames.eventsSinceResult(epoch = "e1", latestSeq = 7, truncated = true),
                ),
            )
            runCurrent()
            val first = signals.filterIsInstance<ResyncSignal.Settled>().single()
            assertEquals(mapOf("s1" to ReplayVerdict("s1", count = 0, truncated = true, latestSeq = 7)), first.verdicts)

            // the socket drops and comes back: the server no longer holds the session, so its replay is refused and
            // nothing is answered on this connection
            transport.close(1000, "gone")
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            assertEquals("reconnected", 2, transport.connectCount.get())
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
            transport.frame(TestFrames.respondErrorTo(transport.sent.last { it.contains("session.events.since") }, 4001, "not_found"))
            runCurrent()
            val settled = signals.filterIsInstance<ResyncSignal.Settled>()
            assertEquals("once per connection", 2, settled.size)
            assertEquals("the first connection's verdict is not handed out again", emptyMap<String, ReplayVerdict>(), settled.last().verdicts)
        } finally {
            collector.cancel(); client.stop(); runCurrent()
        }
    }

    /** The boundary of the rules above: a server that cannot answer now is still a failed setup, and is asked again. */
    @Test
    fun `a replay the server cannot answer now still fails the setup`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        try {
            client.start()
            runCurrent()
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            transport.frame(
                TestFrames.respondTo(
                    transport.sent.first { it.contains("client.capabilities") },
                    """{"server_requests":[]}""",
                ),
            )
            runCurrent()
            transport.frame(TestFrames.respondErrorTo(transport.sent.first { it.contains("session.events.since") }, 4001, "storage_unavailable"))
            runCurrent()

            assertFalse("the connect is torn down for a new attempt", transport.up)
            assertEquals("and the watermark waits for it", mapOf("s1" to 5L), watermarks.snapshot().seqs)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `changed epoch clears watermarks and signals full resync`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e0")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val resyncSignals = mutableListOf<ResyncSignal>()
        val collector = launch { client.resync.toList(resyncSignals) }
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            // BL-10 r2: a restarted backend is Full's whole word: no Settled follows it
            assertEquals(listOf<ResyncSignal>(ResyncSignal.Full("e1", "e0")), resyncSignals)
            val snapshot = watermarks.snapshot()
            assertEquals("e1", snapshot.epoch)
            assertTrue("watermarks reset", snapshot.seqs.isEmpty())
            assertTrue("no events.since after epoch change", transport.sent.none { it.contains("session.events.since") })
        } finally {
            collector.cancel(); client.stop(); runCurrent()
        }
    }

    /** The first frame of Hermes 1.0: it says the chats are behind a session authority. */
    private fun sessionAuthorityReady(epoch: String): String =
        TestFrames.gatewayReady(epoch).replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true")

    /**
     * BL-09: Hermes 1.0 counts a session's `seq` in an epoch of the session's own, and answers `session.events.since`
     * without `replay_epoch` as truncated, with no event: every reconnect read as one that lost events. The epoch
     * travels beside `seq` on each live frame, so it is kept with the seq; the replay is asked for under it; and the
     * answer's `epoch` and `latest_seq` are kept together.
     */
    @Test
    fun `a session authority is asked for the replay under the epoch its seq counts in`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = newClient(transport, watermarks)
        val signals = mutableListOf<ResyncSignal>()
        val collector = launch { client.resync.toList(signals) }
        try {
            client.start()
            runCurrent()
            transport.frame(sessionAuthorityReady("e1"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            runCurrent()
            assertTrue(client.isSessionAuthority)

            // a live frame: its seq counts in the session's epoch
            transport.frame(
                """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"s1","seq":5,"replay_epoch":"p1",""" +
                    """"payload":{"text":"done","status":"ok"}}}""",
            )
            runCurrent()
            assertEquals(mapOf("s1" to 5L), watermarks.snapshot().seqs)
            assertEquals(mapOf("s1" to "p1"), watermarks.snapshot().sessionEpochs)

            // the socket drops and comes back under the same process epoch
            transport.close(1000, "gone")
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            assertEquals("reconnected", 2, transport.connectCount.get())
            transport.frame(sessionAuthorityReady("e1"))
            runCurrent()
            val since = transport.sent.last { it.contains("session.events.since") }
            assertTrue("asked under the epoch the seq counts in: $since", since.contains("\"replay_epoch\":\"p1\""))
            assertTrue(since.contains("\"last_seen\":5"))
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
            transport.frame(TestFrames.respondTo(since, TestFrames.eventsSinceResult(epoch = "p1", latestSeq = 7)))
            runCurrent()

            assertEquals(listOf<ResyncSignal>(ResyncSignal.Replayed("s1", 0, false)), signals.filterIsInstance<ResyncSignal.Replayed>())
            val kept = watermarks.snapshot()
            assertEquals(mapOf("s1" to 7L), kept.seqs)
            assertEquals("the answer's epoch is kept with its seq", mapOf("s1" to "p1"), kept.sessionEpochs)
        } finally {
            collector.cancel(); client.stop(); runCurrent()
        }
    }

    /** BL-09: a gateway without the session authority speaks the older contract, which refuses a key it does not know. */
    @Test
    fun `a gateway without the session authority is asked for a replay without the epoch`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5, "p1")
        val client = newClient(transport, watermarks)
        try {
            client.start()
            runCurrent()
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            val since = transport.sent.first { it.contains("session.events.since") }
            assertFalse("no key the older contract does not know: $since", since.contains("replay_epoch"))
            assertTrue(since.contains("\"last_seen\":5"))
            transport.frame(TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
            transport.frame(TestFrames.respondTo(since, TestFrames.eventsSinceResult(epoch = "p1", latestSeq = 7)))
            runCurrent()
            assertEquals(TransportStatus.Online("e1"), client.status.value)
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── offline queue ───────────────────────────────────────────────────

    @Test
    fun `prompts park offline and flush in order after reconnect`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            val one = async { client.promptSubmit("s1", "one") }
            val two = async { client.promptSubmit("s1", "two") }
            val three = async { client.promptSubmit("s1", "three") }
            runCurrent()
            assertTrue("nothing sent while offline", transport.sent.isEmpty())
            assertTrue("parked", one.isActive && two.isActive && three.isActive)

            client.start()
            runCurrent()
            goOnline(transport, "e1")
            runCurrent()

            val promptFrames = transport.sent.filter { it.contains("prompt.submit") }
            assertEquals(3, promptFrames.size)
            val texts = promptFrames.map {
                Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject
                    .getValue("text").jsonPrimitive.content
            }
            assertEquals(listOf("one", "two", "three"), texts)

            promptFrames.forEachIndexed { index, frame ->
                transport.frame(TestFrames.respondTo(frame, """{"user_row_id":${index + 10L}}"""))
            }
            runCurrent()
            assertEquals(listOf(10L, 11L, 12L), listOf(one.await(), two.await(), three.await()).map { it.userRowId!! })
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── reconnect policy ────────────────────────────────────────────────

    @Test
    fun `retryable close reconnects with backoff and replays`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = newClient(transport, watermarks)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            assertEquals(1, transport.connectCount.get())

            transport.close(1001, "idle timeout")
            runCurrent()
            val waiting = client.status.value
            assertTrue("waiting-to-retry in between, was $waiting", waiting is TransportStatus.WaitingToRetry)

            // virtual clock: the 500 ms backoff elapses, reconnect happens
            advanceTimeBy(500)
            runCurrent()
            assertEquals("reconnected after the backoff window", 2, transport.connectCount.get())
            transport.frame(TestFrames.gatewayReady("e1"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":["approval"]}"""))
            runCurrent()

            assertEquals(2, transport.connectCount.get())
            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertEquals("epoch persisted across the flap", "e1", watermarks.snapshot().epoch)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `1011 upstream lost reconnects immediately`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            transport.close(1011, "upstream lost")
            runCurrent()

            assertEquals("no backoff delay for 1011", 2, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `dashboard 4401 halts after being online`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            transport.close(4401, "auth required")
            runCurrent()

            val status = client.status.value
            assertTrue("halted, was $status", status is TransportStatus.Halted)
            assertEquals("no retry after halt", 1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── heartbeat ───────────────────────────────────────────────────────

    @Test
    fun `slow pongs at two thirds of the pong budget do not kill the socket`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(
            transport,
            cfg = config.copy(
                heartbeatIntervalMs = 15_000,
                pongTimeoutMs = ConnectionConfig.DEFAULT_PONG_TIMEOUT_MS,
                maxMissedPings = 2,
            ),
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            assertEquals(1, transport.connectCount.get())

            // FX1-1 (AUD1 F2): a loaded dashboard answered gateway.ping in
            // ~40 s in the field. Against the new 60 s pong budget that is
            // NOT a miss — the same two-thirds ratio that used to trip
            // maxMissedPings at 30 s and tear healthy ~100 s sessions. The
            // poller answers every ping 40 s after it was sent, across
            // several heartbeat windows; the socket must never be torn down.
            val firstSeen = mutableMapOf<Long, Long>()
            val answered = mutableSetOf<Long>()
            backgroundScope.launch {
                while (true) {
                    for (frame in transport.sent) {
                        if (!frame.contains("\"method\":\"ping\"")) continue
                        val id = Json.parseToJsonElement(frame).jsonObject.getValue("id").jsonPrimitive.long
                        if (id !in firstSeen) firstSeen[id] = testScheduler.currentTime
                        if (id !in answered && testScheduler.currentTime - firstSeen.getValue(id) >= 40_000) {
                            answered += id
                            transport.frame("""{"jsonrpc":"2.0","id":$id,"result":{"pong":true}}""")
                        }
                    }
                    delay(1_000)
                }
            }
            advanceTimeBy(150_000)
            runCurrent()
            assertEquals("slow pongs never trip maxMissedPings", 1, transport.connectCount.get())
            assertTrue(client.status.value is TransportStatus.Online)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `missed pings force a reconnect`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(
            transport,
            cfg = config.copy(heartbeatIntervalMs = 1_000, pongTimeoutMs = 2_000, maxMissedPings = 2),
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            assertEquals(1, transport.connectCount.get())

            // Two heartbeat windows with no pong (t=1s ping → 3s timeout,
            // t=4s ping → 6s timeout) → client-initiated close → reconnect.
            // Bounded advance: the heartbeat is periodic, advanceUntilIdle
            // would never idle.
            advanceTimeBy(10_000)
            runCurrent()
            assertTrue(transport.connectCount.get() >= 2)
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── N8 P5: the backoff ladder resets after a healthy session ───────

    @Test
    fun `a session online over 60s resets the backoff ladder`() = runTest {
        var clock = 0L
        val transport = ScriptedTransport()
        val client = newClient(transport, now = { clock })
        try {
            // climb one rung: a failed attempt before any session
            transport.nextConnectFailure = java.io.IOException("no route")
            client.start()
            runCurrent()
            assertTrue(client.status.value is TransportStatus.WaitingToRetry)

            advanceTimeBy(500); runCurrent() // attempt 2 connects
            goOnline(transport, "e1")

            clock += 61_000 // healthy: Online for over a minute
            transport.close(1001, "idle timeout")
            runCurrent()

            val waiting = client.status.value as TransportStatus.WaitingToRetry
            assertEquals("healthy session resets to the base delay", 500L, waiting.delayMs)
            assertEquals(1, waiting.attempt)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `short online sessions keep the ladder climbing`() = runTest {
        var clock = 0L
        val transport = ScriptedTransport()
        val client = newClient(transport, now = { clock })
        try {
            client.start()
            runCurrent()
            val expected = listOf(500L, 1_000L, 2_000L)
            for (delay in expected) {
                goOnline(transport, "e1")
                clock += 5_000 // short: well under the 60 s threshold
                transport.close(1001, "idle timeout")
                runCurrent()
                val waiting = client.status.value as TransportStatus.WaitingToRetry
                assertEquals(delay, waiting.delayMs)
                advanceTimeBy(delay); runCurrent()
            }
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── N8 P3: network-aware reconnect ─────────────────────────────────

    @Test
    fun `no network parks the loop with zero attempts`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = false, hasVpn = false))
        val client = newClient(transport, network = monitor, isForeground = { false })
        try {
            client.start()
            runCurrent()

            // 14 simulated minutes parked (under the 15-min safety valve):
            // no connect attempts, no timers
            advanceTimeBy(14 * 60_000)
            runCurrent()
            assertEquals(0, transport.connectCount.get())

            val waiting = client.status.value as TransportStatus.WaitingToRetry
            assertEquals(GatewayClient.WAITING_FOR_NETWORK, waiting.detail)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `network returning resumes immediately and resets the ladder`() = runTest {
        val transport = ScriptedTransport()
        transport.failAllConnects = true
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
        val client = newClient(transport, network = monitor, isForeground = { false })
        try {
            client.start()
            runCurrent()
            // three failures climb the ladder: 500, 1000, then 2000 pending
            repeat(2) {
                val w = client.status.value as TransportStatus.WaitingToRetry
                advanceTimeBy(w.delayMs); runCurrent()
            }
            assertEquals(3, transport.connectCount.get())
            val third = client.status.value as TransportStatus.WaitingToRetry

            // the route dies: finish the backoff, the loop parks
            monitor.setNetwork(false)
            advanceTimeBy(third.delayMs); runCurrent()
            val parked = client.status.value as TransportStatus.WaitingToRetry
            assertEquals(GatewayClient.WAITING_FOR_NETWORK, parked.detail)
            advanceTimeBy(10 * 60_000); runCurrent()
            assertEquals("parked — no attempts", 3, transport.connectCount.get())

            // the network returns: one attempt at once, ladder reset
            monitor.setNetwork(true)
            runCurrent()
            assertEquals(4, transport.connectCount.get())
            val after = client.status.value as TransportStatus.WaitingToRetry
            assertEquals(500L, after.delayMs)
            assertEquals(1, after.attempt)
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `network without vpn parks only for tailnet hosts`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
        val client = newClient(transport, cfg = config.copy(host = "100.64.0.25"), network = monitor, isForeground = { false })
        try {
            client.start()
            runCurrent()
            advanceTimeBy(10 * 60_000)
            runCurrent()
            assertEquals("tailnet host without VPN stays parked", 0, transport.connectCount.get())

            monitor.setVpn(true)
            runCurrent()
            assertEquals("VPN transport appearing resumes", 1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `network without vpn does not park for a lan host`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
        val client = newClient(transport, cfg = config.copy(host = "192.168.1.10"), network = monitor)
        try {
            client.start()
            runCurrent()
            assertEquals("LAN host never waits for the VPN", 1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `foreground transition kicks the loop while parked`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = false, hasVpn = false))
        val hooks = mutableListOf<() -> Unit>()
        val client = newClient(
            transport,
            cfg = config.copy(host = "100.64.0.25"),
            network = monitor,
            isForeground = { false }, // parked in BACKGROUND — the kick is what wakes it
            onForegroundGained = { hooks += it },
        )
        try {
            client.start()
            runCurrent()
            assertEquals(0, transport.connectCount.get())

            // V opens the app — one attempt now, monitor notwithstanding
            hooks.forEach { it() }
            runCurrent()
            assertEquals(1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `a pause longer than 15 minutes makes one attempt anyway`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = false, hasVpn = false))
        val client = newClient(transport, network = monitor, isForeground = { false })
        try {
            client.start()
            runCurrent()

            // t=15min: safety valve fires, the attempt itself burns the 5 s
            // ready timeout + 500 ms backoff, then the loop parks again
            advanceTimeBy(15 * 60_000 + 6_000)
            runCurrent()
            assertEquals(1, transport.connectCount.get())

            advanceTimeBy(15 * 60_000 + 1_000)
            runCurrent()
            assertEquals("one safety attempt per window", 2, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `background failures cap at 120s and foreground at 30s`() = runTest {
        val bgTransport = ScriptedTransport()
        bgTransport.failAllConnects = true
        var foreground = false
        val bgClient = newClient(bgTransport, isForeground = { foreground })
        try {
            bgClient.start()
            runCurrent()
            val bgDelays = mutableListOf<Long>()
            repeat(10) {
                val w = bgClient.status.value as TransportStatus.WaitingToRetry
                bgDelays += w.delayMs
                advanceTimeBy(w.delayMs); runCurrent()
            }
            assertEquals(
                listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 64_000L, 120_000L, 120_000L),
                bgDelays,
            )
        } finally {
            bgClient.stop(); runCurrent()
        }

        val fgTransport = ScriptedTransport()
        fgTransport.failAllConnects = true
        val fgClient = newClient(fgTransport, isForeground = { true })
        try {
            fgClient.start()
            runCurrent()
            val fgDelays = mutableListOf<Long>()
            repeat(8) {
                val w = fgClient.status.value as TransportStatus.WaitingToRetry
                fgDelays += w.delayMs
                advanceTimeBy(w.delayMs); runCurrent()
            }
            assertEquals(
                listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
                fgDelays,
            )
        } finally {
            fgClient.stop(); runCurrent()
        }
    }

    @Test
    fun `without a monitor the loop behaves exactly as today`() = runTest {
        val transport = ScriptedTransport()
        transport.failAllConnects = true
        val client = newClient(transport) // network = null: registration refused
        try {
            client.start()
            runCurrent()
            assertTrue(client.status.value is TransportStatus.WaitingToRetry)

            // attempts keep coming on schedule, never parked
            advanceTimeBy(500); runCurrent()
            advanceTimeBy(1_000); runCurrent()
            advanceTimeBy(2_000); runCurrent()
            assertEquals(4, transport.connectCount.get())
            assertTrue(client.status.value !is TransportStatus.Halted)
        } finally {
            client.stop(); runCurrent()
        }
    }

    // ── N8 P1: one keepalive, foreground-aware heartbeat ───────────────

    private fun pingCount(transport: ScriptedTransport): Int =
        transport.sent.count { it.contains("\"method\":\"ping\"") }

    private fun answerLastPing(transport: ScriptedTransport) {
        transport.frame(TestFrames.respondTo(transport.sent.last(), """{"pong":true}"""))
    }

    @Test
    fun `heartbeat runs at 60s in the background and 15s in the foreground`() = runTest {
        val transport = ScriptedTransport()
        var foreground = false
        val hooks = mutableListOf<() -> Unit>()
        val client = newClient(
            transport,
            cfg = config.copy(
                heartbeatIntervalMs = 15_000,
                backgroundHeartbeatIntervalMs = 60_000,
                pongTimeoutMs = 10_000,
                maxMissedPings = 2,
            ),
            isForeground = { foreground },
            onForegroundGained = { hooks += it },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            // background: nothing before 60 s, ping #1 right after
            advanceTimeBy(59_000); runCurrent()
            assertEquals("no ping before 60 s in the background", 0, pingCount(transport))
            advanceTimeBy(2_000); runCurrent()
            assertEquals(1, pingCount(transport))
            answerLastPing(transport); runCurrent()

            // still backgrounded: the next wait is another full 60 s
            advanceTimeBy(59_000); runCurrent()
            assertEquals("still on the 60 s cadence", 1, pingCount(transport))
            advanceTimeBy(2_000); runCurrent()
            assertEquals(2, pingCount(transport))
            answerLastPing(transport); runCurrent()

            // foreground return: one ping at once, then the 15 s cadence
            foreground = true
            hooks.forEach { it() }
            runCurrent()
            assertEquals(3, pingCount(transport))
            answerLastPing(transport); runCurrent()

            advanceTimeBy(15_000); runCurrent()
            assertEquals("back on the 15 s cadence", 4, pingCount(transport))
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `returning to the foreground pings at once`() = runTest {
        val transport = ScriptedTransport()
        var foreground = false
        val hooks = mutableListOf<() -> Unit>()
        val client = newClient(
            transport,
            cfg = config.copy(
                heartbeatIntervalMs = 15_000,
                backgroundHeartbeatIntervalMs = 60_000,
                pongTimeoutMs = 10_000,
                maxMissedPings = 2,
            ),
            isForeground = { foreground },
            onForegroundGained = { hooks += it },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")

            advanceTimeBy(50_000); runCurrent() // mid-60 s wait, nothing sent
            assertEquals(0, pingCount(transport))

            foreground = true
            hooks.forEach { it() }
            runCurrent() // N8: one ping at once
            assertEquals(1, pingCount(transport))
            answerLastPing(transport); runCurrent()

            advanceTimeBy(15_000); runCurrent() // back on the 15 s cadence
            assertEquals(2, pingCount(transport))
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `two missed pongs still disconnect at the slow background cadence`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(
            transport,
            cfg = config.copy(
                heartbeatIntervalMs = 15_000,
                backgroundHeartbeatIntervalMs = 60_000,
                pongTimeoutMs = 10_000,
                maxMissedPings = 2,
            ),
            isForeground = { false },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            assertEquals(1, transport.connectCount.get())

            // t=60 s ping → miss at 70; t=130 ping → miss at 140 → declared
            // dead → reconnect after the 500 ms backoff
            advanceTimeBy(150_000)
            runCurrent()
            assertTrue(transport.connectCount.get() >= 2)
        } finally {
            client.stop(); runCurrent()
        }
    }
}
