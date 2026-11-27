package com.karga.android.net

import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import com.karga.android.domain.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1: the reconcile that makes "errors stay in their own place" true.
 *
 * The fixture is V's 22:40 case verbatim in shape: an error row stamped
 * 22:40 that the old code appended after every newer message, a pending
 * row, a local notice, and a server seed that runs to 01:27.
 */
class HistoryMergeTest {
    private fun user(
        text: String,
        ts: Long,
        pending: Boolean = false,
        error: String? = null,
        id: String = "u-$ts-$text",
    ) = ChatMessage(id = id, role = MessageRole.USER, text = text, timestamp = ts, pending = pending, error = error)

    private fun agent(
        text: String,
        ts: Long,
        id: String = "a-$ts-$text",
    ) = ChatMessage(id = id, role = MessageRole.ASSISTANT, text = text, timestamp = ts)

    private fun notice(
        text: String,
        ts: Long,
    ) = ChatMessage(id = "n-$ts", role = MessageRole.SYSTEM, text = text, timestamp = ts, localOnly = true)

    /** ms timestamps for 2026-10-01/02 local, hour-precision. */
    private object T {
        const val ERR_2240 = 1_791_000_000_000L // 10-01 22:40 — V's stray error row
        const val M_0100 = 1_791_008_400_000L
        const val M_0127 = 1_791_010_020_000L // V's last message that night
        const val M_0148 = 1_791_011_280_000L
        const val M_0200 = 1_791_012_000_000L
    }

    /**
     * THE 22:40 CASE. The server seed runs to 01:27; the cache (cold-open)
     * holds the 22:40 error row. The reconcile must place the error row by
     * its timestamp — before every newer message — never appended at the
     * end (the old `seeded + local.filter { … }` put it after 01:27).
     */
    @Test
    fun `error row merges by timestamp, never after newer messages`() {
        val seed = listOf(user("msg 01:00", T.M_0100), agent("reply", T.M_0100 + 5), user("last message 01:27", T.M_0127))
        val local = listOf(user("request that failed", T.ERR_2240, error = "not delivered: rpc 4001 session not found"))

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(4, merged.size)
        assertEquals(T.ERR_2240, merged.first().timestamp) // oldest first, by TIME
        assertEquals("request that failed", merged.first().text)
        assertEquals("last message 01:27", merged.last().text) // newest stays last
        // and the invariant V reported broken: no error row after the newest message
        assertFalse(merged.last().error != null)
    }

    /** The stop notice (SYSTEM, local-only) survives a reopen reconcile, in time order. */
    @Test
    fun `local notices survive and sit in time order`() {
        val seed = listOf(user("stop me mid-reply", T.M_0100), agent("partial reply…", T.M_0100 + 30))
        val local = listOf(notice("⚡ Stopped. You can continue this session.", T.M_0100 + 31))

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(3, merged.size)
        assertEquals("⚡ Stopped. You can continue this session.", merged.last().text)
    }

    /** A pending row (typed, unacked) is local-only: it survives beside the seed. */
    @Test
    fun `pending rows survive a non-empty seed`() {
        val seed = listOf(user("history from server", T.M_0100))
        val local = listOf(user("typed while reconnecting", T.M_0127, pending = true))

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(listOf("history from server", "typed while reconnecting"), merged.map { it.text })
    }

