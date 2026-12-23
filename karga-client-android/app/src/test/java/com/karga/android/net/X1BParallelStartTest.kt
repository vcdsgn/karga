package com.karga.android.net

import com.karga.android.contract.generated.SessionResumeParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X1-B (HQ10-04): the pre-online half of a cold open is 3–5 s of strictly serial
 * round trips. Three of those trips do not depend on each other and must not
 * wait: `client.capabilities` answers nothing the replay needs, the per-session
 * `session.events.since` calls are independent of one another, and a
 * `session.resume` reply is correlated by id — so it cannot interleave with
 * replay the way a live event frame can (the settle gate re-orders non-response
 * frames only).
 *
 * The tests below answer nothing except what they name, so a serialized
 * implementation cannot pass them by accident.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class X1BParallelStartTest {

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

    private fun sentSince(transport: ScriptedTransport, method: String) = transport.sent.filter { it.contains("\"$method\"") }

    private fun ready(transport: ScriptedTransport, scope: TestScope, epoch: String = "e1") {
        transport.frame(TestFrames.gatewayReady(epoch))
        scope.runCurrent()
    }

    /** The capabilities call phase 2 always makes, answered with the captured shape. */
    private fun answerCapabilities(transport: ScriptedTransport, scope: TestScope) {
        val caps = transport.sent.first { it.contains("client.capabilities") }
        transport.frame(TestFrames.respondTo(caps, """{"server_requests":[]}"""))
        scope.runCurrent()
    }

    private fun answerReplay(
        transport: ScriptedTransport,
        scope: TestScope,
        frame: String,
        latestSeq: Long,
        eventsJson: String = "[]",
    ) {
        transport.frame(
            TestFrames.respondTo(frame, TestFrames.eventsSinceResult("e1", latestSeq = latestSeq, truncated = false, eventsJson = eventsJson)),
        )
        scope.runCurrent()
    }

    @Test
    fun `capabilities and the replay ride the socket together`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            ready(transport, this)

            // Nothing has been answered yet: both trips must already be on the wire.
            assertEquals(1, sentSince(transport, "client.capabilities").size)
            val since = sentSince(transport, "session.events.since")
            assertEquals("the replay does not wait for capabilities' reply: ${transport.sent}", 1, since.size)
            assertTrue("it replays from the stored watermark", since[0].contains("\"last_seen\":5"))
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `every watermarked session replays at once, not one after another`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        watermarks.setSeq("s2", 7)
        watermarks.setSeq("s3", 9)
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            ready(transport, this)

            val since = sentSince(transport, "session.events.since")
            assertEquals(
                "three sessions, three trips in flight — the serial for loop is the 1.4–3.4 s wait: ${transport.sent}",
                3,
                since.size,
            )
            assertTrue(since[0].contains("\"session_id\":\"s1\"") && since[0].contains("\"last_seen\":5"))
            assertTrue(since[1].contains("\"session_id\":\"s2\"") && since[1].contains("\"last_seen\":7"))
            assertTrue(since[2].contains("\"session_id\":\"s3\"") && since[2].contains("\"last_seen\":9"))

            // Each reply still lands on its own session: per-session watermarks and
            // verdicts are the seeds of the next open, so they must not cross.
            answerReplay(transport, this, since[0], latestSeq = 11)
            answerReplay(transport, this, since[1], latestSeq = 12)
            answerReplay(transport, this, since[2], latestSeq = 13)
            assertEquals(11L, client.seqFor("s1"))
            assertEquals(12L, client.seqFor("s2"))
            assertEquals(13L, client.seqFor("s3"))
            assertEquals(11L, client.replayVerdict("s1")?.latestSeq)
            assertEquals(13L, client.replayVerdict("s3")?.latestSeq)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `catch-up settles with the replay, while capabilities is still in flight`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            ready(transport, this)

            val catchUp = async { client.awaitCatchUp(); "settled" }
            runCurrent()
            assertFalse("catch-up must not wait for capabilities' reply", catchUp.isCompleted)

            answerReplay(transport, this, sentSince(transport, "session.events.since").single(), latestSeq = 6)
            assertEquals("the resume's own dependency is what it waits for", "settled", catchUp.await())
            // …and capabilities is still unanswered at this point: phase 2 has not settled.
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a resume goes on the wire while the settle gate is still shut`() = runTest {
        val transport = ScriptedTransport()
        val client = newClient(transport, InMemoryWatermarks(), this)
        try {
            client.start()
            runCurrent()
            ready(transport, this)

            val resume = async {
                client.sessionResume(SessionResumeParams(sessionId = "st-1", source = "karga", deferHistory = true)).result
            }
            runCurrent()
            val frames = sentSince(transport, "session.resume")
            assertEquals("the seed request does not queue behind capabilities: ${transport.sent}", 1, frames.size)
            assertTrue(frames[0].contains("\"defer_history\":true"))

            transport.frame(
                TestFrames.respondTo(
                    frames[0],
                    """{"session_id":"s-old","stored_session_id":"st-1","message_count":240,"messages":[],"info":{},"resumed":"ok","hydrating":true}""",
                ),
            )
            runCurrent()
            assertEquals("s-old", resume.await().sessionId)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a live event still waits behind the replay it must not overtake`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks, this)
        val seen = mutableListOf<String>()
        try {
            client.start()
            runCurrent()
            backgroundScope.launch { client.eventsFor("s1").collect { seen.add(it.frame.params.type) } }
            ready(transport, this)

            val since = sentSince(transport, "session.events.since").single()
            answerReplay(
                transport, this, since, latestSeq = 6,
                eventsJson = """[{"type":"message.delta","session_id":"s1","seq":6,"payload":{"text":"restored"}}]""",
            )
            // A live frame arrives while phase 2 is open-but-unsettled (capabilities
            // is still in flight): FX1-2 ordering must hold it back.
            transport.frame(TestFrames.messageDelta("s1", 7, "live"))
            runCurrent()
            assertEquals("replay-restored first, live only after the gate", listOf("message.delta"), seen)

            answerCapabilities(transport, this)
            assertEquals("the gated frame is released in order", listOf("message.delta", "message.delta"), seen)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a failed phase 2 releases whoever is waiting for catch-up`() = runTest {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        watermarks.setEpoch("e1")
        watermarks.setSeq("s1", 5)
        val client = newClient(transport, watermarks, this)
        try {
            client.start()
            runCurrent()
            ready(transport, this)
            val waiter = CompletableDeferred<String>()
            launch { client.awaitCatchUp(); waiter.complete("released") }
            runCurrent()

            transport.close(4001, "gone")
            runCurrent()
            assertEquals("no waiter may be stranded on a dead attempt", "released", waiter.await())
        } finally {
            client.stop()
            runCurrent()
        }
    }
}
