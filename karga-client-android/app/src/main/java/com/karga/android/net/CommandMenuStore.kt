package com.karga.android.net

import android.content.Context
import com.karga.android.domain.TelegramMenuEntry
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * C3: the last good Telegram menu payload, kept on disk so a cold start —
 * online or not — has the menu before any network answers. Corrupt or
 * old-schema files are ignored AND removed (they will simply be rewritten
 * by the next good fetch). Holds no chat content; the no-cloud-backup
 * rules of A0 already exclude it.
 *
 * PF1-3b: the body is stored TOGETHER with its ETag (PROTOCOL.md: "store the
 * body together with its ETag") — same schema 1, an optional `etag` key that
 * older builds simply don't see.
 */
interface CommandMenuStore {
    fun load(): StoredCommandMenu?
    fun save(menu: StoredCommandMenu)

    data class StoredCommandMenu(
        val entries: List<TelegramMenuEntry>,
        val savedAtMs: Long,
        /** PF1-3b: the strong validator of the exact stored body (verbatim,
         *  quotes included); null = none stored (pre-PF1-3b file or a 200
         *  without an ETag). */
        val etag: String? = null,
    )
}

/** A tiny JSON file beside the app's other private state. */
class FileCommandMenuStore(private val file: File) : CommandMenuStore {

    override fun load(): CommandMenuStore.StoredCommandMenu? {
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val menu = runCatching { decode(raw) }.getOrNull()
        if (menu == null) {
            // corrupt or old schema: never let a bad file wedge the menu
            runCatching { file.delete() }
            return null
        }
        return menu
    }

    override fun save(menu: CommandMenuStore.StoredCommandMenu) {
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(encode(menu))
            if (!tmp.renameTo(file)) {
                file.delete()
                check(tmp.renameTo(file)) { "atomic rename failed" }
            }
        }
    }

    companion object {
        const val SCHEMA = 1

        fun fromContext(context: Context): FileCommandMenuStore =
            FileCommandMenuStore(File(context.filesDir, "command_menu.json"))

        private fun encode(menu: CommandMenuStore.StoredCommandMenu): String {
            val entries = JsonArray(menu.entries.map { e ->
                JsonObject(
                    mapOf(
                        "name" to JsonPrimitive(e.name),
                        "description" to JsonPrimitive(e.description),
                    ),
                )
            })
            val obj = JsonObject(
                buildList {
                    add("version" to JsonPrimitive(SCHEMA))
                    add("savedAt" to JsonPrimitive(menu.savedAtMs))
                    menu.etag?.let { add("etag" to JsonPrimitive(it)) }
                    add("entries" to entries)
                }.toMap(),
            )
            return obj.toString()
        }

        private fun decode(raw: String): CommandMenuStore.StoredCommandMenu? {
            val obj = Json.parseToJsonElement(raw).jsonObject
            if (obj["version"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() != SCHEMA) return null
            val savedAt = obj["savedAt"]?.jsonPrimitive?.longOrNull ?: return null
            val etag = obj["etag"]?.jsonPrimitive?.contentOrNull // optional: schema 1 both ways
            val entries = obj["entries"]?.jsonArray?.map { el ->
                val e = el.jsonObject
                TelegramMenuEntry(
                    name = e["name"]?.jsonPrimitive?.contentOrNull ?: return null,
                    description = e["description"]?.jsonPrimitive?.contentOrNull ?: return null,
                )
            }.orEmpty()
            if (entries.isEmpty()) return null
            return CommandMenuStore.StoredCommandMenu(entries, savedAt, etag = etag)
        }
    }
}

/** Tests: an in-memory stand-in with the same semantics. */
class InMemoryCommandMenuStore : CommandMenuStore {
    private var kept: CommandMenuStore.StoredCommandMenu? = null
    override fun load(): CommandMenuStore.StoredCommandMenu? = kept
    override fun save(menu: CommandMenuStore.StoredCommandMenu) { kept = menu }
}
