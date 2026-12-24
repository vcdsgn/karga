package com.karga.android.net

import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.SessionResumeParams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-41: a reply that lacks a list, or holds a part the app cannot read, costs that part. It never ends the connection.
 * Before, a decode failure in the reconnect replay or in `gateway.ready` was read as a failed setup: the connect was
 * torn down, and the phone retried for ever against a Hermes whose contract had moved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientLenientReadTest {

    private val config = ConnectionConfig(
        host = "test",
        port = 1,
        heartbeatIntervalMs = 0,
        readyTimeoutMs = 5_000,
        rpcTimeoutMs = 60_000,
        pongTimeoutMs = 10_000,
    )

    private val backoff = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)

    private fun TestScope.newClient(transport: ScriptedTransport, watermarks: WatermarkStore = InMemoryWatermarks()) =
        GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = config,
            scope = this,
            backoff = backoff,
        )

    private suspend fun TestScope.goOnline(transport: ScriptedTransport, epoch: String) {
        transport.frame(TestFrames.gatewayReady(epoch))
        runCurrent()
        transport.frame(TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
        runCurrent()
    }

    private val oneEvent = """{"type":"message.complete","session_id":"s1","seq":6,"payload":{"text":"done","status":"ok"}}"""

    @Test
    fun `a replay answer without open_requests ends online, with its events applied`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val forS1 = mutableListOf<GatewayFrame.Event>()
        val signals = mutableListOf<ResyncSignal>()
        val collectors = listOf(
            launch { client.eventsFor("s1").toList(forS1) },
            launch { client.resync.toList(signals) },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            val since = transport.sent.first { it.contains("session.events.since") }
            transport.frame(
                TestFrames.respondTo(
                    since,
                    """{"count":1,"epoch":"e1","events":[$oneEvent],"latest_seq":6,"truncated":false}""",
                ),
            )
            runCurrent()

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertEquals(listOf(6L), forS1.map { it.frame.params.seq })
            assertEquals(listOf(ResyncSignal.Replayed("s1", 1, false)), signals.filterIsInstance<ResyncSignal.Replayed>())
            assertEquals(mapOf("s1" to 6L), watermarks.snapshot().seqs)
            assertTrue("the socket stays up", transport.up)
            assertEquals("and is not reopened", 1, transport.connectCount.get())
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    @Test
    fun `a replay answer that cannot be read at all ends online and says truncated`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val forS1 = mutableListOf<GatewayFrame.Event>()
        val signals = mutableListOf<ResyncSignal>()
        val collectors = listOf(
            launch { client.eventsFor("s1").toList(forS1) },
            launch { client.resync.toList(signals) },
        )
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            val since = transport.sent.first { it.contains("session.events.since") }
            // `latest_seq` is gone: nothing of the answer can be placed
            transport.frame(TestFrames.respondTo(since, """{"count":1,"epoch":"e1","events":[$oneEvent],"truncated":false}"""))
            runCurrent()

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertEquals("no event of an answer that cannot be placed", emptyList<GatewayFrame.Event>(), forS1)
            assertEquals(listOf(ResyncSignal.Replayed("s1", 0, true)), signals.filterIsInstance<ResyncSignal.Replayed>())
            assertEquals(
                listOf(ResyncSignal.Settled(mapOf("s1" to ReplayVerdict("s1", count = 0, truncated = true, latestSeq = 5)))),
                signals.filterIsInstance<ResyncSignal.Settled>(),
            )
            assertEquals("the watermark is left as it was", mapOf("s1" to 5L), watermarks.snapshot().seqs)
            assertTrue(transport.up)
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    @Test
    fun `gateway ready without skin and change_events ends online`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            transport.frame(
                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"e1"}}}""",
            )
            runCurrent()
            assertEquals(TransportStatus.Online("e1"), client.status.value)
            transport.frame(TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
            runCurrent()
            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertEquals(1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    /** What the ready reads by hand must not fail on a value of another shape: the epoch is empty then, as when missing. */
    @Test
    fun `gateway ready with an object where its epoch should be, and a list for its authority, ends online`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        try {
            client.start()
            runCurrent()
            transport.frame(
                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":{},"session_authority":[]}}}""",
            )
            runCurrent()
            assertEquals(TransportStatus.Online(""), client.status.value)
            transport.frame(TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""))
            runCurrent()
            assertEquals(TransportStatus.Online(""), client.status.value)
            assertEquals(1, transport.connectCount.get())
        } finally {
            client.stop(); runCurrent()
        }
    }

    @Test
    fun `a replay with one unreadable entry in open_requests keeps the others`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val prompts = mutableListOf<AgentPrompt>()
        val collectors = listOf(launch { client.prompts.toList(prompts) })
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            transport.frame(
                TestFrames.respondTo(
                    transport.sent.first { it.contains("session.events.since") },
                    TestFrames.eventsSinceResult(
                        epoch = "e1",
                        latestSeq = 6,
                        openRequestsJson = """[
                            {"id":"srq-sudo000001","method":"sudo","params":{"session_id":"s1","command":"apt update"}},
                            {"id":5,"method":"sudo"}
                        ]""",
                    ),
                ),
            )
            runCurrent()

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertTrue(
                "the entry that can be read is kept",
                prompts.any { it is AgentPrompt.Sudo && it.srqId == "srq-sudo000001" },
            )
            assertEquals(listOf("srq-sudo000001"), client.openPrompts().map { it.srqId })
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    /** An approval of a kind, an effect and a boundary a later Hermes declares: every key the contract of this build does not know. */
    private val approvalOfALaterHermes = """{"request_id":"apr-1","session_id":"s1","command":"rm -rf build","description":"Remove the build folder",""" +
        """"choices":["once","deny"],"kind":"something_new","effect":{"action":"teleport"},"boundary":{"host":"example.ts.net"}}"""

    private fun assertTheCardIsUp(prompts: List<AgentPrompt>) {
        val card = prompts.filterIsInstance<AgentPrompt.Approval>().single()
        assertEquals("rm -rf build", card.params.command)
        assertEquals("Remove the build folder", card.params.description)
        assertEquals(listOf(ApprovalChoice.ONCE, ApprovalChoice.DENY), card.params.choices)
        assertNull("a kind this contract does not know is left out, not guessed", card.params.kind)
        assertNull("an effect with an action it does not know is left out", card.params.effect)
        assertNull("a boundary without its required fields is left out", card.params.boundary)
    }

    @Test
    fun `an approval of a kind this contract does not know is still said, with its command, description and choices`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        val prompts = mutableListOf<AgentPrompt>()
        val collectors = listOf(launch { client.prompts.toList(prompts) })
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            transport.frame(TestFrames.srqFrame("srq-approval0001", "approval", approvalOfALaterHermes))
            runCurrent()

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertTheCardIsUp(prompts)
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    @Test
    fun `the same approval, as an entry of open_requests, is said too`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks)
        val prompts = mutableListOf<AgentPrompt>()
        val collectors = listOf(launch { client.prompts.toList(prompts) })
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            transport.frame(
                TestFrames.respondTo(
                    transport.sent.first { it.contains("session.events.since") },
                    TestFrames.eventsSinceResult(epoch = "e1", latestSeq = 6, openRequestsJson = """[{"id":"srq-approval0001","method":"approval","params":$approvalOfALaterHermes}]"""),
                ),
            )
            runCurrent()

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertTheCardIsUp(prompts)
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }

    @Test
    fun `a resume answer with one unreadable entry in open_requests keeps the others, and withdraws nothing`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport)
        val prompts = mutableListOf<AgentPrompt>()
        val collectors = listOf(launch { client.prompts.toList(prompts) })
        try {
            client.start()
            runCurrent()
            goOnline(transport, "e1")
            // a request known as open when the ask goes out
            transport.frame(TestFrames.srqFrame("srq-known00001", "sudo", """{"session_id":"s1","command":"ls"}"""))
            runCurrent()
            launch {
                client.sessionResume(SessionResumeParams(sessionId = "s1", source = "karga"), onAnswer = {})
            }
            runCurrent()
            transport.frame(
                TestFrames.respondTo(
                    transport.sent.first { it.contains("session.resume") },
                    """{"session_id":"s1","stored_session_id":"s1","message_count":0,"messages":[],"running":false,""" +
                        """"open_requests":[{"id":"srq-sudo000001","method":"sudo","params":{"session_id":"s1","command":"apt update"}},{"id":5,"method":"sudo"}]}""",
                ),
            )
            runCurrent()

            assertEquals(TransportStatus.Online("e1"), client.status.value)
            assertTrue("the entry that can be read is kept", prompts.any { it is AgentPrompt.Sudo && it.srqId == "srq-sudo000001" })
            assertTrue(
                "a list an entry of which cannot be read is not whole, so nothing known is withdrawn",
                prompts.none { it is AgentPrompt.Cancelled },
            )
            assertTrue("the request known before is still open", client.openPrompts().any { it.srqId == "srq-known00001" })
        } finally {
            collectors.forEach { it.cancel() }; client.stop(); runCurrent()
        }
    }
}
