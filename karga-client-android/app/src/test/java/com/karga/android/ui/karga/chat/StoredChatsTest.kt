package com.karga.android.ui.karga.chat

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The drawer's read of the bot's store on Hermes 1.0.0 (karga-dev #26): the pages are asked for as the canonical
 * gateway reads them, read as far as a row goes, and keep the bot's own chats alone. The rows here have the shape
 * of the gateway's stored listing (`gateway/session_listing.py`), with synthetic ids.
 */
class StoredChatsTest {

    private fun page(rows: String, cursor: String? = null): String {
        val next = if (cursor == null) "" else ""","next_cursor":"$cursor""""
        return """{"sessions":[$rows],"scope":"stored"$next}"""
    }

    /** A stored row as the gateway writes it; the picker fields only when given, as the gateway adds them. */
    private fun row(
        id: String,
        source: String,
        title: String? = "A chat",
        startedAt: Double? = 1_700_000_000.0,
        preview: String? = null,
        lastActiveAt: Double? = null,
    ): String {
        val t = title?.let { "\"$it\"" } ?: "null"
        val s = startedAt?.let { it.toString() } ?: "null"
        val picker = buildString {
            if (lastActiveAt != null) append(",\"last_active_at\":").append(lastActiveAt)
            if (preview != null) append(",\"preview\":\"").append(preview).append("\"")
        }
        return """{"id":"$id","session_id":"$id","resolved_id":"$id","title":$t,"source":"$source","started_at":$s,"message_count":4,"running":false$picker}"""
    }

    @Test
    fun `a page is asked for from the store, at the gateway's largest page, with the picker fields`() {
        assertEquals("""{"scope":"stored","limit":200,"picker":true}""", StoredChats.params(cursor = null, picker = true).toString())
        assertEquals("""{"scope":"stored","limit":200,"cursor":"abc"}""", StoredChats.params(cursor = "abc", picker = false).toString())
    }

    @Test
    fun `a page's rows are read in the gateway's order, as far as each goes`() {
        val result = Json.parseToJsonElement(
            page(
                row("k-1", "karga", preview = "first prompt", lastActiveAt = 1_700_000_500.0) + "," +
                    row("l-2", "local", title = null, preview = "Name the ports") + "," +
                    row("t-3", "telegram") + "," +
                    row("x-4", "cli", startedAt = null) + "," +
                    """{"title":"no id at all","source":"local"}""" + "," +
                    "42",
                cursor = "pg2",
            ),
        )
        val rows = StoredChats.rows(result)
        assertEquals(listOf("k-1", "l-2", "t-3", "x-4"), rows.map { it.id })
        assertEquals("first prompt", rows[0].preview)
        assertEquals(1_700_000_500.0, rows[0].lastActiveAt!!, 0.0)
        assertNull("no picker field is no date", rows[1].lastActiveAt)
        assertEquals("", rows[1].title)
        assertEquals(0.0, rows[3].startedAt, 0.0)
        assertEquals("pg2", StoredChats.nextCursor(result))
    }

    @Test
    fun `the listing ends where the gateway names no next page`() {
        assertNull(StoredChats.nextCursor(Json.parseToJsonElement(page(row("k-1", "karga")))))
        assertNull(StoredChats.nextCursor(Json.parseToJsonElement("""{"sessions":[],"scope":"stored","next_cursor":null}""")))
        assertEquals(emptyList<StoredChats.Row>(), StoredChats.rows(Json.parseToJsonElement("""{"scope":"stored"}""")))
        assertEquals(emptyList<StoredChats.Row>(), StoredChats.rows(Json.parseToJsonElement("[]")))
    }

    @Test
    fun `the drawer keeps the bot's own chats and none of another platform's, a job run's or a terminal's`() {
        assertTrue(StoredChats.isListed("karga"))
        assertTrue(StoredChats.isListed("local"))
        for (other in listOf("telegram", "vexline", "cli", "tui", "desktop", "gui", "cron", "subagent", "")) {
            assertFalse("a $other row is not listed", StoredChats.isListed(other))
        }
    }

    @Test
    fun `the chats of several pages are one list, in the order read, each once`() {
        val first = StoredChats.rows(
            Json.parseToJsonElement(page(row("k-1", "karga") + "," + row("t-2", "telegram") + "," + row("l-3", "local"), cursor = "c2")),
        )
        val second = StoredChats.rows(
            Json.parseToJsonElement(page(row("k-1", "karga") + "," + row("c-4", "cron") + "," + row("k-5", "karga", title = null, preview = "What is the weather"))),
        )
        val chats = StoredChats.listed(listOf(first, second))
        assertEquals(listOf("k-1", "l-3", "k-5"), chats.map { it.id })
        assertEquals("A chat", chats[0].title)
        assertEquals("What is the weather", chats[2].title)
        assertEquals(1_700_000_000.0, chats[2].startedAt, 0.0)
        assertNull("no picker field, no last activity", chats[2].lastActiveAt)
    }

    @Test
    fun `a chat with nothing to show is left out, and one named only by its first prompt is kept`() {
        val bare = StoredChats.rows(Json.parseToJsonElement(page(row("l-1", "local", title = null))))
        assertEquals(emptyList<com.karga.android.ui.chat.ChatSummary>(), StoredChats.listed(listOf(bare)))
        val named = StoredChats.rows(Json.parseToJsonElement(page(row("l-1", "local", title = "  ", preview = "  Summarise this  "))))
        assertEquals("Summarise this", StoredChats.listed(listOf(named)).single().title)
    }
}
