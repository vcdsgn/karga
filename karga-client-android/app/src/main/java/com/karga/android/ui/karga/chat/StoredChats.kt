package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ChatSummary
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * The drawer's chats on Hermes 1.0.0's wire (karga-dev #26, #30): the bot's store, in two feeds.
 *
 * Up to 0.23.4, `session.list` answered the store and marked a chat Karga opened `source: "karga"`, and the
 * drawer kept those. 1.0.0 answers its live sessions unless told otherwise (`scope: "live"`, the default), so
 * after every restart of the gateway or of karga-core the drawer held only the chats of that moment, and read
 * as a cleared history while every chat sat in the store. Asked with `scope: "stored"`, the same call lists the
 * store's rows, newest activity first, a page of at most 200 at a time behind a `next_cursor`; a chat Karga
 * opened is a plain local chat there (`source: "local"`), and karga-core says `karga` again for the chats in its
 * own ledger.
 *
 * The stored feed lists a chat of this kind only once its last viewer has closed it, or when it is a row from
 * before 1.0.0. A chat the phone has just had is open, and the open sessions the phone may read are the other
 * feed, `scope: "live"` (karga-dev #30). So the drawer reads both: the open chats first, then the stored pages.
 *
 * The page holds every human-facing row of the bot: its messaging platforms' conversations, job runs, terminal
 * sessions. The drawer keeps the chats of the bot's own platform (K38: the chat list acts on local chats, never
 * on another platform's), so each page is read whole and filtered here. With `picker: true` a row also carries
 * when it was last active and its first prompt, which names a chat Hermes left untitled.
 */
internal object StoredChats {
    /** The largest page the gateway answers (`limit` 1..200). */
    const val PAGE: Long = 200

    /**
     * Pages read for one listing. A store grows with every conversation on every platform, and the drawer
     * reads it each time it opens, so the read is bounded: 1000 rows, the most recently active first. A bot
     * with more than that keeps its 1000 most recent rows in the drawer, and nothing older.
     */
    const val MAX_PAGES: Int = 5

    const val SCOPE: String = "stored"

    const val LIVE_SCOPE: String = "live"

    /**
     * BL-26: a search ends at this many matches. The gateway searches title and id over the whole store behind the same
     * cursor as a listing, so a query most chats hold would read every page; the search reads until it has this many,
     * the pages' bound aside.
     */
    const val SEARCH_MATCHES: Int = 50

    /** BL-26: the longest `query` the gateway takes (`gateway/session_listing.py`); a longer one is refused. */
    const val QUERY_MAX_CHARS: Int = 200

    /** `session.list`'s params for one page, as the canonical gateway reads them (`gateway/session_controls.py`). */
    fun params(cursor: String?, picker: Boolean, query: String? = null): JsonObject = buildJsonObject {
        put("scope", SCOPE)
        put("limit", PAGE)
        if (picker) put("picker", true)
        if (query != null) put("query", query)
        if (cursor != null) put("cursor", cursor)
    }

    /**
     * BL-26: [text] as the gateway's `query` takes it, or null where it cannot be one: trimmed, and cut to
     * [QUERY_MAX_CHARS] characters (code points, as the gateway counts them), never in the middle of one. A query that
     * is blank once trimmed is refused by the gateway, and is no search: null.
     */
    fun searchQuery(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.codePointCount(0, trimmed.length) <= QUERY_MAX_CHARS) return trimmed
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, QUERY_MAX_CHARS))
    }

    /** `session.list`'s params for the open chats, the live feed (karga-dev #30): one page, as the canonical gateway reads it. */
    fun liveParams(picker: Boolean): JsonObject = buildJsonObject {
        put("scope", LIVE_SCOPE)
        put("limit", PAGE)
        if (picker) put("picker", true)
    }

    /** One row of a page, read as far as the row goes: nothing here fails on a key that is absent or null. */
    data class Row(
        /** The chat's handle: `session_id`, the tip of its lineage, else `id`. */
        val id: String,
        val title: String,
        val preview: String,
        val source: String,
        val startedAt: Double,
        /** With `picker: true`: when the chat was last active. Null when the page does not say. */
        val lastActiveAt: Double?,
    )

    /** The rows of a page, in the gateway's order (newest activity first); a row without any id is skipped. */
    fun rows(result: JsonElement): List<Row> {
        val array = (result as? JsonObject)?.get("sessions") as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            val id = listOf("session_id", "id").firstNotNullOfOrNull { key -> row.text(key)?.takeIf { it.isNotBlank() } }
                ?: return@mapNotNull null
            Row(
                id = id,
                title = row.text("title").orEmpty(),
                preview = row.text("preview").orEmpty(),
                source = row.text("source").orEmpty(),
                startedAt = row.number("started_at") ?: 0.0,
                lastActiveAt = row.number("last_active_at"),
            )
        }
    }

    /** Where the next page starts, or null once the listing is exhausted. */
    fun nextCursor(result: JsonElement): String? = (result as? JsonObject)?.text("next_cursor")?.takeIf { it.isNotBlank() }

    /** A chat of the bot's own platform: `karga` as Hermes up to 0.23.4 and karga-core's ledger say it, `local` as 1.0.0 stores it. */
    fun isListed(source: String): Boolean = source == "karga" || source == "local"

    /**
     * The drawer's row for a stored row, or null for a chat with nothing to show: a chat Hermes left untitled
     * is named by its first prompt when the page carries it, and is left out when it carries none.
     */
    fun summary(row: Row): ChatSummary? {
        val title = row.title.ifBlank { row.preview }.trim()
        if (title.isBlank()) return null
        return ChatSummary(id = row.id, title = title, startedAt = row.startedAt, lastActiveAt = row.lastActiveAt)
    }

    /** The chats of the pages so far, in the order read, each once. */
    fun listed(pages: List<List<Row>>): List<ChatSummary> {
        val seen = HashSet<String>()
        return pages.asSequence().flatten()
            .filter { isListed(it.source) && seen.add(it.id) }
            .mapNotNull { summary(it) }
            .toList()
    }

    /** The string under [key], or null when the key is absent or its value is null or not a string. */
    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The number under [key], or null when the key is absent or its value is null or not a number. */
    private fun JsonObject.number(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull
}
