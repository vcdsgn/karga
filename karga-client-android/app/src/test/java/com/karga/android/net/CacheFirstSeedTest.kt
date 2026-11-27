package com.karga.android.net

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X1-A (HQ10-02 Fix B + HQ4-14): when may an open paint from the local store and
 * skip the whole-transcript seed?
 *
 * The seed exists for one reason: to heal whatever the app missed while its socket
 * was down. The gateway's own replay ring answers that question exactly — after
 * `session.events.since {last_seen}` the server says `truncated` when the ring has
 * a hole — so the seed is only owed when that proof is missing. The proof is a
 * CHAIN, and every link has to hold:
 *
 *  - the cache actually holds a thread (rows that came from the server);
 *  - the cache carries the watermark of the snapshot that was written — the runtime
 *    sid plus the highest event seq its content reflects ([CacheWatermark]);
 *  - nothing has been stamped since (`liveSeq`) and the client's own persisted
 *    watermark matches (`storedSeq`) — so a reconnect replays from exactly where the
 *    cached content ends, never past it and never re-playing content it already has;
 *  - the ring for that sid is intact (`truncated == false`);
 *  - and after the resume: the live session we bound IS the sid the watermark was
 *    taken for. A cold-built session has an empty ring that says nothing about the
 *    gap, so its seed is owed.
 *
 * Anything weaker falls back to today's full seed — the app never trades V's
 * messages for latency.
 */
class CacheFirstSeedTest {

    private fun proof(
        rows: Int = 12,
        wm: CacheWatermark? = CacheWatermark("s-1", 41),
        live: Long? = 41,
        stored: Long? = 41,
        replay: ReplayVerdict? = ReplayVerdict("s-1", count = 0, truncated = false, latestSeq = 41),
    ) = CacheProof(cachedRows = rows, watermark = wm, liveSeq = live, storedSeq = stored, replay = replay)

    // ── the happy chain: defer the transcript ────────────────────────────

    @Test
    fun `a provably whole cache defers the transcript`() {
        assertTrue(CacheFirstSeed.canDeferTranscript(proof()))
        assertTrue(CacheFirstSeed.cacheIsWhole(proof(), resumedSessionId = "s-1", serverMessageCount = 12))
    }

    @Test
    fun `a replay that filled the gap is still a whole cache`() {
        // The replay delivered seq 42..47 into the live thread; the watermark moves
        // with it (the caller re-proves with the new seq), so here it must match.
        val filled = ReplayVerdict("s-1", count = 6, truncated = false, latestSeq = 47)
        assertTrue(
            CacheFirstSeed.canDeferTranscript(
                proof(wm = CacheWatermark("s-1", 47), live = 47, stored = 47, replay = filled),
            ),
        )
    }

    // ── every broken link sends the full seed instead ─────────────────────

    @Test
    fun `an empty cache has nothing to paint`() {
        assertFalse(CacheFirstSeed.canDeferTranscript(proof(rows = 0)))
    }

    @Test
    fun `a cache with no watermark cannot prove what it covers`() {
        assertFalse(CacheFirstSeed.canDeferTranscript(proof(wm = null)))
    }

    @Test
    fun `a ring with a hole owes the full seed`() {
        assertFalse(
            CacheFirstSeed.canDeferTranscript(
                proof(replay = ReplayVerdict("s-1", count = 0, truncated = true, latestSeq = 900)),
            ),
        )
    }

    @Test
    fun `no replay verdict means the gap is unknown`() {
        assertFalse(CacheFirstSeed.canDeferTranscript(proof(replay = null)))
    }

    @Test
    fun `a client watermark ahead of the cached content owes the full seed`() {
        // The seq was stamped (and persisted) but its rows never reached the stored
        // thread — replay would start past them and the omitted seed would lose them.
        assertFalse(CacheFirstSeed.canDeferTranscript(proof(stored = 42)))
        assertFalse(CacheFirstSeed.canDeferTranscript(proof(live = 42)))
    }

    @Test
    fun `a watermark lagging the client still owes the full seed`() {
        // Safe in principle (the replay would re-deliver), but it means the last
        // persist did not finish: the snapshot is not provably current.
        assertFalse(CacheFirstSeed.canDeferTranscript(proof(stored = 40)))
    }

    @Test
    fun `a re-minted session with a matching stored count is whole`() {
        // PF1-1: the resume answered under a NEW runtime sid, but its reply carries
        // the stored row total — cached server-sourced rows equal to it means the
        // snapshot IS the transcript (the 598 KB re-bill class dies here).
        assertTrue(CacheFirstSeed.cacheIsWhole(proof(rows = 12), resumedSessionId = "s-brand-new", serverMessageCount = 12))
    }

    @Test
    fun `a re-minted session with a different stored count owes the transcript`() {
        // More rows server-side (or fewer) — equality is the only skip; anything
        // else re-pulls exactly as before.
        assertFalse(CacheFirstSeed.cacheIsWhole(proof(rows = 12), resumedSessionId = "s-brand-new", serverMessageCount = 13))
        assertFalse(CacheFirstSeed.cacheIsWhole(proof(rows = 12), resumedSessionId = "s-brand-new", serverMessageCount = 0))
    }

    @Test
    fun `a count match never rescues a holed ring`() {
        // Truncation outranks the count: the ring says events were evicted, so the
        // transcript is owed whatever the counts agree on.
        assertFalse(
            CacheFirstSeed.cacheIsWhole(
                proof(rows = 12, replay = ReplayVerdict("s-1", count = 0, truncated = true, latestSeq = 900)),
                resumedSessionId = "s-brand-new",
                serverMessageCount = 12,
            ),
        )
    }

    @Test
    fun `a cold-built session has an empty ring about the gap`() {
        // Same chain, but the resume minted a NEW runtime sid AND the reply's count
        // says nothing that matches the cache (no count given ⇒ never whole).
        assertFalse(CacheFirstSeed.cacheIsWhole(proof(), resumedSessionId = "s-brand-new", serverMessageCount = -1))
    }

    @Test
    fun `no proof at all is never whole`() {
        assertFalse(CacheFirstSeed.cacheIsWhole(null, resumedSessionId = "s-1", serverMessageCount = 12))
        assertFalse(CacheFirstSeed.canDeferTranscript(null))
    }

    // ── the watermark's own shape ─────────────────────────────────────────

    @Test
    fun `the watermark round-trips through json`() {
        val wm = CacheWatermark(runtimeSessionId = "e6daefa9", seq = 1_234_567_890_123)
        val text = Json.encodeToString(CacheWatermark.serializer(), wm)
        assertEquals(wm, Json.decodeFromString(CacheWatermark.serializer(), text))
        assertTrue("a seq is written as a plain number", !text.contains("\"seq\":\""))
    }
}
