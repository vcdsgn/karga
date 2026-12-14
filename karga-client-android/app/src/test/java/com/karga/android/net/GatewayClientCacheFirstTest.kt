package com.karga.android.net

import com.karga.android.contract.Gateway
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X1-A: what the client must expose for the session layer to decide whether the
 * cached thread is provably whole (see [CacheFirstSeed]).
 *
 * Three facts, all cheap, none of them a round trip: the seq stamped for a session
 * in this attempt ([GatewayClient.seqFor]), the seq persisted from the last one
 * ([GatewayClient.storedSeqFor]) and what the reconnect replay actually reported
 * ([GatewayClient.replayVerdict]) — the ring's own verdict on whether it could
 * cover the gap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayClientCacheFirstTest {

    private fun newClient(transport: ScriptedTransport, watermarks: WatermarkStore, scope: TestScope) =
        GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = ConnectionConfig(
                host = "test",
                port = 1,
                heartbeatIntervalMs = 0,
                readyTimeoutMs = 5_000,
                rpcTimeoutMs = 60_000,
            ),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )

    private fun goOnline(scope: TestScope, transport: ScriptedTransport, epoch: String) {
        transport.frame(TestFrames.gatewayReady(epoch))
        scope.runCurrent()
        transport.frame(
            TestFrames.respondTo(transport.sent.first { it.contains("client.capabilities") }, """{"server_requests":[]}"""),
        )
        scope.runCurrent()
    }

    @Test
    fun `a replay records the verdict the seed decision needs`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            goOnline(this, transport, "e1")

            val since = transport.sent.last { it.contains("session.events.since") }
            assertTrue("replays from the stored watermark", since.contains("\"last_seen\":5"))
            transport.frame(
                TestFrames.respondTo(
                    since,
                    TestFrames.eventsSinceResult("e1", latestSeq = 5, truncated = false),
                ),
            )
            runCurrent()

            assertEquals(ReplayVerdict(sessionId = "s1", count = 0, truncated = false, latestSeq = 5), client.replayVerdict("s1"))
            assertNull("a session nobody replayed has no verdict", client.replayVerdict("s-other"))
            assertEquals(5L, client.seqFor("s1"))
            assertEquals(5L, client.storedSeqFor("s1"))
            assertNull(client.seqFor("s-other"))
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a truncated replay is recorded as a hole`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            goOnline(this, transport, "e1")
            val since = transport.sent.last { it.contains("session.events.since") }
            transport.frame(
                TestFrames.respondTo(
                    since,
                    TestFrames.eventsSinceResult("e1", latestSeq = 900, truncated = true),
                ),
            )
            runCurrent()

            val verdict = client.replayVerdict("s1")!!
            assertTrue("the ring lost events — the seed is owed", verdict.truncated)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a fresh connect records no verdict`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            goOnline(this, transport, "e1")
            assertNull("first-ever connect: nothing was replayed", client.replayVerdict("s1"))
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `the deferred resume asks for it on the wire`() {
        val deferred = Gateway.sessionResume(
            1,
            com.karga.android.contract.generated.SessionResumeParams(
                sessionId = "st-1",
                source = "karga",
                profile = "default",
                deferHistory = true,
            ),
        )
        assertTrue(deferred.contains("\"defer_history\":true"))

        val whole = Gateway.sessionResume(
            2,
            com.karga.android.contract.generated.SessionResumeParams(
                sessionId = "st-1",
                source = "karga",
                profile = "default",
            ),
        )
        assertTrue("the default call is unchanged (the flag keeps its default)", !whole.contains("defer_history"))
        assertTrue("inline_images keeps its default too", !whole.contains("inline_images"))
    }
}
