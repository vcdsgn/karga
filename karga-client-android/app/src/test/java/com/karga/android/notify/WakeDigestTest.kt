package com.karga.android.notify

import com.karga.android.contract.GatewayJson
import com.karga.android.contract.generated.SessionListResult
import com.karga.android.contract.generated.TranscriptMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N14.2/N14.3 — the wake digest: `session.list` rows compared with the stored
 * per-session high-water marks answer "what is new since the last wake".
 * N14.3 (V's 8 Oct decision): until Telegram retires, only `source=karga`
 * chats notify — foreign growth is skipped with a reason, never a burst.
 * Pure and JVM-provable; the fixture is the REAL session.list shape
 * (anonymised, `source` enum values verbatim).
 */
class WakeDigestTest {

    private fun row(
        id: String,
        title: String = "chat",
        preview: String = title,
        count: Long = 2,
        startedAt: Double = 1_791_406_717.0,
        source: String = "karga",
    ) = com.karga.android.contract.generated.SessionListRow(
        id = id, title = title, preview = preview, messageCount = count,
        startedAt = startedAt, source = source,
    )

    @Test
    fun `wake with a brand-new session - never seen means all of it is new`() {
        val result = WakeDigest.changed(
            marks = mapOf("known" to 5L),
            rows = listOf(row("known", count = 5), row("fresh-abc", title = "Push test 5", count = 2)),
        )
        assertEquals(listOf("fresh-abc"), result.news.map { it.storedId })
        assertEquals(2L, result.news.single().newMessages)
        assertTrue("never seen before", !result.news.single().knownBefore)
        assertTrue(result.skipped.isEmpty())
    }

    @Test
    fun `wake with growth in a known session - the delta is the news`() {
        val result = WakeDigest.changed(marks = mapOf("known" to 5L), rows = listOf(row("known", count = 7)))
        assertEquals(listOf("known"), result.news.map { it.storedId })
        assertEquals(2L, result.news.single().newMessages)
        assertTrue(result.news.single().knownBefore)
    }

    @Test
    fun `wake with nothing new - empty digest, the generic notice stays`() {
        val result = WakeDigest.changed(
            marks = mapOf("known" to 5L, "quiet" to 0L),
            rows = listOf(row("known", count = 5), row("quiet", count = 0)),
        )
        assertTrue(result.news.isEmpty())
        assertTrue(result.skipped.isEmpty())
    }

    @Test
    fun `duplicate wake after marks update - no second notification`() {
        val rows = listOf(row("known", count = 7))
        val marks = mutableMapOf("known" to 5L)
        val first = WakeDigest.changed(marks, rows)
        assertEquals(1, first.news.size)
        marks += first.news.associate { it.storedId to (it.newMessages + (marks[it.storedId] ?: 0L)) } // the runtime adopts
        assertTrue("same rows, updated marks: nothing new", WakeDigest.changed(marks, rows).news.isEmpty())
    }

    @Test
    fun `the very first wake adopts the baseline silently - nothing the app never knew is news`() {
        val result = WakeDigest.changed(marks = emptyMap(), rows = listOf(row("a", count = 9), row("b", count = 1)))
        assertTrue("baseline adoption, not a burst of old chats", result.news.isEmpty())
        assertTrue(result.skipped.isEmpty())
    }

    @Test
    fun `a zero-message session is never news`() {
        val result = WakeDigest.changed(marks = mapOf("known" to 1L), rows = listOf(row("empty-new", count = 0)))
        assertTrue(result.news.isEmpty())
        assertTrue(result.skipped.isEmpty())
    }

    @Test
    fun `news is newest first and capped - one bounded batch per wake`() {
        val rows = (1..7).map { row("s$it", count = 10, startedAt = 1_000_000.0 + it) }
        val result = WakeDigest.changed(mapOf("x" to 1L), rows)
        assertEquals(WakeDigest.MAX_CHATS_PER_WAKE, result.news.size)
        assertEquals("newest first", listOf("s7", "s6", "s5", "s4", "s3"), result.news.map { it.storedId })
    }

    @Test
    fun `foreign sources are skipped - Karga chats only (V's 8 Oct decision)`() {
        val result = WakeDigest.changed(
            marks = mapOf("karga" to 5L, "tg" to 5L),
            rows = listOf(
                row("karga", count = 6, source = "karga"),
                row("tg", count = 6, source = "telegram"),
                row("cli", count = 9, source = "cli"), // never seen, foreign: skipped all the same
            ),
        )
        assertEquals(listOf("karga"), result.news.map { it.storedId })
        assertEquals(setOf("tg", "cli"), result.skipped.map { it.storedId }.toSet())
        result.skipped.forEach { assertTrue("reason names the source: ${it.reason}", it.reason.contains("source=")) }
    }

    @Test
    fun `notifyForeignSources is the single switch - flipping it includes foreign chats`() {
        assertEquals("pinned off until Telegram retires", false, WakeDigest.notifyForeignSources)
        val result = WakeDigest.changed(
            marks = mapOf("karga" to 5L, "tg" to 5L),
            rows = listOf(row("karga", count = 6, source = "karga"), row("tg", count = 6, source = "telegram")),
            foreignSources = true,
        )
        assertEquals(setOf("karga", "tg"), result.news.map { it.storedId }.toSet())
        assertTrue(result.skipped.isEmpty())
    }

    @Test
    fun `replyOf takes the latest non-blank assistant text - null otherwise`() {
        val msgs = listOf(
            TranscriptMessage(role = "user", text = "hi"),
            TranscriptMessage(role = "assistant", text = "  "),
            TranscriptMessage(role = "assistant", text = "Done — here's the plan."),
        )
        assertEquals("Done — here's the plan.", WakeDigest.replyOf(msgs))
        assertEquals(null, WakeDigest.replyOf(listOf(TranscriptMessage(role = "user", text = "hi"))))
        assertEquals(null, WakeDigest.replyOf(emptyList()))
    }

    @Test
    fun `the real session_list shape decodes - source enums verbatim, foreign skipped`() {
        // Anonymised from a private capture of session.list:
        // field names, types and `source` values verbatim; titles/previews neutralised,
        // ids re-hexed, timestamps shifted — the SHAPE is what is under test.
        val fixture = """
            {"sessions":[
              {"id":"20261008_005900_c0ea0dc8","title":"Quarterly infrastructure review",
               "preview":"There are several items on the quarterly list we have be...",
               "started_at":1791406740.12,"message_count":214,"source":"telegram","_lineage_root_id":null},
              {"id":"20261008_005834_3bb1cb","title":"Push test 5","preview":"Push test 5",
               "started_at":1791406717.27,"message_count":2,"source":"karga","_lineage_root_id":null},
              {"id":"20261004_220619_c6e651","title":"","preview":"",
               "started_at":1791406713.68,"message_count":0,"source":"karga","_lineage_root_id":null},
              {"id":"20261007_214711_0691256e","title":"Release checklist",
               "preview":"[The user sent an image~ Here is what I can see: a screens...",
               "started_at":1791395231.99,"message_count":17,"source":"telegram","_lineage_root_id":"20261007_210000_0a0b0c"}
            ]}
        """.trimIndent()
        val decoded = GatewayJson.decodeFromString(SessionListResult.serializer(), fixture)
        assertEquals(4, decoded.sessions.size)
        assertEquals(listOf("telegram", "karga", "karga", "telegram"), decoded.sessions.map { it.source })

        // end to end: 3bb1cb (source karga) grew by 1 → news; 0691256e was never seen but
        // is telegram → skipped with its source named; c0ea0dc8/c6e651 unchanged/empty.
        val result = WakeDigest.changed(
            marks = mapOf("20261008_005900_c0ea0dc8" to 214L, "20261008_005834_3bb1cb" to 1L, "20261004_220619_c6e651" to 0L),
            rows = decoded.sessions,
        )
        assertEquals(listOf("20261008_005834_3bb1cb"), result.news.map { it.storedId })
        assertEquals(1L, result.news.single().newMessages)
        assertEquals(listOf("20261007_214711_0691256e"), result.skipped.map { it.storedId })
        assertTrue(result.skipped.single().reason.contains("source=telegram"))
    }

    @Test
    fun `the marks store round-trips and never loses a higher mark`() {
        val store = MemoryWakeMarksStore()
        store.setAllBlocking(mapOf("a" to 5L, "b" to 0L))
        assertEquals(mapOf("a" to 5L, "b" to 0L), store.snapshotBlocking())
        store.setAllBlocking(mapOf("a" to 3L, "c" to 2L)) // compaction shrank a; c is new
        assertEquals(mapOf("a" to 3L, "b" to 0L, "c" to 2L), store.snapshotBlocking())
    }

    @Test
    fun `the cron lane's growth is told apart from other foreign growth`() {
        val result = WakeDigest.changed(
            marks = mapOf("chat" to 3L),
            rows = listOf(
                row("chat", count = 5, source = "local"),
                row("cron-1", title = "Bot Chat", count = 9, source = "cli"),
            ),
        )
        assertTrue("foreign growth is never news", result.news.isEmpty())
        assertEquals(2, result.skipped.size)
        assertTrue(WakeDigest.cronGrew(result.skipped, cronStoredId = null, cronTitleIds = setOf("cron-1")))
        assertTrue(WakeDigest.cronGrew(result.skipped, cronStoredId = "cron-1", cronTitleIds = emptySet()))
        assertFalse("other foreign growth alone does not hold the wake", WakeDigest.cronGrew(result.skipped, cronStoredId = null, cronTitleIds = emptySet()))
        assertFalse(WakeDigest.cronGrew(emptyList(), cronStoredId = "cron-1", cronTitleIds = setOf("cron-1")))
    }

    // ── BL-15: a muted bot is silent ────────────────────────────────────

    private fun skipped(id: String, kind: WakeSkipKind) = WakeSkip(id, "test", kind)

    @Test
    fun `a wake whose only news was a muted bot's is served, so the generic notice never replaces the mute`() {
        assertTrue(
            "the mute is silent (D4): the wake is answered by the choice itself",
            WakeDigest.served(notified = emptyList(), skipped = listOf(skipped("m-1", WakeSkipKind.MUTED), skipped("m-2", WakeSkipKind.MUTED)), cronStoredId = null, cronTitleIds = emptySet()),
        )
    }

    @Test
    fun `a muted bot beside an unmuted one changes nothing - the unmuted one's notice serves the wake`() {
        assertTrue(
            WakeDigest.served(notified = listOf("u-1"), skipped = listOf(skipped("m-1", WakeSkipKind.MUTED)), cronStoredId = null, cronTitleIds = emptySet()),
        )
    }

    @Test
    fun `a chat without a reply does not serve a wake, alone or beside a muted bot`() {
        assertFalse(WakeDigest.served(emptyList(), listOf(skipped("q-1", WakeSkipKind.NO_REPLY)), cronStoredId = null, cronTitleIds = emptySet()))
        assertFalse(
            "the mute beside it does not serve it either",
            WakeDigest.served(emptyList(), listOf(skipped("m-1", WakeSkipKind.MUTED), skipped("q-1", WakeSkipKind.NO_REPLY)), cronStoredId = null, cronTitleIds = emptySet()),
        )
    }

    @Test
    fun `the jobs' lane does not serve a wake, alone or beside a muted bot`() {
        val cron = listOf(skipped("bot-chat", WakeSkipKind.OTHER_PLATFORM))
        assertFalse(WakeDigest.served(emptyList(), cron, cronStoredId = "bot-chat", cronTitleIds = emptySet()))
        assertFalse(
            "its watch decides inside the window: nothing was shown yet",
            WakeDigest.served(emptyList(), cron + skipped("m-1", WakeSkipKind.MUTED), cronStoredId = "bot-chat", cronTitleIds = emptySet()),
        )
    }

    @Test
    fun `growth from other platforms serves a wake, as before, and a wake that found nothing does not`() {
        assertTrue(
            WakeDigest.served(emptyList(), listOf(skipped("tg-1", WakeSkipKind.OTHER_PLATFORM), skipped("m-1", WakeSkipKind.MUTED)), cronStoredId = null, cronTitleIds = emptySet()),
        )
        assertFalse(
            "V4 is open on a wake that finds nothing: it stays for the generic notice",
            WakeDigest.served(emptyList(), emptyList(), cronStoredId = null, cronTitleIds = emptySet()),
        )
    }
}
