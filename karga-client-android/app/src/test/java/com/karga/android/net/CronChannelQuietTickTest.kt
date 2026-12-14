package com.karga.android.net

import com.karga.android.contract.generated.SessionListRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PF3-2 wire proof — the quiet tick's cron half, through the REAL client:
 * a quiet-eligible wake (fallback tick / service restart) holds the Online
 * kick, and when the wake's own `session.list` (the digest's) shows the Bot
 * Chat row did not grow, the watch STANDS DOWN — no title lookup of its own.
 * One shared listing per clean tick instead of two. Growth, absence, an
 * unbaselined/pending/absent watch state, or a non-quiet wake (the doorbell)
 * pay the full poll exactly as before.
 *
 * The stt-config half of the quiet tick is policy-tested in
 * [com.karga.android.notify.QuietTickTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CronChannelQuietTickTest {

    // ── harness (CronWatchWireTest's shape) ────────────────────────────

    private class RecordingPoster : (CronDeliveryNotice) -> Unit {
        val posted = mutableListOf<CronDeliveryNotice>()
        override fun invoke(notice: CronDeliveryNotice) { posted += notice }
    }

    private class QuietHarness(transport: ScriptedTransport, scope: TestScope) {
        val server = QuietServer(transport, scope)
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

    /** Plays the registry + transcript the watch polls. */
    private class QuietServer(val transport: ScriptedTransport, private val scope: TestScope) {
        private val answered = mutableSetOf<String>()
        var tip = "20261030_090000_tip"
        var count = 2L
        var transcriptJson =
            """[{"role":"user","row_id":10,"text":"[Cronjob \"quiet-job\" output — scheduled job, not the user.]"},
               {"role":"assistant","row_id":11,"text":"Baseline reply."}]"""
                .trimIndent().replace("\n", "")

        /** A CLI-fallback delivery appends a delivered turn (+2 rows, +2 count). */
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

        fun answerHistory() = answerAll("session.history") { wire ->
            TestFrames.respondTo(wire, """{"count":$count,"messages":$transcriptJson}""")
        }

        fun answerResumes() = answerAll("session.resume") { wire ->
            TestFrames.respondTo(
                wire,
                """{"session_id":"rt-9","stored_session_id":"$tip","message_count":0,"messages":[],"info":{},"resumed":"ok"}""",
            )
        }

        fun pump() {
            var progress = -1
            for (round in 0 until 8) {
                scope.runCurrent()
                answerSessionLists()
                answerResumes()
                answerHistory()
                val now = transport.sent.size + answered.size
                if (now == progress) break
                progress = now
            }
            scope.runCurrent()
        }

        fun listCount() = transport.sent.count { it.contains("\"session.list\"") }
        fun historyCount() = transport.sent.count { it.contains("\"session.history\"") }
    }

    /** One clean tick's shared row, as the digest's includeHidden listing shapes it (no live count, no tip). */
    private fun sharedRow(count: Long) = CronWatchRow(id = "20260901_101808_4a41bd", title = "Bot Chat", messageCount = count)

    private fun wired(scope: TestScope): QuietHarness {
        val transport = ScriptedTransport()
        val h = QuietHarness(transport, scope)
        h.start()
        scope.runCurrent()
        transport.frame(TestFrames.gatewayReady("pf3"))
        scope.runCurrent()
        transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
        h.server.pump()
        return h
    }

    // ── wire: the held kick and the stand-down ─────────────────────────

    @Test
    fun `the first shared reading still polls - the SECOND consecutive clean tick stands down`() = runTest {
        val h = wired(this) // the Online kick baselined the watch
        val listsAtStart = h.server.listCount()

        // tick 1: no prior shared reading — the stand-down cannot compare, full poll
        h.controller.beginQuietWake()
        assertTrue("first shared reading always pays the full poll", !h.controller.endQuietWake(sharedRow(h.server.count)))
        h.server.pump()
        assertEquals("the held Online kick was released into a title lookup", listsAtStart + 1, h.server.listCount())

        // tick 2, clean (the count did not move): the watch stands down on the shared row
        val listsAfterTick1 = h.server.listCount()
        h.controller.beginQuietWake()
        assertTrue("second consecutive clean tick stands the watch down", h.controller.endQuietWake(sharedRow(h.server.count)))
        h.server.pump()
        assertEquals("no title lookup — the digest's listing was the only session.list", listsAfterTick1, h.server.listCount())
        h.client.stop()
    }

    @Test
    fun `a quiet tick holds the Online kick - no poll fires between begin and end`() = runTest {
        val h = wired(this)
        val listsAtStart = h.server.listCount()
        h.controller.beginQuietWake()
        // the Online transition's kick is HELD while the wake's digest runs — without
        // the hold, the watch's title lookup races the digest's listing
        advanceUntilIdle()
        h.server.pump()
        assertEquals("no watch poll while the quiet wake is in flight", listsAtStart, h.server.listCount())
        h.controller.endQuietWake(null) // tidy: release the held kick
        h.server.pump()
        h.client.stop()
    }

    @Test
    fun `a grown shared row pays the full poll - history read as ever`() = runTest {
        val h = wired(this)
        h.controller.beginQuietWake()
        h.controller.endQuietWake(sharedRow(h.server.count)) // seed the shared reading
        h.server.pump()
        val lists = h.server.listCount()
        val histories = h.server.historyCount()

        h.server.cliFallbackLands("late-job", "Late result.")
        h.controller.beginQuietWake()
        assertFalse("growth refuses the stand-down", h.controller.endQuietWake(sharedRow(h.server.count)))
        h.server.pump()
        assertEquals("the title lookup ran", lists + 1, h.server.listCount())
        assertEquals("the fresh rows were read from the DB", histories + 1, h.server.historyCount())
        h.client.stop()
    }

    @Test
    fun `a missing shared row is a state change - absence pays the full poll`() = runTest {
        val h = wired(this)
        h.controller.beginQuietWake()
        h.controller.endQuietWake(sharedRow(h.server.count)) // seed
        h.server.pump()
        val lists = h.server.listCount()

        h.controller.beginQuietWake()
        assertFalse("null row (archived/gone) never stands down", h.controller.endQuietWake(null))
        h.server.pump()
        assertEquals(lists + 1, h.server.listCount())
        h.client.stop()
    }

    @Test
    fun `a non-quiet wake (the doorbell) polls on its kick exactly as today`() = runTest {
        val h = wired(this)
        h.controller.beginQuietWake()
        h.controller.endQuietWake(sharedRow(h.server.count)) // seed, so a stand-down WOULD be possible
        h.server.pump()
        val lists = h.server.listCount()

        h.controller.onWake() // the doorbell / foreground class: full path, no quiet lane
        h.server.pump()
        assertEquals("the doorbell's kick polls the title lookup", lists + 1, h.server.listCount())
        h.client.stop()
    }

    // ── pure: the stand-down guards ────────────────────────────────────

    @Test
    fun `stand-down needs a prior shared reading AND a clean settled watch state`() {
        val mark = com.karga.android.net.CronWatchMark(tipId = "tip", count = 10, rowId = 11)
        val row = sharedRow(10)
        assertTrue(CronChannelPolicy.sharedRowStandDown(10L, row, mark))
        assertFalse("no prior shared reading (count types must not mix)", CronChannelPolicy.sharedRowStandDown(null, row, mark))
        assertFalse("unbaselined watch", CronChannelPolicy.sharedRowStandDown(10L, row, null))
        assertFalse(
            "an absent watch mark is a state the full poll must heal",
            CronChannelPolicy.sharedRowStandDown(10L, row, com.karga.android.net.CronWatchMark(tipId = "", count = 0, absent = true)),
        )
        assertFalse(
            "a pending turn must settle, not stand down",
            CronChannelPolicy.sharedRowStandDown(10L, row, mark.copy(pendingUserRowId = 9)),
        )
    }

    @Test
    fun `stand-down mirrors watchPlan's Quiet - growth refuses, a rewind stands down`() {
        val mark = com.karga.android.net.CronWatchMark(tipId = "tip", count = 10, rowId = 11)
        assertFalse("count grew", CronChannelPolicy.sharedRowStandDown(10L, sharedRow(11), mark))
        assertTrue("count unchanged", CronChannelPolicy.sharedRowStandDown(10L, sharedRow(10), mark))
        assertTrue("count went backwards (a rewind is Quiet in watchPlan too)", CronChannelPolicy.sharedRowStandDown(10L, sharedRow(8), mark))
    }
}