    /**
     * Server-mirroring rows (acked user bubbles, streamed replies cached in
     * a previous run) are dropped when the server answers — the transcript
     * is the history; only local-only kinds survive.
     */
    @Test
    fun `server is authoritative for non-local rows`() {
        val seed =
            listOf(
                user("same message, server copy", T.M_0100, id = "seed-u1"),
                agent("same reply, server copy", T.M_0100 + 9, id = "seed-a1"),
            )
        val local =
            listOf(
                user("same message, server copy", T.M_0100, id = "local-u1"), // stale mirror
                agent("same reply, server copy", T.M_0100 + 9, id = "local-a1"), // stale mirror
                user("failed send", T.M_0127, error = "not delivered", id = "local-u2"), // local-only: kept
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(3, merged.size)
        assertTrue(merged.none { it.id == local[0].id || it.id == local[1].id })
        assertTrue(merged.any { it.id == local[2].id })
    }

    /** Fresh create the user asked for (empty seed): the visible thread stays whole. */
    @Test
    fun `empty seed keeps the local thread`() {
        val local = listOf(user("old thread row", T.M_0100), agent("old reply", T.M_0100 + 3))
        assertEquals(local, HistoryMerge.reconcile(emptyList(), local))
    }

    /** Equal timestamps: stable sort — server order first, locals after their seed peers. */
    @Test
    fun `equal timestamps keep server order first`() {
        val seed = listOf(agent("seed", T.M_0100))
        val local = listOf(notice("notice same second", T.M_0100))
        val merged = HistoryMerge.reconcile(seed, local)
        assertEquals("seed", merged.first().text)
        assertEquals("notice same second", merged.last().text)
    }

    /**
     * B1 wiring: the stop-notice row is an ASSISTANT-role agent row (Figma
     * 51:4640) that exists only client-side — `localOnly` is what keeps it
     * through a reconcile (role alone would drop it with the stale mirrors).
     */
    @Test
    fun `localOnly agent rows survive the reconcile - agent mirrors still drop`() {
        val seed = listOf(agent("seeded reply", T.M_0100))
        val stopNotice =
            ChatMessage(
                id = "stop-1",
                role = MessageRole.ASSISTANT,
                text = "\u26a1 Stopped. You can continue this session.",
                timestamp = T.M_0127,
                localOnly = true,
            )
        val staleMirror = agent("seeded reply", T.M_0100, id = "mirror-1") // same text, cached copy

        val merged = HistoryMerge.reconcile(seed, listOf(stopNotice, staleMirror))

        assertTrue("the localOnly notice survives", merged.any { it.id == "stop-1" })
        assertFalse("the agent mirror still drops", merged.any { it.id == "mirror-1" })
        assertEquals("time order holds", listOf("seeded reply", "\u26a1 Stopped. You can continue this session."), merged.map { it.text })
    }

    // ── V1: sent images stay on their bubbles across a re-seed ────────────

    /** A local user row carrying image refs hands them to its server twin before dropping. */
    @Test
    fun `reconcile re-attaches sent-image refs to the matching server row`() {
        val img =
            listOf(
                com.karga.android.domain
                    .SentImage("beach.jpg", "st-1/m-1-0.jpg"),
            )
        val seed = listOf(user("what is this?", T.M_0100, id = "seed-u1"))
        val local =
            listOf(
                user("what is this?", T.M_0100 + 2_000, id = "local-u1")
                    .copy(attachments = listOf("beach.jpg"), images = img),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals("the local mirror is still dropped", 1, merged.size)
        val serverRow = merged.single()
        assertEquals("seed-u1", serverRow.id)
        assertEquals(img, serverRow.images)
        assertEquals(listOf("beach.jpg"), serverRow.attachments)
    }

    /** Image-only sends share one text ("Attached image."): they pair in order, even queued minutes apart. */
    @Test
    fun `image-only duplicates pair in send order when queued behind a turn`() {
        fun row(
            id: String,
            ts: Long,
            path: String,
        ) = user("Attached image.", ts, id = id).copy(
            images =
                listOf(
                    com.karga.android.domain
                        .SentImage("photo.jpg", path),
                ),
        )
        val local =
            listOf(
                row("local-1", T.M_0100, "st-1/m-1-0.jpg"),
                row("local-2", T.M_0100 + 60_000, "st-1/m-2-0.jpg"),
            )
        // the gateway stored both minutes after their optimistic rows (queued)
        val seed =
            listOf(
                user("Attached image.", T.M_0100 + 8 * 60_000, id = "seed-1"),
                user("Attached image.", T.M_0100 + 9 * 60_000, id = "seed-2"),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        val byId = merged.associateBy { it.id }
        assertEquals(
            "st-1/m-1-0.jpg",
            byId
                .getValue("seed-1")
                .images
                .single()
                .path,
        )
        assertEquals(
            "st-1/m-2-0.jpg",
            byId
                .getValue("seed-2")
                .images
                .single()
                .path,
        )
    }

    /** No twin inside the window: the server rows stay untouched (the files die with the chat's purge). */
    @Test
    fun `a twin beyond the match window never receives foreign images`() {
        val img =
            listOf(
                com.karga.android.domain
                    .SentImage("old.jpg", "st-1/m-old-0.jpg"),
            )
        val seed = listOf(user("unrelated text", T.M_0127, id = "seed-u1"))
        val local =
            listOf(
                user("Attached image.", T.M_0127 - HistoryMerge.IMAGE_MATCH_WINDOW_MS - 60_000, id = "local-old")
                    .copy(images = img),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(1, merged.size)
        assertTrue("no images cross onto the stranger", merged.single().images.isEmpty())
    }

    /** Pending rows keep their refs themselves (they survive as local-only). */
    @Test
    fun `pending image rows keep their refs without a server twin`() {
        val img =
            listOf(
                com.karga.android.domain
                    .SentImage("x.jpg", "st-1/m-9-0.jpg"),
            )
        val seed = listOf(user("server history", T.M_0100))
        val local = listOf(user("typed while offline", T.M_0127, pending = true).copy(images = img))

        val merged = HistoryMerge.reconcile(seed, local)

        val pending = merged.single { it.pending }
        assertEquals(img, pending.images)
    }

    // ── N2.1: the server's row order wins ────────────────────────────────

    /**
     * V's 19:44 burst on device: the steer row "ONE" (id 144229, ts .949) is
     * written BEFORE the real user row "TWO" (id 144231, ts .947 — 2 ms EARLIER
     * although written later). display_order == id order == the send order, so
     * the seed order must hold; the old global timestamp sort swapped them into
     * "TWO, ONE, THREE" after a reload.
     */
    @Test
    fun `the server row order wins over near-simultaneous timestamps`() {
        val seed =
            listOf(
                user("ONE", 1_790_955_851_949, id = "144229"),
                agent("(tool runs here)", 1_790_955_851_948, id = "144230"),
                user("TWO", 1_790_955_851_947, id = "144231"),
                user("THREE", 1_790_955_852_600, id = "144232"),
                agent("ONE, TWO, THREE - DONE.", 1_790_955_853_000, id = "144233"),
            )

        val merged = HistoryMerge.reconcile(seed, emptyList())

        assertEquals("the seed order is never re-sorted", seed, merged)
        assertEquals(listOf("ONE", "TWO", "THREE"), merged.filter { it.role == MessageRole.USER }.map { it.text })
    }

    /** Same pair, with the local cache holding stale mirrors and a local-only notice. */
    @Test
    fun `local mirrors still drop and local-only rows interleave beside an untouchable seed order`() {
        val seed =
            listOf(
                user("ONE", 1_790_955_851_949, id = "144229"),
                user("TWO", 1_790_955_851_947, id = "144231"),
                user("THREE", 1_790_955_852_600, id = "144232"),
            )
        val local =
            listOf(
                user("ONE", 1_790_955_851_949, id = "local-one"), // stale mirror
                agent("(tool)", 1_790_955_851_948, id = "local-tool"), // stale mirror
                // local-only: later than ONE and TWO, earlier than THREE — it lands
                // between them without touching the seed's own order
                notice("⚡ Stopped.", 1_790_955_852_000),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(
            "mirrors drop, the notice interleaves by time, the seed keeps its order",
            listOf("ONE", "TWO", "⚡ Stopped.", "THREE"),
            merged.map { it.text },
        )
    }

    /** N6 (rewritten — the N2.1-era assertion placed a pending row BY TIME, the pre-N6
     *  placement V hit on 3 Oct: a phone-clock comparison against server times):
     *  a pending row goes after everything the server had — the END of the thread. */
    @Test
    fun `a pending local row lands at the end beside the server order`() {
        val seed =
            listOf(
                user("ONE", 1_790_955_851_949, id = "144229"),
                user("TWO", 1_790_955_851_947, id = "144231"),
                user("THREE", 1_790_955_852_600, id = "144232"),
            )
        val local = listOf(user("typed while offline", 1_790_955_851_800, pending = true))

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(listOf("ONE", "TWO", "THREE", "typed while offline"), merged.map { it.text })
    }

    /** Ties: a local row goes AFTER the seed row with the same timestamp; locals sort by time among themselves. */
    @Test
    fun `an equal-timestamp local row goes after its seed twin, locals keep their own order`() {
        val seed = listOf(user("seed at 100", T.M_0100, id = "seed-1"))
        // given out of order: the merge sorts locals by time, ties after the seed
        val local =
            listOf(
                notice("second local", T.M_0100 + 1),
                notice("first local", T.M_0100),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(listOf("seed at 100", "first local", "second local"), merged.map { it.text })
    }

    // ── N10 P3: keep the local layout when the seed agrees (V1, local half) ────────

    private fun turn(
        id: String,
        ts: Long,
        text: String,
        segments: List<String> = emptyList(),
        cards: List<ToolCall> = emptyList(),
    ) = ChatMessage(id = id, role = MessageRole.ASSISTANT, text = text, textSegments = segments, tools = cards, timestamp = ts)

    /**
     * A re-seed must not throw away the turn V just watched. The local row
     * carries the live part list (segments in the split they streamed, cards
     * in arrival order); the seed twin proves it is the same turn (same
     * text) — so the LOCAL parts survive, and only the row's identity (id)
     * and placement time refresh from the server.
     */
    @Test
    fun `a content twin keeps the local turn's parts - the seed twin owns id and time`() {
        val liveCard = ToolCall.fromStart(toolId = "livecard", name = "terminal", preview = "echo one", argsText = null, args = null)
        val seedCard = ToolCall.fromStart(toolId = "seedcard", name = "terminal", preview = "echo one", argsText = null, args = null)
        val seed =
            listOf(
                user("do it", T.M_0100, id = "s-user"),
                turn("s-turn", T.M_0100 + 10, "one two ", listOf("one ", "two "), listOf(seedCard)),
            )
        val local =
            listOf(
                user("do it", T.M_0100, id = "l-user"),
                turn("l-turn", T.M_0100 + 15, "one two ", listOf("one ", "two "), listOf(liveCard)),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(2, merged.size)
        val kept = merged.single { it.role == MessageRole.ASSISTANT }
        assertEquals("the seed twin owns the identity", "s-turn", kept.id)
        assertEquals("the seed twin owns the placement time", T.M_0100 + 10, kept.timestamp)
        assertEquals("the LOCAL segments survive", listOf("one ", "two "), kept.orderedTextSegments())
        assertEquals("the LOCAL cards survive", "livecard", kept.tools.single().id)
    }

    /**
     * A pre-N10 flat cache row (text only, no parts) is the twin's poorer
     * twin: the seed's rebuilt part list heals it — cards and segments come
     * from the fold, the local row still proves the pairing.
     */
    @Test
    fun `an old flat local row heals from the seed's rebuilt parts`() {
        val seedCard = ToolCall.fromStart(toolId = "seedcard", name = "terminal", preview = "echo one", argsText = null, args = null)
        val seed =
            listOf(
                user("do it", T.M_0100, id = "s-user"),
                turn("s-turn", T.M_0100 + 10, "one two ", listOf("one ", "two "), listOf(seedCard)),
            )
        val local =
            listOf(
                user("do it", T.M_0100, id = "l-user"),
                turn("l-turn", T.M_0100 + 15, "one two "),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        val kept = merged.single { it.role == MessageRole.ASSISTANT }
        assertEquals("s-turn", kept.id)
        assertEquals("the seed's rebuilt segments heal the flat row", listOf("one ", "two "), kept.orderedTextSegments())
        assertEquals("the seed's rebuilt cards heal the flat row", listOf("seedcard"), kept.tools.map { it.id })
    }

    /** Texts that diverge are stale mirrors: the seed row stands alone, untouched. */
    @Test
    fun `a local row whose text diverged is a stale mirror - the seed row stands alone`() {
        val seed =
            listOf(
                user("do it", T.M_0100, id = "s-user"),
                turn("s-turn", T.M_0100 + 10, "one two three", listOf("one two three")),
            )
        val local =
            listOf(
                user("do it", T.M_0100, id = "l-user"),
                turn("l-turn", T.M_0100 + 15, "one two ", listOf("one ", "two ")),
            )

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(2, merged.size)
        assertEquals("one two three", merged.single { it.role == MessageRole.ASSISTANT }.text)
    }

    // ── N10 P5: the clock-skew anchor (V4) ───────────────────────────

    /**
     * V4: the phone clock runs 60 s BEHIND the server. The stop notice was
     * created live right after "one" — the local thread proves it (the
     * notice follows the mirror of "one") — but its own timestamp predates
     * every seed row. The old directional window (0 ≤ Δ ≤ 15 min) read that
     * negative skew as damage and fell through to byTime, which placed the
     * notice at the TOP, above rows that sat below it on screen. The twin
     * of the row it followed is trusted whatever the clock says.
     */
    @Test
    fun `a clock-behind notice anchors after its twin - never above the rows that followed it`() {
        val seed =
            listOf(
                user("one", T.M_0100, id = "s1"),
                agent("r1", T.M_0100 + 10_000, id = "s2"),
                agent("r2", T.M_0100 + 20_000, id = "s3"),
                agent("r3", T.M_0100 + 50_000, id = "s4"),
            )
        val stopNotice =
            ChatMessage(
                id = "n-skew",
                role = MessageRole.SYSTEM,
                text = "\u26a1 Stopped.",
                timestamp = T.M_0100 - 60_000, // phone 60 s behind
                localOnly = true,
            )
        val local = listOf(user("one", T.M_0100, id = "l1"), stopNotice)

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(
            "right after the row it followed, above nothing that sat below it live",
            listOf("one", "\u26a1 Stopped.", "r1", "r2", "r3"),
            merged.map { it.text },
        )
    }

    /**
     * The magnitude guard survives (N6-3's damage protection, B1): a row
     * whose own time sits HOURS off its twin's is damage, not skew — its own
     * REAL time decides (it may reload above the twin itself), but never
     * above a row that followed the twin with a smaller real time.
     */
    @Test
    fun `a badly skewed row falls back to its own real time`() {
        val seed =
            listOf(
                user("one", T.M_0100, id = "s1"),
                agent("r1", T.M_0100 + 10_000, id = "s2"),
                agent("r2", T.M_0100 + 20_000, id = "s3"),
            )
        val stopNotice =
            ChatMessage(
                id = "n-far",
                role = MessageRole.SYSTEM,
                text = "\u26a1 Stopped.",
                timestamp = T.M_0100 - 3 * 60 * 60_000, // 3 h behind — far outside the window: damage, not skew
                localOnly = true,
            )
        val local = listOf(user("one", T.M_0100, id = "l1"), stopNotice)

        val merged = HistoryMerge.reconcile(seed, local)

        assertEquals(
            "its own real time decides, above the twin itself",
            listOf("\u26a1 Stopped.", "one", "r1", "r2"),
            merged.map { it.text },
        )
    }
}
