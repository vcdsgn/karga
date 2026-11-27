package com.karga.android.net

import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import kotlin.math.abs

/**
 * Reconciles the server's transcript (the seed) with the locally cached
 * thread: local-only rows survive beside it, everything the server also
 * has is dropped as a stale mirror.
 *
 * N2.1: the SEED keeps the server's row order (display_order == id order ==
 * the send order — near-simultaneous rows can carry timestamps that disagree
 * by milliseconds, written later but stamped earlier, so a timestamp sort
 * swaps them into "TWO, ONE, THREE" on reload). The seed is never re-sorted;
 * only local rows are placed into it.
 *
 * N6 (V, 3 Oct 20:24: "I send you a text and text goes to the beginning of
 * the conversation"): no placement decision may use a time the app made up,
 * and no pending row's place may depend on comparing the phone's clock with
 * the server's. Placement is by REAL times and anchors only:
 *  - a pending (unacked) row goes after everything the server had — the END
 *    of the thread — whatever its clock says; if its server twin is already
 *    in the seed (accepted send, lost ack), the two merge into one bubble;
 *  - a settled local row (Stopped notice, error row, local note) anchors to
 *    the row it followed (its preceding non-local row's twin in the seed)
 *    when their times agree, else falls back to its own REAL time — never
 *    to the first row of the seed.
 */
object HistoryMerge {

    /** V1: how far a local row's timestamp may sit from its server twin and still
     *  hand over its image refs. Queued sends land minutes after their optimistic
     *  row; same-text sends still pair in order (candidates are consumed earliest-first). */
    const val IMAGE_MATCH_WINDOW_MS = 15 * 60_000L

    /**
     * N6: how far a settled local row's own time may sit from its anchor twin's
     * server time and still anchor to it. Beyond this the anchor itself is
     * suspect — persisted damage moved the row, or the phone clock disagrees
     * too much to trust — and REAL time decides alone.
     */
    const val ANCHOR_WINDOW_MS = 15 * 60_000L

    /**
     * A row that only ever existed client-side (never acked to the server):
     * typed-but-unacked (`pending`), failed sends (`error`), and rows flagged
     * [ChatMessage.localOnly] — agent-styled notices the transcript never
     * carries (the B1 Stop notice, Figma 51:4640), locally added notes, wire
     * error notices. N6: role alone no longer qualifies — seed-derived SYSTEM
     * rows are mirrors like any other, so a reseed drops yesterday's junk
     * rows instead of duplicating them forever.
     */
    fun ChatMessage.isLocalOnly(): Boolean = pending || error != null || localOnly

    /**
     * The merged thread: the seed in the server's own order, local-only rows
     * placed by anchor/REAL time, pending rows last (they are the newest
     * thing — the thread V is looking at grows at the bottom, not the top).
     */
    fun reconcile(server: List<ChatMessage>, local: List<ChatMessage>): List<ChatMessage> {
        if (server.isEmpty()) return local
        val dropped = local.filterNot { it.isLocalOnly() }
        var seeded = if (dropped.any { it.images.isNotEmpty() }) reattachImages(server, dropped) else server
        seeded = mergeTwinLayouts(seeded, dropped)
        if (local.none { it.isLocalOnly() }) return seeded

        val claimed = HashSet<Int>() // seed indices consumed as pending twins
        val settled = ArrayList<Pair<ChatMessage, Int>>()
        val pendings = ArrayList<ChatMessage>()
        for ((li, row) in local.withIndex()) {
            if (!row.isLocalOnly()) continue
            if (row.pending && row.error == null) {
                // N6-2: after everything the server had — unless the server
                // already holds the twin of this very send (the ack died with
                // the connection): then ONE bubble, the server's, and the
                // optimistic row hands its image refs over before it goes.
                val twin = findPendingTwin(seeded, claimed, row)
                if (twin >= 0) {
                    claimed += twin
                    seeded = seeded.toMutableList().also { list ->
                        list[twin] = list[twin].copy(
                            images = list[twin].images + row.images,
                            attachments = list[twin].attachments + row.attachments,
                        )
                    }
                } else {
                    pendings.add(row)
                }
            } else {
                settled.add(row to anchorIndex(seeded, local, li, row))
            }
        }
        return weave(seeded, settled) + pendings
    }

    /**
     * N10 P3 (V1, local half): keep the local layout when the seed agrees. A
     * dropped (non-local) local ASSISTANT row whose content twin — same role,
     * same text, nearest REAL time — exists in the seed is the same turn V
     * watched stream live, and the local row carries that arrival order (the
     * segment split it streamed, the cards as they opened). So its part list
     * survives onto the seed twin, which owns the row's identity (id) and
     * placement time. A local row with no parts (a pre-N10 flat cache) is the
     * poorer twin and heals from the seed's rebuilt parts instead; texts that
     * diverge are stale mirrors and the seed row stands untouched.
     */
    private fun mergeTwinLayouts(seeded: List<ChatMessage>, dropped: List<ChatMessage>): List<ChatMessage> {
        val candidates = dropped.filter { it.role == MessageRole.ASSISTANT }.toMutableList()
        if (candidates.isEmpty()) return seeded
        return seeded.map { row ->
            if (row.role != MessageRole.ASSISTANT) return@map row
            var hit = -1
            var bestDelta = Long.MAX_VALUE
            for (i in candidates.indices) {
                if (candidates[i].text != row.text) continue
                val delta = abs(candidates[i].timestamp - row.timestamp)
                if (delta < bestDelta) {
                    hit = i
                    bestDelta = delta
                }
            }
            if (hit < 0) return@map row
            val twin = candidates.removeAt(hit)
            if (twin.textSegments.isEmpty() && twin.tools.isEmpty()) row
            else row.copy(
                textSegments = twin.textSegments,
                tools = twin.tools,
                interim = twin.interim,
                interimBeforeSegment = twin.interimBeforeSegment,
            )
        }
    }

