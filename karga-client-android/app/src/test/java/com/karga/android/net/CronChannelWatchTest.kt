package com.karga.android.net

import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.SessionListRow
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.domain.MessageRole
import kotlinx.serialization.json.Json
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2/E3 — the stored-transcript watch: the cron channel notices CLI-fallback
 * deliveries that land in `state.db` without a live event (the PM finding),
 * and E3 closes the two misses: the FIRST delivery after absence (never a
 * silent baseline) and HALF-WRITTEN deliveries (append in order while the
 * turn runs, notify ONCE when it settles — never on a blank reply, never an
 * orphan reply, never two pings for one turn).
 *
 * Settle rule (the title-lookup row offers no end marker — only
 * `live_message_count`, methods_session.py:118): the trailing turn counts as
 * finished when the last fresh row is an assistant row WITH text and the
 * display count did not change since the previous poll.
 *
 * Baseline errors (E3): a runtime the server no longer holds, or one this socket is not
 * attached to (4001 `not_found`, `stale_generation`: BL-07's classifier), rebinds and
 * retries once; any other failure leaves the mark UNSET (never a null anchor born from a
 * swallowed error). Wire shapes live in [CronWatchWireTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CronChannelWatchTest {

    // ── fakes ───────────────────────────────────────────────────────────

    /**
     * A gateway whose registry row and transcripts the test mutates between
     * polls. Transcripts are keyed by STORED session id (the DB's shape);
     * every resume mints a FRESH runtime id, and older runtimes can be
     * reaped ([reapedRuntimes]) so `session.history` refuses them with 4001
     * `not_found`, the reason Hermes 1.0 answers for a session it no longer
     * holds (`gateway/session_authority.py`, `authorize`).
     */
    private class FakeWatchGateway(
        var watchRow: CronWatchRow? = null,
        var bindRows: List<SessionListRow> = emptyList(),
        /** The DB: transcripts keyed by STORED session id, rows carrying global row ids. */
        val transcripts: MutableMap<String, List<TranscriptMessage>> = mutableMapOf(),
        /** Runtimes listed here are dead: `session.history` answers 4001 `not_found`. */
        val reapedRuntimes: MutableSet<String> = mutableSetOf(),
        /** Runtimes listed here run under another generation: `session.history` answers 4001 `stale_generation`. */
        val staleRuntimes: MutableSet<String> = mutableSetOf(),
        /** When set, every `session.history` throws this (test clears it). */
        var historyFailure: RpcException? = null,
    ) : CronGateway {
        val resumes = mutableListOf<String>()
        val runtimes = mutableMapOf<String, String>() // runtime id -> stored id
        var historyReads = 0
            private set

        override suspend fun listByTitle(title: String): List<SessionListRow> = bindRows

        override suspend fun resumeStored(storedSessionId: String, profile: String): CronBind {
            resumes += storedSessionId
            val n = resumes.count { it == storedSessionId }
            val runtime = "rt-$storedSessionId" + if (n > 1) "#$n" else ""
            runtimes[runtime] = storedSessionId
            return CronBind(runtime, storedSessionId, transcripts[storedSessionId].orEmpty())
        }

        override suspend fun createTitled(title: String, profile: String): CronBind = error("no minting in watch tests")

        override suspend fun titleWatchRow(): CronWatchRow? = watchRow

        override suspend fun historyFor(runtimeSessionId: String): CronHistoryResult {
            historyReads++
            historyFailure?.let { throw it }
            val stored = runtimes[runtimeSessionId]
            if (stored == null || runtimeSessionId in reapedRuntimes) {
                throw RpcException(4001, "not_found", Json.parseToJsonElement("""{"reason":"not_found"}"""))
            }
            if (runtimeSessionId in staleRuntimes) {
                throw RpcException(4001, "stale_generation", Json.parseToJsonElement("""{"reason":"stale_generation","execution_generation":2}"""))
            }
            val rows = transcripts[stored].orEmpty()
            return CronHistoryResult(count = rows.size.toLong(), messages = rows)
        }
    }

    private class RecordingPoster : (CronDeliveryNotice) -> Unit {
        val posted = mutableListOf<CronDeliveryNotice>()
        override fun invoke(notice: CronDeliveryNotice) {
            posted += notice
        }
    }

    /** Everything one watch test needs, wired the way production wires it. */
    private class Harness(
        val controller: CronChannelController,
        val gateway: FakeWatchGateway,
        val poster: RecordingPoster,
        val history: InMemoryChatHistoryStore,
    )

    // ── row/transcript builders ─────────────────────────────────────────

    private fun watchRow(tip: String, count: Long) = CronWatchRow(
        id = "20260901_101808_4a41bd",
        resolvedId = tip,
        title = CRON_CHANNEL_TITLE,
        messageCount = count,
        liveMessageCount = count, // `_session_list_by_title` passes db= → the live count rides
    )

    private fun bindRow(tip: String, count: Long) = SessionListRow(
        id = "20260901_101808_4a41bd",
        title = CRON_CHANNEL_TITLE,
        preview = "",
        messageCount = count,
        resolvedId = tip,
        source = "desktop",
        startedAt = 0.0,
    )

    /** The cron-delivery user row Hermes writes (`[Cronjob "<name>" output — …]`). */
    private fun userRow(rowId: Long, job: String) = TranscriptMessage(
        role = "user",
        rowId = rowId,
        text = "[Cronjob \"$job\" output — scheduled job, not the user. Review it, act on anything that needs action, and summarize for the chat.]",
    )

    /** A tool row the projection emits between the user row and the reply (no `text`). */
    private fun toolRow(rowId: Long, name: String = "shell") =
        TranscriptMessage(role = "tool", rowId = rowId, name = name, context = "ran $name")

    private fun replyRow(rowId: Long, reply: String) =
        TranscriptMessage(role = "assistant", rowId = rowId, text = reply)

    /** The rows one COMPLETE cron delivery writes: the user row, then the agent's reply. */
    private fun cronTurn(userRowId: Long, replyRowId: Long, job: String, reply: String) = listOf(
        userRow(userRowId, job),
        replyRow(replyRowId, reply),
    )

    private fun harness(
        scope: TestScope,
        transcript: List<TranscriptMessage>,
        foreground: Boolean = false,
        tip: String = "20261002_090000_tip",
    ): Harness {
        val count = transcript.size.toLong()
        val gw = FakeWatchGateway(
            watchRow = watchRow(tip, count),
            bindRows = listOf(bindRow(tip, count)),
            transcripts = mutableMapOf(tip to transcript),
        )
        val poster = RecordingPoster()
        val history = InMemoryChatHistoryStore()
        val controller = CronChannelController(
            scope = scope.backgroundScope,
            gateway = { gw },
            history = history,
            profile = { "default" },
            poster = poster,
            appInForeground = { foreground },
            now = { scope.testScheduler.currentTime },
        )
        return Harness(controller, gw, poster, history)
    }

    /** Bound + baselined channel over [transcript] (its last row is a complete reply). */
    private suspend fun TestScope.baselined(
        transcript: List<TranscriptMessage>,
        foreground: Boolean = false,
    ): Harness = harness(this, transcript, foreground).also {
        it.controller.ensureBoundForTest()
        it.controller.watchPollOnceForTest() // baseline: silent
        runCurrent()
    }

    /** The delivery lands in the DB and the registry count follows (one display row per row). */
    private fun FakeWatchGateway.land(tip: String, rows: List<TranscriptMessage>) {
        transcripts[tip] = transcripts[tip].orEmpty() + rows
        watchRow = watchRow(tip, transcripts[tip]!!.size.toLong())
    }

    // ── the pinned interval ─────────────────────────────────────────────

    @Test
    fun `every wake kicks the watch - no periodic timer carries it`() = runTest {
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        val kicks = mutableListOf<Unit>()
        val collector = launch { h.controller.watchKickForTest().collect { kicks += it } }
        runCurrent()

        h.controller.onWake() // N14 (R4c §5): the doorbell / the fallback tick
        runCurrent() // the kick channel buffers one — drain before the next
        h.controller.onAppForegrounded()
        runCurrent()

        assertEquals("wake and foreground each kick exactly once", 2, kicks.size)
        collector.cancel()
    }

    // ── N14: kick-driven (the 30 s timer is gone — R4c §1 row 2) ───────

    // ── E3 (a): absent → row appears with count 0 → grows over several polls ──

    @Test
    fun `absent then a row that appears empty and grows settles into ONE notification with the final reply`() = runTest {
        val oldTip = "20261002_090000_tip"
        val newTip = "20261003_172531_191486" // the CLI fallback's --create-if-missing row
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))

        // the row is deleted upstream (probe cleanup): the watch records ABSENCE, not silence
        h.gateway.watchRow = null
        h.controller.watchPollOnceForTest()
        runCurrent()
        val absentMark = h.controller.watchMarkForTest()
        assertNotNull("absence is a recorded mark, not an early return", absentMark)
        assertTrue(absentMark!!.absent)

        // the row reappears EMPTY (count 0): nothing to show yet, but it is now tracked
        h.gateway.bindRows = listOf(bindRow(newTip, 0))
        h.gateway.transcripts[newTip] = emptyList()
        h.gateway.watchRow = watchRow(newTip, 0)
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("empty emergence never notifies", h.poster.posted.isEmpty())

        // the turn writes its rows over several polls: user row → tool rows → reply
        h.gateway.land(newTip, listOf(userRow(50L, "vx-cron-probe")))
        h.controller.watchPollOnceForTest()
        runCurrent()
        h.gateway.land(newTip, listOf(toolRow(51L), toolRow(52L)))
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("a half-written turn never notifies", h.poster.posted.isEmpty())

        h.gateway.land(newTip, listOf(replyRow(53L, "Probe complete: 3 findings, 1 needs review.")))
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("the poll that saw the reply is not the settle poll (count just moved)", h.poster.posted.isEmpty())

        // the display count goes quiet → the turn is settled → ONE notification
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals("cron:$newTip:row50", h.poster.posted[0].key)
        // the notice carries neither the job's name nor its result; the banner has both
        assertEquals("vx-cron-probe", h.controller.banner.value?.label)
        assertEquals("Probe complete: 3 findings, 1 needs review.", h.controller.banner.value?.preview)
        assertEquals(1, h.controller.unread.value)

        // every row of the turn landed under the cron history key, in order, exactly once
        val rows = h.history.load(newTip)
        assertEquals(listOf("cronrow-50", "cronrow-51", "cronrow-52", "cronrow-53"), rows.map { it.id })
        assertEquals(MessageRole.USER, rows[0].role)
        assertTrue(rows[0].text.startsWith("[Cronjob \"vx-cron-probe\""))

        // and it never fires again
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(1, h.controller.unread.value)
    }

    // ── E3 (b): absent → row appears already holding user + reply ──────

    @Test
    fun `absent then a row appearing with the COMPLETE turn notifies once after the settle poll`() = runTest {
        val oldTip = "20261002_090000_tip"
        val newTip = "20261003_172531_191486"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))

        h.gateway.watchRow = null
        h.controller.watchPollOnceForTest() // absence recorded

        // the row appears already holding a whole delivered turn (user + tools + reply)
        h.gateway.bindRows = listOf(bindRow(newTip, 3))
        h.gateway.transcripts[newTip] = listOf(userRow(50L, "weekly"), toolRow(51L), replyRow(52L, "Weekly digest: all quiet."))
        h.gateway.watchRow = watchRow(newTip, 3)
        h.controller.watchPollOnceForTest()
        runCurrent()
        // the count just moved 0 → 3: the turn is only PROVISIONALLY complete — wait one poll
        assertTrue(h.poster.posted.isEmpty())
        assertEquals("rows still append immediately", 3, h.history.load(newTip).size)

        h.controller.watchPollOnceForTest() // count quiet + assistant tail → settled
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(newTip, 50L), h.poster.posted[0].key)
        assertEquals("Weekly digest: all quiet.", h.controller.banner.value?.preview)
        assertEquals("weekly", h.controller.banner.value?.label)
        assertEquals(1, h.controller.unread.value)
    }

    // ── E3 (h): restart between absent and present ──────────────────────

    @Test
    fun `restart between absent and present keeps the first delivery fresh`() = runTest {
        val tip = "20261002_090000_tip"
        val history = InMemoryChatHistoryStore()
        val gw = FakeWatchGateway(
            watchRow = null, // the row is gone when the first controller looks
            bindRows = listOf(bindRow(tip, 2)),
            transcripts = mutableMapOf(tip to cronTurn(10L, 11L, "nightly-backup", "Backup ok.")),
        )
        val first = CronChannelController(
            scope = backgroundScope, gateway = { gw }, history = history, profile = { "default" },
            poster = RecordingPoster(), appInForeground = { false }, now = { testScheduler.currentTime },
        )
        first.ensureBoundForTest()
        first.watchPollOnceForTest() // absent — and PERSISTED
        runCurrent()
        assertTrue(first.watchMarkForTest()!!.absent)
        assertNotNull(history.cronWatchMark(tip))

        // app restart: a fresh controller, the SAME persisted store. The row was recreated
        // (empty) and a delivery already ran in it: user + tool + reply.
        gw.bindRows = listOf(bindRow(tip, 3))
        gw.transcripts[tip] = listOf(userRow(12L, "late-job"), toolRow(13L), replyRow(14L, "Late result: done."))
        gw.watchRow = watchRow(tip, 3)
        val poster = RecordingPoster()
        val second = CronChannelController(
            scope = backgroundScope, gateway = { gw }, history = history, profile = { "default" },
            poster = poster, appInForeground = { false }, now = { testScheduler.currentTime },
        )
        second.ensureBoundForTest()
        second.watchPollOnceForTest()
        runCurrent()
        assertTrue("hydration must not turn the delivery into baseline", poster.posted.isEmpty())
        second.watchPollOnceForTest() // settle
        runCurrent()
        assertEquals(1, poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 12L), poster.posted[0].key)
        assertEquals("Late result: done.", second.banner.value?.preview)
        assertEquals("late-job", second.banner.value?.label)
    }

    // ── baseline (the brief's test list, item 1) ────────────────────────

    @Test
    fun `the first poll sets the baseline silently`() = runTest {
        val tip = "20261002_090000_tip"
        val h = harness(this, cronTurn(10L, 11L, "nightly-backup", "Backup ok."))

        h.controller.ensureBoundForTest()
        h.controller.watchPollOnceForTest()
        runCurrent()

        // the mark is set (tip + count + the transcript's row-id anchor)…
        val mark = h.history.cronWatchMark(tip)
        assertNotNull(mark)
        assertEquals(tip, mark!!.tipId)
        assertEquals(2L, mark.count)
        assertEquals(11L, mark.rowId)
        // …and NOTHING happened: no notification, no unread, no appended rows
        assertTrue(h.poster.posted.isEmpty())
        assertEquals(0, h.controller.unread.value)
        assertNull(h.controller.banner.value)
        assertTrue(h.history.load(tip).isEmpty())
    }

    // ── E3 (e): first poll after install with 40 rows of history ───────

    @Test
    fun `forty rows of pre-existing history baseline silently at the max row id`() = runTest {
        val tip = "20261002_090000_tip"
        var rowId = 10L
        val history40 = buildList {
            repeat(20) { n ->
                addAll(cronTurn(rowId++, rowId++, "old-job-$n", "Old result $n."))
            }
        }
        val h = harness(this, history40)

        h.controller.ensureBoundForTest()
        h.controller.watchPollOnceForTest()
        runCurrent()

        assertEquals(49L, h.controller.watchMarkForTest()!!.rowId) // the max row id
        assertTrue("history never notifies", h.poster.posted.isEmpty())
        assertTrue(h.history.load(tip).isEmpty())
        assertEquals(0, h.controller.unread.value)
    }

    // ── E3: a baseline that lands MID-TURN must not orphan the reply ────

    @Test
    fun `a baseline taken mid-turn holds the anchor and later settles with the reply`() = runTest {
        val tip = "20261002_090000_tip"
        // install happened while a cron turn was running: user row + tool rows, reply not yet written
        val midTurn = cronTurn(10L, 11L, "earlier", "earlier reply") + listOf(userRow(20L, "slow-job"), toolRow(21L))
        val h = harness(this, midTurn)

        h.controller.ensureBoundForTest()
        h.controller.watchPollOnceForTest() // baseline over an unfinished trailing turn
        runCurrent()
        assertEquals(19L, h.controller.watchMarkForTest()!!.rowId) // held BEFORE the user row
        assertTrue(h.poster.posted.isEmpty())

        h.gateway.land(tip, listOf(replyRow(22L, "Slow job finally done.")))
        h.controller.watchPollOnceForTest()
        runCurrent()
        h.controller.watchPollOnceForTest() // settle
        runCurrent()
        // the in-flight turn was NOT history: exactly one notification for it, its reply in the banner, no orphan
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 20L), h.poster.posted[0].key)
        assertEquals("Slow job finally done.", h.controller.banner.value?.preview)
        assertEquals("slow-job", h.controller.banner.value?.label)
        assertEquals(22L, h.controller.watchMarkForTest()!!.rowId)
    }

    // ── E3 (c): baseline with a reaped runtime (4001) ───────────────────

    @Test
    fun `a baseline over a reaped runtime rebinds and retries once instead of swallowing`() = runTest {
        val tip = "20261002_090000_tip"
        val h = harness(this, cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        h.controller.ensureBoundForTest()

        // the server no longer holds the app's runtime: the watch's read is refused with the reason Hermes gives
        val reaped = h.controller.cronRuntimeId.value!!
        h.gateway.reapedRuntimes += reaped
        h.controller.watchPollOnceForTest()
        runCurrent()

        // the mark carries a REAL anchor (the history was read after the rebind), never null
        val mark = h.controller.watchMarkForTest()
        assertNotNull(mark)
        assertEquals(11L, mark!!.rowId)
        assertEquals(2, h.gateway.resumes.count { it == tip }) // rebind → one more resume
        assertTrue(h.poster.posted.isEmpty())

        // and growth after it behaves normally
        h.gateway.land(tip, cronTurn(12L, 13L, "next-job", "Next result."))
        h.controller.watchPollOnceForTest()
        h.controller.watchPollOnceForTest() // settle
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 12L), h.poster.posted[0].key)
        assertEquals("next-job", h.controller.banner.value?.label)
    }

    // ── E3 (d): baseline with a non-4001 failure ────────────────────────

    @Test
    fun `a non-4001 baseline failure leaves the mark unset and is retried next poll`() = runTest {
        val tip = "20261002_090000_tip"
        val h = harness(this, cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        h.controller.ensureBoundForTest()

        h.gateway.historyFailure = RpcException(5000, "db busy")
        runCatching { h.controller.watchPollOnceForTest() } // the poll fails loudly
        runCurrent()
        assertNull("a failed read must not store a mark", h.controller.watchMarkForTest())
        assertNull("and must not persist one either", h.history.cronWatchMark(tip))

        h.gateway.historyFailure = null
        h.controller.watchPollOnceForTest() // retried: a real baseline with a real anchor
        runCurrent()
        assertEquals(11L, h.controller.watchMarkForTest()!!.rowId)
        assertTrue(h.poster.posted.isEmpty())
    }

    // ── BL-07: what a refusal of the read means ─────────────────────────

    /** Only Hermes' word for "this socket is not attached to the chat" rebinds, as "the chat is not there" does. */
    @Test
    fun `a read refused because the socket is not attached to the chat rebinds and retries once`() = runTest {
        val tip = "20261002_090000_tip"
        val h = harness(this, cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        h.controller.ensureBoundForTest()
        val before = h.gateway.resumes.size

        h.gateway.staleRuntimes += h.controller.cronRuntimeId.value!!
        h.controller.watchPollOnceForTest()
        runCurrent()

        assertEquals("rebound once, onto a runtime of this generation", before + 1, h.gateway.resumes.count { it == tip })
        assertEquals("the mark carries the real anchor", 11L, h.controller.watchMarkForTest()!!.rowId)
        assertTrue(h.poster.posted.isEmpty())
    }

    /** A server that cannot answer now is neither gone nor unattached: the poll fails, and nothing is bound again. */
    @Test
    fun `a read refused because the server is draining is not a rebind`() = runTest {
        val tip = "20261002_090000_tip"
        val h = harness(this, cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        h.controller.ensureBoundForTest()
        val before = h.gateway.resumes.size

        h.gateway.historyFailure = RpcException(4001, "runtime_draining", Json.parseToJsonElement("""{"reason":"runtime_draining"}"""))
        val poll = runCatching { h.controller.watchPollOnceForTest() }
        runCurrent()

        assertTrue("the poll fails loudly", poll.isFailure)
        assertEquals("the runtime is bound as it was", before, h.gateway.resumes.size)
        assertNull("a failed read must not store a mark", h.controller.watchMarkForTest())

        // the same for a refusal that is nobody's to retry
        h.gateway.historyFailure = RpcException(4001, "not in memory (detached/reaped runtime)")
        assertTrue(runCatching { h.controller.watchPollOnceForTest() }.isFailure)
        assertEquals(before, h.gateway.resumes.size)
        assertNull(h.controller.watchMarkForTest())
    }

    // ── growth + settle (E3 point 4) ────────────────────────────────────

    @Test
    fun `growth appends the delivered turn and notifies once when it settles`() = runTest {
        val tip = "20261002_090000_tip"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))

        // the CLI fallback lands two rows: the delivered turn + the reply
        h.gateway.land(tip, cronTurn(12L, 13L, "morning-digest", "Digest: 3 items need review today."))
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("count just moved: not the settle poll", h.poster.posted.isEmpty())

        h.controller.watchPollOnceForTest() // quiet count + assistant tail → settled
        runCurrent()

        // appended under the cron channel's history key: the user row AND the reply
        val rows = h.history.load(tip)
        assertEquals(listOf("cronrow-12", "cronrow-13"), rows.map { it.id })
        assertEquals(MessageRole.USER, rows[0].role)
        assertTrue(rows[0].text.startsWith("[Cronjob \"morning-digest\""))
        assertEquals("Digest: 3 items need review today.", rows[1].text)
        // ONE notification for the batch, keyed by the delivered row; the job's name is in the banner, not the notice
        assertEquals(1, h.poster.posted.size)
        assertEquals("cron:$tip:row12", h.poster.posted[0].key)
        assertEquals("morning-digest", h.controller.banner.value?.label)
        assertEquals(1, h.controller.unread.value)
        assertEquals("morning-digest", h.controller.lastDelivery.value?.label)
        // the mark advanced: a re-poll of the same transcript notifies nothing
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(1, h.controller.unread.value)
    }

    // ── E3 (g): user row seen alone, reply two polls later ──────────────

    @Test
    fun `user row alone then the reply two polls later - exactly one notification with the reply`() = runTest {
        val tip = "20261002_090000_tip"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))

        h.gateway.land(tip, listOf(userRow(12L, "solo-job")))
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("a lone user row never notifies", h.poster.posted.isEmpty())
        assertEquals(listOf("cronrow-12"), h.history.load(tip).map { it.id }) // …but it appends

        h.gateway.land(tip, listOf(replyRow(13L, "Solo result: finished.")))
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("the reply's own poll is not the settle poll", h.poster.posted.isEmpty())
        assertEquals(listOf("cronrow-12", "cronrow-13"), h.history.load(tip).map { it.id })

        h.controller.watchPollOnceForTest() // count quiet + assistant tail
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 12L), h.poster.posted[0].key)
        assertEquals("Solo result: finished.", h.controller.banner.value?.preview)
        assertEquals("solo-job", h.controller.banner.value?.label)
        assertEquals(13L, h.controller.watchMarkForTest()!!.rowId)

        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals("never two notifications for one turn", 1, h.poster.posted.size)
    }

    // ── E3: null anchor must never drop rows (point 3) ──────────────────

    @Test
    fun `a mark with a null anchor and id-bearing growth never drops the rows`() = runTest {
        val tip = "20261002_090000_tip"
        // older store: the baseline transcript carried no row ids → the anchor is null
        val idless = listOf(
            TranscriptMessage(role = "user", text = "[Cronjob \"old-job\" output — scheduled job.]"),
            TranscriptMessage(role = "assistant", text = "old result"),
        )
        val h = harness(this, idless)
        h.controller.ensureBoundForTest()
        h.controller.watchPollOnceForTest() // baseline: no row ids → anchor stays null
        runCurrent()
        assertNull(h.controller.watchMarkForTest()!!.rowId)

        // the store now attaches row ids: any id-bearing row postdates the null-anchor baseline
        h.gateway.land(tip, cronTurn(90L, 91L, "new-job", "new result"))
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue(h.poster.posted.isEmpty()) // not the settle poll yet
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals("the id-bearing delivery was not absorbed as history", 1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 90L), h.poster.posted[0].key)
        assertEquals("new result", h.controller.banner.value?.preview)
        assertEquals(listOf("cronrow-90", "cronrow-91"), h.history.load(tip).map { it.id })
        assertEquals(91L, h.controller.watchMarkForTest()!!.rowId)
    }

    @Test
    fun `growth with no row ids anywhere stays silent - history can never be proven fresh`() = runTest {
        val tip = "20261002_090000_tip"
        val idless = listOf(
            TranscriptMessage(role = "user", text = "[Cronjob \"old-job\" output — scheduled job.]"),
            TranscriptMessage(role = "assistant", text = "old result"),
        )
        val h = harness(this, idless)
        h.controller.ensureBoundForTest()
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertNull(h.controller.watchMarkForTest()!!.rowId)

        // still no row ids on the new rows: fresh cannot be proven → never replay, never notify
        h.gateway.transcripts[tip] = idless + listOf(
            TranscriptMessage(role = "user", text = "[Cronjob \"new-job\" output — scheduled job.]"),
            TranscriptMessage(role = "assistant", text = "new result"),
        )
        h.gateway.watchRow = watchRow(tip, 4)
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue(h.poster.posted.isEmpty())
        assertTrue(h.history.load(tip).isEmpty())
    }

    @Test
    fun `growth while VIEWING the cron channel appends nothing and stays silent`() = runTest {
        val tip = "20261002_090000_tip"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."), foreground = true)
        h.controller.onVisibleSessionChanged(tip) // V is on the cron channel

        h.gateway.land(tip, cronTurn(12L, 13L, "late-job", "Done."))
        h.controller.watchPollOnceForTest()
        h.controller.watchPollOnceForTest() // settle
        runCurrent()

        assertTrue("the visible thread owns rendering and persistence", h.history.load(tip).isEmpty())
        assertTrue(h.poster.posted.isEmpty())
        assertEquals(0, h.controller.unread.value)
        // the mark still advanced — the delivery was SEEN on screen
        assertEquals(13L, h.controller.watchMarkForTest()!!.rowId)
    }

    // ── E3 (f): row deleted → new row, new tip (rotate + emerge) ────────

    @Test
    fun `a replaced row with a new tip rotates onto it and notifies`() = runTest {
        val oldTip = "20261002_090000_tip"
        val newTip = "20261003_120000_child"
        val oldTurn = cronTurn(10L, 11L, "nightly-backup", "Backup ok.")
        val newTurn = cronTurn(50L, 51L, "ticker", "TICK. All quiet.")
        val h = baselined(oldTurn)

        // the row was deleted and a new one created between two polls (no absent poll in between)
        h.gateway.transcripts[newTip] = newTurn
        h.gateway.watchRow = watchRow(newTip, 2)
        h.gateway.bindRows = listOf(bindRow(newTip, 2))
        h.controller.watchPollOnceForTest()
        runCurrent()

        // re-resumed through B1's lane (adopt the new tip)…
        assertTrue("the new tip was resumed", h.gateway.resumes.contains(newTip))
        assertEquals(newTip, h.controller.cronStoredId.value)
        // the rotation poll settles immediately (count unchanged, assistant tail)
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(newTip, 50L), h.poster.posted[0].key)
        assertEquals("ticker", h.controller.banner.value?.label)
        val rows = h.history.load(newTip)
        assertEquals(listOf("cronrow-50", "cronrow-51"), rows.map { it.id })
        assertTrue("the old rows never duplicate", h.history.load(oldTip).isEmpty())
        assertEquals(newTip, h.controller.watchMarkForTest()!!.tipId)
        assertEquals(51L, h.controller.watchMarkForTest()!!.rowId)
    }

    @Test
    fun `an absent poll between delete and recreate emerges on the new tip`() = runTest {
        val oldTip = "20261002_090000_tip"
        val newTip = "20261003_120000_child"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))

        h.gateway.watchRow = null // deleted: absence recorded (anchor kept)
        h.controller.watchPollOnceForTest()
        runCurrent()
        val absent = h.controller.watchMarkForTest()!!
        assertTrue(absent.absent)
        assertEquals(11L, absent.rowId)

        h.gateway.bindRows = listOf(bindRow(newTip, 2))
        h.gateway.transcripts[newTip] = cronTurn(50L, 51L, "ticker", "TICK. All quiet.")
        h.gateway.watchRow = watchRow(newTip, 2)
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("count moved 0 → 2: wait for settle", h.poster.posted.isEmpty())
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(newTip, 50L), h.poster.posted[0].key)
        assertEquals("ticker", h.controller.banner.value?.label)
        assertEquals(newTip, h.controller.cronStoredId.value)
    }

    // ── compression rotation with ancestors (unchanged E2 behavior) ─────

    @Test
    fun `tip rotation re-resumes the new tip and appends without duplicates`() = runTest {
        val oldTip = "20261002_090000_tip"
        val newTip = "20261003_120000_child"
        val oldTurn = cronTurn(10L, 11L, "nightly-backup", "Backup ok.")
        val newTurn = cronTurn(50L, 51L, "ticker", "TICK. All quiet.")
        val h = baselined(oldTurn)

        // compression moved the lineage onto a child; a delivery landed after the rotation
        h.gateway.transcripts[newTip] = oldTurn + newTurn // session.history includes ancestors
        h.gateway.watchRow = watchRow(newTip, 2)
        h.gateway.bindRows = listOf(bindRow(newTip, 2))
        h.controller.watchPollOnceForTest()
        runCurrent()

        // re-resumed through B1's lane (adopt the new tip)…
        assertTrue("the new tip was resumed", h.gateway.resumes.contains(newTip))
        assertEquals(newTip, h.controller.cronStoredId.value)
        // …only the NEW rows landed under the new tip's history key, once each
        val rows = h.history.load(newTip)
        assertEquals(listOf("cronrow-50", "cronrow-51"), rows.map { it.id })
        assertTrue("the old rows never duplicate", h.history.load(oldTip).isEmpty())
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(newTip, 50L), h.poster.posted[0].key)
        assertEquals("ticker", h.controller.banner.value?.label)
        // the mark moved to the new tip
        assertEquals(newTip, h.controller.watchMarkForTest()!!.tipId)
        assertEquals(51L, h.controller.watchMarkForTest()!!.rowId)
    }

    // ── live-path dedupe (item 4) ───────────────────────────────────────

    @Test
    fun `a live event plus the watch for the same delivery notify once`() = runTest {
        val tip = "20261002_090000_tip"
        val reply = "Backup finished OK."
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "old reply"))

        // the LIVE path delivers the reply (a lease existed this time)
        h.controller.onDeliveryText(reply, seq = 9)
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(listOf("cron-9"), h.history.load(tip).map { it.id })

        // later the watch reads the same delivery from the stored transcript
        h.gateway.land(tip, cronTurn(12L, 13L, "nightly-backup", reply))
        h.controller.watchPollOnceForTest()
        runCurrent()
        h.controller.watchPollOnceForTest() // settle
        runCurrent()

        // ONE notification total; the reply row is not stored twice
        assertEquals(1, h.poster.posted.size)
        assertEquals(1, h.controller.unread.value)
        val ids = h.history.load(tip).map { it.id }
        assertEquals(listOf("cron-9", "cronrow-12"), ids) // the user row lands; the reply does not duplicate
    }

    // ── backlog (item 5) ────────────────────────────────────────────────

    @Test
    fun `backlog after a long offline period is one notification, not one per job`() = runTest {
        val tip = "20261002_090000_tip"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "old"))

        var rowId = 20L
        repeat(3) { n ->
            h.gateway.land(tip, cronTurn(rowId++, rowId++, "job-$n", "Result $n"))
        }
        h.controller.watchPollOnceForTest()
        runCurrent()
        // the trailing turn is withheld until settle; the two completed turns notify as one batch
        assertEquals(1, h.poster.posted.size)
        assertTrue("the batch posts under its own key", h.poster.posted[0].key.startsWith("cronwatch:$tip:"))
        assertEquals("the banner carries the newest completed job, not the trailing one", "job-1", h.controller.banner.value?.label)
        assertEquals("Result 1", h.controller.banner.value?.preview)
        assertEquals(2, h.controller.unread.value)
        assertEquals(6, h.history.load(tip).size)

        // the trailing turn settles on the next quiet poll: its OWN single-delivery notification
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals(2, h.poster.posted.size)
        assertEquals("job-2", h.controller.banner.value?.label)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 24L), h.poster.posted[1].key)
        assertEquals(3, h.controller.unread.value)

        // and nothing more fires
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertEquals(2, h.poster.posted.size)
    }

    // ── backoff + offline pause (item 6) ────────────────────────────────

    @Test
    fun `a failed poll waits for the next kick - no backoff, nothing lost`() = runTest {
        val tip = "20260930_230000_tip"
        val h = harness(this, cronTurn(10L, 11L, "nightly-backup", "Backup ok."), tip = tip).also {
            it.controller.ensureBoundForTest()
            it.controller.watchPollOnceForTest() // baseline: silent
            runCurrent()
        }

        // the row grows while the server hiccups
        h.gateway.land(tip, listOf(userRow(50L, "vx-cron-probe"), replyRow(51L, "done")))
        h.gateway.historyFailure = RpcException(-32000, "db locked")
        val first = runCatching { h.controller.watchPollOnceForTest() }
        assertTrue("the poll fails", first.isFailure)
        val readsAfterFirstFailure = h.gateway.historyReads

        // N14: no error counter, no doubling — the very next attempt is immediate
        val second = runCatching { h.controller.watchPollOnceForTest() }
        assertTrue(second.isFailure)
        assertEquals(readsAfterFirstFailure + 1, h.gateway.historyReads)

        // and the server transcript stays the buffer: once the failure clears,
        // the growth poll re-reads, the settle poll notifies — nothing lost
        h.gateway.historyFailure = null
        h.controller.watchPollOnceForTest()
        runCurrent()
        h.controller.watchPollOnceForTest()
        runCurrent()
        assertTrue("re-read happens with no backoff wait", h.gateway.historyReads > readsAfterFirstFailure)
        assertEquals("nothing lost — the growth delivers exactly once", 1, h.poster.posted.size)
    }

    @Test
    fun `the watch pauses while the transport is not online`() {
        assertTrue(shouldPollWatch(TransportStatus.Online("epoch-1")))
        assertFalse(shouldPollWatch(TransportStatus.Idle))
        assertFalse(shouldPollWatch(TransportStatus.Connecting))
        assertFalse(shouldPollWatch(TransportStatus.WaitingToRetry(1, 1000, "offline")))
    }

    // ── pure policy pins ────────────────────────────────────────────────

    @Test
    fun `watchPlan - first look at an existing row baselines, a row after absence emerges`() {
        val present = CronWatchMark("tip-a", 4, rowId = 40L)
        assertTrue(CronChannelPolicy.watchPlan(null, present) is CronChannelPolicy.WatchPlan.Baseline)
        val absent = CronWatchMark("", 0, rowId = 40L, absent = true)
        assertTrue(CronChannelPolicy.watchPlan(absent, present) is CronChannelPolicy.WatchPlan.Emerged)
        // any tip, any count: after absence the row is new (absence is handled before the plan in production)
        assertTrue(CronChannelPolicy.watchPlan(absent, CronWatchMark("tip-z", 99)) is CronChannelPolicy.WatchPlan.Emerged)
    }

    @Test
    fun `watchPlan - a pending turn re-checks even without growth`() {
        val pending = CronWatchMark("tip-a", 4, rowId = 40L, pendingUserRowId = 41L)
        val sameCount = CronWatchMark("tip-a", 4, rowId = 40L)
        assertTrue(CronChannelPolicy.watchPlan(pending, sameCount) is CronChannelPolicy.WatchPlan.Growth)
        val grew = CronWatchMark("tip-a", 5, rowId = 40L)
        assertTrue(CronChannelPolicy.watchPlan(pending, grew) is CronChannelPolicy.WatchPlan.Growth)
        // nothing pending, nothing new: quiet
        assertTrue(CronChannelPolicy.watchPlan(sameCount, sameCount) is CronChannelPolicy.WatchPlan.Quiet)
        // a pending turn whose tip rotated rotates first (the anchor survives rotation)
        val moved = CronWatchMark("tip-b", 4, rowId = 40L)
        assertTrue(CronChannelPolicy.watchPlan(pending, moved) is CronChannelPolicy.WatchPlan.Rotate)
    }

    @Test
    fun `freshWatchRows with no anchor takes every id-bearing row and never an idless one`() {
        val rows = listOf(
            TranscriptMessage(role = "user", text = "old"),
            userRow(1L, "a"),
            TranscriptMessage(role = "assistant", text = "no id"),
            replyRow(2L, "r"),
        )
        val fresh = CronChannelPolicy.freshWatchRows(CronWatchMark("", 0), rows)
        assertEquals(listOf(1L, 2L), fresh.mapNotNull { it.rowId })
        // with an anchor: strictly past it, rows without ids never count
        val anchored = CronChannelPolicy.freshWatchRows(CronWatchMark("t", 1, rowId = 1L), rows)
        assertEquals(listOf(2L), anchored.mapNotNull { it.rowId })
    }

    @Test
    fun `turnSettled requires an assistant tail AND an unchanged display count`() {
        val tail = listOf(userRow(1L, "a"), replyRow(2L, "done"))
        assertTrue(CronChannelPolicy.turnSettled(tail, previousCount = 3, observedCount = 3))
        assertFalse("count just moved", CronChannelPolicy.turnSettled(tail, previousCount = 2, observedCount = 3))
        assertFalse("tool tail: the turn is still running", CronChannelPolicy.turnSettled(listOf(userRow(1L, "a"), toolRow(2L)), 3, 3))
        assertFalse("user tail: no reply yet", CronChannelPolicy.turnSettled(listOf(userRow(1L, "a")), 3, 3))
        assertFalse("blank assistant tail is not a reply", CronChannelPolicy.turnSettled(listOf(userRow(1L, "a"), replyRow(2L, "  ")), 3, 3))
        assertFalse("nothing fresh", CronChannelPolicy.turnSettled(emptyList(), 3, 3))
    }

    @Test
    fun `notifiableDeliveries withholds the trailing turn until settled and never notifies a blank reply`() {
        val a = CronChannelPolicy.deliveriesFrom(cronTurn(1L, 2L, "a", "A result."))[0]
        val b = CronChannelPolicy.deliveriesFrom(cronTurn(3L, 4L, "b", "B result."))[0]
        val blank = CronChannelPolicy.deliveriesFrom(listOf(userRow(5L, "c")))[0]
        assertEquals(listOf(a, b), CronChannelPolicy.notifiableDeliveries(listOf(a, b), settled = true))
        assertEquals("unsettled: the trailing turn waits", listOf(a), CronChannelPolicy.notifiableDeliveries(listOf(a, b), settled = false))
        assertEquals("blank replies never notify", listOf(a), CronChannelPolicy.notifiableDeliveries(listOf(a, blank), settled = true))
        assertTrue(CronChannelPolicy.notifiableDeliveries(listOf(blank), settled = true).isEmpty())
    }

    @Test
    fun `watchMarkOf falls back to message_count when the live count is absent`() {
        assertEquals(
            CronWatchMark("tip-a", 7),
            CronChannelPolicy.watchMarkOf(CronWatchRow(id = "tip-a", title = CRON_CHANNEL_TITLE, messageCount = 7)),
        )
        assertEquals(
            CronWatchMark("tip-b", 9),
            CronChannelPolicy.watchMarkOf(
                CronWatchRow(id = "row", resolvedId = "tip-b", messageCount = 100, liveMessageCount = 9),
            ),
        )
    }

    @Test
    fun `the delivery identity is stable and whitespace-insensitive`() {
        assertEquals(
            CronChannelPolicy.deliveryIdentity("Backup\nfinished   OK."),
            CronChannelPolicy.deliveryIdentity("Backup finished OK."),
        )
        assertTrue(
            CronChannelPolicy.deliveryIdentity("Backup finished OK.") !=
                CronChannelPolicy.deliveryIdentity("Backup failed."),
        )
    }

    @Test
    fun `an empty watch batch never posts`() {
        val route = CronChannelPolicy.routeWatchBatch(
            viewingCronChannel = false,
            appInForeground = false,
            deliveries = emptyList(),
            storedId = "tip",
            mark = CronWatchMark("tip", 4),
        )
        assertTrue(route is CronChannelPolicy.WatchRouting.AppendOnly)
    }

    // ── 2026-12-10: a wake that lands while the turn runs, or just after its reply ────────────────

    @Test
    fun `a poll that finds the turn still running looks again by itself and notifies once the reply is there`() = runTest {
        val tip = "20261002_090000_tip"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        val vouched = mutableListOf<Boolean>()
        h.controller.onTurnState = { running, _ -> vouched += running }
        h.controller.startWatchForTest()
        runCurrent()

        // the job's row lands while the turn has only started: the wake's poll holds the notification
        h.gateway.land(tip, listOf(userRow(12L, "newsletter cleaner")))
        h.controller.onWake()
        runCurrent()
        assertTrue("a turn that has only started never notifies", h.poster.posted.isEmpty())
        assertEquals("the hold is told the turn runs", listOf(true), vouched)

        // the look that follows finds nothing new: still held, still vouched for, and it looks again
        advanceTimeBy(CronChannelPolicy.SETTLE_REPOLL_MS)
        runCurrent()
        assertTrue(h.poster.posted.isEmpty())
        assertEquals(listOf(true), vouched)

        // the reply lands: the look that sees it is not the settle one; the next notifies — once
        h.gateway.land(tip, listOf(replyRow(13L, "Nothing to clean today.")))
        advanceTimeBy(CronChannelPolicy.SETTLE_REPOLL_MS)
        runCurrent()
        assertTrue("the poll that saw the reply is not the settle poll", h.poster.posted.isEmpty())
        advanceTimeBy(CronChannelPolicy.SETTLE_REPOLL_MS)
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 12L), h.poster.posted[0].key)
        assertEquals("Nothing to clean today.", h.controller.banner.value?.preview)
        assertEquals("newsletter cleaner", h.controller.banner.value?.label)
        assertEquals(listOf(true, false), vouched)
        assertEquals("no look is scheduled once the turn settled", 0, h.controller.settleRepollsForTest())

        // and nothing fires again
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, h.poster.posted.size)
    }

    @Test
    fun `a turn that outlasts the looks is left to the next kick`() = runTest {
        val tip = "20261002_090000_tip"
        val h = baselined(cronTurn(10L, 11L, "nightly-backup", "Backup ok."))
        val vouched = mutableListOf<Boolean>()
        h.controller.onTurnState = { running, _ -> vouched += running }
        h.controller.startWatchForTest()
        runCurrent()
        h.gateway.land(tip, listOf(userRow(12L, "weekly report")))
        h.controller.onWake()
        runCurrent()

        repeat(CronChannelPolicy.SETTLE_REPOLL_MAX) { advanceTimeBy(CronChannelPolicy.SETTLE_REPOLL_MS); runCurrent() }
        assertTrue("no reply row yet: nothing notifies", h.poster.posted.isEmpty())
        assertEquals("vouched for, then released to the next kick", listOf(true, false), vouched)
        val reads = h.gateway.historyReads
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("no look is scheduled beyond the bound", reads, h.gateway.historyReads)

        // the server's push at the turn's end is the next kick: the reply is read and notifies
        h.gateway.land(tip, listOf(replyRow(13L, "Weekly: all quiet.")))
        h.controller.onWake()
        runCurrent()
        advanceTimeBy(CronChannelPolicy.SETTLE_REPOLL_MS)
        runCurrent()
        assertEquals(1, h.poster.posted.size)
        assertEquals(CronChannelPolicy.watchDeliveryKey(tip, 12L), h.poster.posted[0].key)
        assertEquals("Weekly: all quiet.", h.controller.banner.value?.preview)
    }
}
