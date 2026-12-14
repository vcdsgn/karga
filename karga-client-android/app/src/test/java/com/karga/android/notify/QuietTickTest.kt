package com.karga.android.notify

import com.karga.android.contract.generated.SessionListRow
import com.karga.android.net.CronChannelPolicy
import com.karga.android.net.CronWatchRow
import com.karga.android.net.FetchTtl
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PF3-2 (docs/briefs/PF3-2-quiet-tick.md) — the quiet-tick decisions, pure:
 * which wake classes may take the quiet path, when a clean tick re-pays the
 * stt-config fetch, and how the digest's shared `session.list` yields the
 * cron row. The wire half (held kick / stand-down) lives in
 * [com.karga.android.net.CronChannelQuietTickTest]; the runtime wiring is
 * source-pinned below (house pattern: BackgroundDeliveryTest).
 */
class QuietTickTest {

    // ── wake-class eligibility ──────────────────────────────────────────

    @Test
    fun `only fallback-class wakes are quiet-eligible - a doorbell always pays the full path`() {
        assertTrue(QuietTickPolicy.eligible(WakeTrigger.FALLBACK))
        assertTrue(QuietTickPolicy.eligible(WakeTrigger.SERVICE_RESTART))
        assertFalse("the doorbell promised content - full path", QuietTickPolicy.eligible(WakeTrigger.DOORBELL))
    }

    @Test
    fun `foreground is not a wake class at all - the machine ignores foreground wakes`() {
        // FOREGROUND never reaches onPushWake's quiet lane: the wake machine
        // answers Ignored for a wake while foregrounded (PushWakeMachineTest
        // pins the matrix); its connects are plain applyConfig paths.
        val m = PushWakeMachine()
        assertTrue(m.onWake(WakeTrigger.FALLBACK, foreground = true) is WakeOutcome.Ignored)
    }

    // ── stt-config settle ───────────────────────────────────────────────

    @Test
    fun `two consecutive clean ticks inside the window skip stt - a tick past expiry re-fetches`() {
        var clock = 0L
        val ttl = FetchTtl(ttlMs = QuietTickPolicy.STT_QUIET_TTL_MS, now = { clock })

        // tick 1 (clean, fresh connect): the fetch runs and closes the window
        assertTrue(QuietTickPolicy.sttSettleFetchDue(quietOnlineSeen = true, foundSomething = false, ttl = ttl))
        ttl.markFetched()

        // tick 2 (+16 min, the shortest observed Doze-batched gap): served from the window
        clock += 16 * 60_000L
        assertFalse("clean tick within the window skips stt-config", QuietTickPolicy.sttSettleFetchDue(true, false, ttl))

        // still quiet at the longest observed gap (+78 min from the fetch)
        clock = 78 * 60_000L
        assertFalse(QuietTickPolicy.sttSettleFetchDue(true, false, ttl))

        // past the window: re-fetch (config expiry)
        clock = QuietTickPolicy.STT_QUIET_TTL_MS
        assertTrue("a tick after config expiry re-fetches", QuietTickPolicy.sttSettleFetchDue(true, false, ttl))
    }

    @Test
    fun `a quiet wake that found something pays the stt fetch regardless of the window`() {
        var clock = 0L
        val ttl = FetchTtl(ttlMs = QuietTickPolicy.STT_QUIET_TTL_MS, now = { clock })
        ttl.markFetched() // a fetch just happened — the window is wide open
        assertTrue(QuietTickPolicy.sttSettleFetchDue(quietOnlineSeen = true, foundSomething = true, ttl = ttl))
    }

    @Test
    fun `a wake over an already-held client never settles stt - no Online transition means no fetch, today's shape`() {
        val ttl = FetchTtl(ttlMs = 0L) // expired — would fetch if it could
        assertFalse(QuietTickPolicy.sttSettleFetchDue(quietOnlineSeen = false, foundSomething = true, ttl = ttl))
        assertFalse(QuietTickPolicy.sttSettleFetchDue(quietOnlineSeen = false, foundSomething = false, ttl = ttl))
    }

    @Test
    fun `the quiet TTL covers the observed Doze-batched tick gaps - 16 to 78 minutes`() {
        // journal 28 Oct (PF3 audit, conns 209-214): gaps 16/25/60/78 min. The
        // window must exceed them all or every clean tick re-pays stt-config
        // and the fix saves nothing; 90 min leaves margin for Doze drift.
        assertEquals(90 * 60_000L, QuietTickPolicy.STT_QUIET_TTL_MS)
    }

    // ── the shared listing's cron row ───────────────────────────────────

    @Test
    fun `cronRowOf picks the exact Bot Chat row out of the digest's shared listing`() {
        val rows = listOf(
            SessionListRow(id = "s-regular", title = "Build chat", messageCount = 4, source = "karga"),
            SessionListRow(id = "20260901_101808_4a41bd", title = "Bot Chat", messageCount = 42, source = "karga"),
        )
        val row = CronChannelPolicy.cronRowOf(rows)
        assertNotNull(row)
        assertEquals("20260901_101808_4a41bd", row!!.id)
        assertEquals("Bot Chat", row.title)
        assertEquals(42L, row.messageCount)
        assertNull("bulk rows carry no live count — the field rides only the title lookup", row.liveMessageCount)
        assertNull(row.resolvedId)
    }

    @Test
    fun `cronRowOf is null when the listing has no exact Bot Chat row`() {
        assertNull(CronChannelPolicy.cronRowOf(emptyList()))
        assertNull(
            "a lookalike title is not the registry identity",
            CronChannelPolicy.cronRowOf(listOf(SessionListRow(id = "s1", title = "Bot Chatting", messageCount = 3))),
        )
    }

    // ── runtime wiring pins (house pattern: BackgroundDeliveryTest) ─────

    private fun src(path: String): String {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, "app/src/main/java/com/karga/android/$path").takeIf { it.exists() }?.let { return it.readText() }
            File(dir, "src/main/java/com/karga/android/$path").takeIf { it.exists() }?.let { return it.readText() }
            dir = dir.parentFile
        }
        error(path)
    }

    @Test
    fun `the runtime wires the quiet lane - shared listing, deferred stt, begin-end routing`() {
        val r = src("ClientRuntime.kt")
        // the digest's ONE listing includes hidden rows (the cron row rides it — the watch stands down on it)
        assertTrue("digest listing is shared (includeHidden)", r.contains("SessionListParams(includeHidden = true)"))
        assertTrue("digest excludes the cron row from news by title", r.contains("CRON_CHANNEL_TITLE"))
        // the quiet gate around the stt leg at Online
        assertTrue("quiet gate consulted in syncConnectRest", r.contains("quietWakeInFlight"))
        assertTrue("stt settle exists and consults the TTL", r.contains("sttQuietTtl"))
        // begin/end routing is trigger-gated, not unconditional
        assertTrue(r.contains("QuietTickPolicy.eligible(trigger)"))
        assertTrue(r.contains("cronChannel.beginQuietWake()"))
        assertTrue(r.contains("cronChannel.endQuietWake("))
        assertFalse("no wake-class string matching in the runtime", r.contains("trigger.name == \""))
    }
}
