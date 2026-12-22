package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2 wire proof: the stored-transcript watch runs through the REAL client —
 * the exact-title `session.list` poll (with `live_message_count` in the
 * answer), `session.history` on the held runtime id for fresh rows, the
 * kick-driven cadence (N14: every wake / foreground / Online), the
 * error-then-retry, and the offline pause.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CronWatchWireTest {

    /** One wired-up watch: the scripted transport plays registry + transcript. */
    private class WatchHarness(transport: ScriptedTransport, scope: kotlinx.coroutines.test.TestScope) {
        val server = WireServer(transport, scope)
        val history = InMemoryChatHistoryStore()
        val poster = RecordingPoster()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val controller = CronChannelController(
            scope = scope.backgroundScope,
            gateway = { GatewayCronGateway(client) },
            history = history,
            profile = { "default" },
            poster = poster,
            appInForeground = { false },
            now = { scope.testScheduler.currentTime },
        )

        fun start() {
            client.start()
            controller.attach(MutableStateFlow(client))
        }
    }

    /** E3 — captures the system notifications the watch posts over the wire. */
    private class RecordingPoster : (CronDeliveryNotice) -> Unit {
        val posted = mutableListOf<CronDeliveryNotice>()
        override fun invoke(notice: CronDeliveryNotice) {
            posted += notice
        }
    }

    /** Plays the registry + transcript the watch polls; answers every request exactly once. */
    private class WireServer(val transport: ScriptedTransport, private val scope: kotlinx.coroutines.test.TestScope) {
        private val answered = mutableSetOf<String>()
        var tip = "20261002_090000_tip"
        var count = 2L
        var transcriptJson =
            """[{"role":"user","row_id":10,"text":"[Cronjob \"wire-job\" output — scheduled job, not the user.]"},
               {"role":"assistant","row_id":11,"text":"Baseline reply."}]"""
                .trimIndent().replace("\n", "")

        /** The CLI fallback appends a delivered turn + reply to the stored transcript. */
        fun cliFallbackLands(job: String, reply: String) {
            transcriptJson = transcriptJson.trimEnd(']') +
                """,{"role":"user","row_id":${count * 10},"text":"[Cronjob \"$job\" output — scheduled job, not the user.]"},
                   {"role":"assistant","row_id":${count * 10 + 1},"text":"$reply"}"""
                    .trimIndent().replace("\n", "") + "]"
            count += 2
        }

        private fun answerAll(method: String, result: (String) -> String) {
            transport.sent.filter { it.contains("\"$method\"") }.forEach { wire ->
                if (wire in answered) return@forEach
                answered += wire
                transport.frame(result(wire))
            }
        }

        fun answerSessionLists() = answerAll("session.list") { wire ->
            TestFrames.respondTo(
                wire,
                """{"sessions":[{"id":"20260901_101808_4a41bd","title":"Bot Chat","preview":"","message_count":$count,
                   "resolved_id":"$tip","live_message_count":$count,"started_at":0.0,"source":"desktop"}]}"""
                    .trimIndent().replace("\n", ""),
            )
        }

        fun answerHistory(error: Boolean = false) = answerAll("session.history") { wire ->
            if (error) {
                TestFrames.respondErrorTo(wire, 5000, "db busy")
            } else {
                TestFrames.respondTo(wire, """{"count":$count,"messages":$transcriptJson}""")
            }
        }

        fun answerResumes() = answerAll("session.resume") { wire ->
            TestFrames.respondTo(
                wire,
                """{"session_id":"rt-9","stored_session_id":"$tip","message_count":0,"messages":[],"info":{},"resumed":"ok"}""",
            )
        }

        /** Pumps wire exchanges until quiescent — the kick chain (bind → resume → kick → poll → history) spans several rounds. */
        fun pump() {
            var progress = -1
            for (round in 0 until 8) {
                scope.runCurrent()
                answerSessionLists()
                answerResumes()
                answerHistory()
                val now = transport.sent.size + answered.size // new requests OR newly answered = progress
                if (now == progress) break // quiescent
                progress = now
            }
            scope.runCurrent()
        }

        fun listCount() = transport.sent.count { it.contains("\"session.list\"") }
        fun historyCount() = transport.sent.count { it.contains("\"session.history\"") }
    }

    private fun wired(scope: kotlinx.coroutines.test.TestScope): WatchHarness {
        val transport = ScriptedTransport()
        val h = WatchHarness(transport, scope)
        h.start()
        scope.runCurrent()
        transport.frame(TestFrames.gatewayReady("e2"))
        scope.runCurrent()
        transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
        h.server.pump()
        return h
    }

    @Test
    fun `the watch polls the title lookup on connect and reads history for the baseline`() = runTest {
        val h = wired(this)
        assertEquals("20261002_090000_tip", h.controller.cronStoredId.value)

        // the poll request is the exact-title lookup (snake_case, hidden rows resolved)
        val watchList = h.server.transport.sent.last { it.contains("\"session.list\"") }
        assertTrue(watchList.contains("\"title\":\"Bot Chat\""))
        assertTrue(watchList.contains("\"include_hidden\":true"))

        // baseline: session.history on the HELD runtime session id, exactly the contract params
        val historyWire = h.server.transport.sent.last { it.contains("\"session.history\"") }
        assertTrue(historyWire.contains("\"session_id\":\"rt-9\""))
        assertEquals(1, h.server.historyCount())
        assertEquals(11L, h.controller.watchMarkForTest()!!.rowId)

        // N14: a quiet wake re-checks but does NOT re-read history
        h.controller.onWake()
        runCurrent()
        h.server.pump()
        assertEquals("quiet re-check does not re-read history", 1, h.server.historyCount())
        h.client.stop()
    }

    @Test
    fun `growth on the wire reads the fresh rows and notifies once the turn settles`() = runTest {
        val h = wired(this)
        assertEquals(1, h.server.historyCount())

        h.server.cliFallbackLands("late-job", "Late result.")
        h.controller.onWake() // N14: the doorbell / the fallback tick re-checks
        h.server.pump()

        assertEquals("growth re-read the transcript", 2, h.server.historyCount())
        // the count just moved: rows append, the notification waits for the settle poll
        assertEquals(0, h.poster.posted.size)
        assertEquals(listOf("cronrow-20", "cronrow-21"), h.history.load("20261002_090000_tip").map { it.id })

        h.controller.onWake() // display count quiet + assistant tail → settled
        h.server.pump()
        assertEquals(21L, h.controller.watchMarkForTest()!!.rowId)
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey("20261002_090000_tip", 20L), h.poster.posted[0].key)
        assertEquals("Late result.", h.controller.banner.value?.preview)
        assertEquals("late-job", h.controller.banner.value?.label)
        h.client.stop()
    }

    @Test
    fun `a foreground transition checks immediately`() = runTest {
        val h = wired(this) // the Online kick already baselined
        val listsAfterBaseline = h.server.listCount()

        runCurrent() // kick-driven: no timer, nothing fires on its own
        assertEquals(listsAfterBaseline, h.server.listCount())

        h.server.cliFallbackLands("while-away", "Landed while V was away.")
        h.controller.onAppForegrounded() // V returns → re-check NOW
        runCurrent()
        assertTrue("foreground checks immediately", h.server.listCount() > listsAfterBaseline)
        h.server.pump()
        assertEquals(2, h.server.historyCount())
        h.client.stop()
    }

    @Test
    fun `an erroring poll waits for the next kick - no backoff`() = runTest {
        val h = wired(this)
        assertEquals(1, h.server.historyCount())

        h.server.cliFallbackLands("flaky-job", "Should land but the read fails.")
        h.controller.onWake()
        runCurrent()
        h.server.answerSessionLists()
        runCurrent()
        h.server.answerHistory(error = true) // the growth read fails
        runCurrent()
        val listsAfterError = h.server.listCount()

        h.controller.onWake() // N14: the very next kick retries immediately
        runCurrent()
        h.server.answerSessionLists()
        runCurrent()
        assertTrue("no backoff — the next kick re-polls", h.server.listCount() > listsAfterError)
        h.client.stop()
    }

    @Test
    fun `the watch pauses while the transport is offline`() = runTest {
        val h = wired(this)
        val listsWhenOffline = h.server.listCount()

        h.server.transport.close(1000, "test offline")
        runCurrent()
        repeat(3) { h.controller.onWake() } // kicks while offline die at the loop gate
        advanceTimeBy(10 * 60_000L)
        runCurrent()

        assertEquals("offline: no polls, nothing burned", listsWhenOffline, h.server.listCount())
        h.client.stop()
    }
}