    /**
     * N6-3: where a settled local-only row sits in the rebuilt thread. Its
     * place is anchored to the row it FOLLOWED — the nearest earlier non-local
     * row, whose twin is found in the seed by role and text. Kept local rows
     * behind it do not break the chain (they keep their relative order too);
     * a dropped mirror between them does. Failing the anchor, REAL time
     * decides: before the first seed row with a strictly later timestamp,
     * ties after the seed row (N2.1). Never the first row of the seed — that
     * is the load-time-stamp bug's signature — and never a made-up time.
     *
     * N10 V4 (P5): the twin is trusted WHATEVER the clock skew's sign. The
     * old directional window (0 ≤ Δ ≤ [ANCHOR_WINDOW_MS]) read a phone-BEHIND
     * skew as damage: the anchor failed, byTime placed the notice above every
     * later-stamped seed row — above rows that sat below it on screen. The
     * magnitude guard survives for real damage (B1: a row persisted minutes
     * to hours out of place): beyond [ANCHOR_WINDOW_MS] on either side the
     * row's own REAL time decides — it may sit above the twin itself, but
     * never above a row that followed the twin with a smaller real time.
     */
    private fun anchorIndex(seeded: List<ChatMessage>, local: List<ChatMessage>, li: Int, row: ChatMessage): Int {
        var j = li - 1
        while (j >= 0 && local[j].isLocalOnly()) j-- // kept rows stay behind it
        val twin = if (j >= 0) findContentTwin(seeded, local[j]) else -1
        if (twin >= 0 && abs(row.timestamp - seeded[twin].timestamp) <= ANCHOR_WINDOW_MS) {
            return twin + 1
        }
        val byTime = seeded.indexOfFirst { it.timestamp > row.timestamp }
        return if (byTime >= 0) byTime else seeded.size
    }

    /**
     * N6-2: the server twin of a pending row — nearest unconsumed seed USER
     * row with the same text inside [IMAGE_MATCH_WINDOW_MS]. The twin's
     * server time need not agree with the phone's clock beyond this: the
     * placement of a MERGED row never depends on that comparison.
     */
    private fun findPendingTwin(seeded: List<ChatMessage>, claimed: Set<Int>, row: ChatMessage): Int {
        var best = -1
        var bestDelta = Long.MAX_VALUE
        for (i in seeded.indices) {
            if (i in claimed || seeded[i].role != MessageRole.USER || seeded[i].text != row.text) continue
            val delta = abs(seeded[i].timestamp - row.timestamp)
            if (delta <= IMAGE_MATCH_WINDOW_MS && delta < bestDelta) {
                best = i
                bestDelta = delta
            }
        }
        return best
    }

    /** Nearest seed row with the mirror's role and text (the same pairing [reattachImages] uses). */
    private fun findContentTwin(seeded: List<ChatMessage>, mirror: ChatMessage): Int {
        var best = -1
        var bestDelta = Long.MAX_VALUE
        for (i in seeded.indices) {
            if (seeded[i].role != mirror.role || seeded[i].text != mirror.text) continue
            val delta = abs(seeded[i].timestamp - mirror.timestamp)
            if (delta < bestDelta) {
                best = i
                bestDelta = delta
            }
        }
        return best
    }

    /** Interleaves each local row before seed index `at`; stable — equal indices
     *  order by REAL time, ties keep local order (N2.1: locals sort by time). */
    private fun weave(seeded: List<ChatMessage>, placements: List<Pair<ChatMessage, Int>>): List<ChatMessage> {
        if (placements.isEmpty()) return seeded
        val ordered = placements.sortedWith(compareBy({ it.second }, { it.first.timestamp }))
        val merged = ArrayList<ChatMessage>(seeded.size + ordered.size)
        var i = 0
        for ((row, at) in ordered) {
            while (i < at.coerceIn(0, seeded.size)) {
                merged.add(seeded[i]); i++
            }
            merged.add(row)
        }
        while (i < seeded.size) {
            merged.add(seeded[i]); i++
        }
        return merged
    }

    /**
     * V1: the server transcript never carries attachments, so a re-seed drops
     * the local rows that hold the sent-image refs. Before they go, each one
     * hands its refs to its server twin — same role, same text, nearest time
     * inside [IMAGE_MATCH_WINDOW_MS] — so the pictures stay on their bubbles
     * across resumes. Rows whose twin never appears (failed sends are
     * local-only and never reach here) simply keep nothing on the server side;
     * their files die with the chat's own purge.
     */
    internal fun reattachImages(server: List<ChatMessage>, dropped: List<ChatMessage>): List<ChatMessage> {
        val carrying = dropped.filter { it.images.isNotEmpty() && it.role == MessageRole.USER }
            .sortedBy { it.timestamp }
        if (carrying.isEmpty()) return server
        val unconsumed = carrying.toMutableList()
        return server.map { row ->
            if (row.role != MessageRole.USER || unconsumed.isEmpty()) return@map row
            val hit = unconsumed.indexOfFirst { local ->
                local.text == row.text && kotlin.math.abs(local.timestamp - row.timestamp) <= IMAGE_MATCH_WINDOW_MS
            }
            if (hit < 0) row else {
                val twin = unconsumed.removeAt(hit)
                row.copy(images = twin.images, attachments = twin.attachments)
            }
        }
    }
}
