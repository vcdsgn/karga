package com.karga.android.net

import kotlinx.serialization.Serializable

/**
 * X1-A (HQ10 §R2 Fix B + HQ4-14): the proof that a locally stored thread is
 * complete up to a point the gateway can still replay from.
 *
 * [runtimeSessionId] is the RUNTIME id the events were seen under (the stored id
 * keys the cache; the runtime id keys the gateway's replay ring), [seq] the highest
 * `seq` whose content is actually inside the stored snapshot. It is written in the
 * same DataStore transaction as the snapshot it describes, and it is only ever
 * advanced to a seq whose rows the snapshot already contains — a lag is allowed and
 * costs a re-replay; a lead would silently drop messages, so it must be impossible.
 */
@Serializable
data class CacheWatermark(
    val runtimeSessionId: String,
    val seq: Long,
)

/** What the gateway's last `session.events.since` answered for one session (X1-A). */
data class ReplayVerdict(
    val sessionId: String,
    val count: Int,
    val truncated: Boolean,
    val latestSeq: Long,
)

/** Everything the seed decision reads; none of it is a round trip. */
data class CacheProof(
    /** Stored rows that came from the server — the thread V would be shown. */
    val cachedRows: Int,
    /** What the stored snapshot covers; null when it never recorded one. */
    val watermark: CacheWatermark?,
    /** The highest seq stamped for the session in this attempt ([GatewayClient.seqFor]). */
    val liveSeq: Long?,
    /** The seq the reconnect replay will start from ([GatewayClient.storedSeqFor]). */
    val storedSeq: Long?,
    /** What that replay reported; null when no replay ran for the session. */
    val replay: ReplayVerdict?,
)

/**
 * May this open paint from the cache and skip the whole-transcript seed?
 *
 * The seed exists for exactly one reason: to heal whatever the app missed while its
 * socket was down. The gateway's own replay ring answers that question — after
 * `session.events.since {last_seen}` it reports `truncated` when the ring has a
 * hole — so the transcript is only owed when that proof is missing. The proof is a
 * chain; every link has to hold:
 *
 *  - the cache holds a real thread ([CacheProof.cachedRows] > 0);
 *  - the snapshot says what it covers ([CacheProof.watermark]);
 *  - the watermark, the seq stamped now and the seq the replay will start from are
 *    all the same number — so the ring fills exactly the gap after the cached
 *    content, never past it (lost rows) and never over it (duplicates);
 *  - the ring for that session is intact (`truncated == false`).
 *
 * After the resume, one more link — one of two, and either suffices:
 *
 *  - the live session that answered is the same runtime session the watermark was
 *    taken for (the X1-A fast path: its ring already proved the gap empty); OR
 *  - PF1-1, the content-addressed proof: the gateway re-minted the session
 *    (upstream close/reap, `ForwardedClose` — a new runtime id whose empty ring
 *    says nothing about the old one), but the deferred reply carries the session's
 *    STORED ROW COUNT, and cached server-sourced rows equal to that count means
 *    the snapshot IS the transcript. Equality only — the server count can exceed
 *    the wire rows a full resume would send (compression lineages report the tip's
 *    insert count; hidden seed rows never ride the wire), so a mismatch in EITHER
 *    direction re-pulls the transcript exactly as before. A re-mint never gets to
 *    skip on a short or padded cache.
 *
 * Anything weaker returns false and the caller fetches the whole transcript exactly
 * as before: latency is never paid for with V's messages.
 */
object CacheFirstSeed {

    /** Ask `session.resume` to hold the transcript (HQ4-14: the flag exists and nothing used it). */
    fun canDeferTranscript(proof: CacheProof?): Boolean {
        val p = proof ?: return false
        val wm = proof.watermark ?: return false
        if (p.cachedRows <= 0) return false
        val replay = p.replay ?: return false
        if (replay.truncated) return false
        return p.liveSeq == wm.seq && p.storedSeq == wm.seq
    }

    /**
     * The resume answered; is the cache plus the replay the whole thread?
     * [serverMessageCount] is the reply's `message_count` — on a deferred reply the
     * gateway reports the session's stored row total (contract `SessionResumeResult`).
     */
    fun cacheIsWhole(proof: CacheProof?, resumedSessionId: String, serverMessageCount: Long): Boolean {
        if (!canDeferTranscript(proof)) return false
        val p = proof!!
        if (p.watermark!!.runtimeSessionId == resumedSessionId) return true
        // PF1-1: re-minted runtime id — the content proof. [CacheProof.cachedRows]
        // counts only settled server-sourced rows (never pending/errored/local-only
        // ones), so equality means the cache carries the whole stored thread.
        return p.cachedRows.toLong() == serverMessageCount
    }
}
