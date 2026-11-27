package com.karga.android.net

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private val Context.chatHistoryDataStore: DataStore<Preferences> by preferencesDataStore(name = "chat_history")

/**
 * On-device chat history (A17: "every time I close the application the
 * entire chat history is gone"). Rendering source of truth: cold open
 * paints instantly from here; the backend sync (session.resume's full
 * seed + the watermark events.since replay on reconnects) heals gaps.
 *
 * Persistence points are the DURABLE transitions (message added, acked,
 * errored, finalized) — delta chatter is intentionally not written.
 *
 * X1-A (HQ4-09): the JSON encode/decode runs on [Dispatchers.Default] —
 * whole-thread work (measured 0.22–0.54 ms, growing with the thread) with no
 * business on the UI thread at cold open or chat switch.
 */
/**
 * The key contract (B1): the session key IS the STORED session id
 * (e.g. `20261002_012213_7ffe46`) — the durable identity that survives
 * app restarts and gateway restarts. It is NEVER the runtime ui_session
 * id (the 8-hex id every `session.resume`/`create` re-mints): keying by
 * runtime id split V's history across 31 keys and lost it on reopen.
 * Wire keys through [HistoryKeys]; legacy runtime-keyed entries are left
 * untouched (read-only migration — V's data).
 */
interface ChatHistoryStore {

    /** N11.4 (5.9): tiny persisted string flags (e.g. the usage-footer setting)
     *  in the history store's own DataStore — null when never written. */
    suspend fun flag(key: String): String? = null

    suspend fun setFlag(key: String, value: String) {}

    /**
     * N13 (Fix 3): the typed read. A corrupt/undecodable cached entry is
     * [HistoryLoad.Unreadable] — the render paths paint a visible "saved
     * copy unreadable" line for it, never a silent "no history" — while
     * non-render lanes (cron dedupe) keep the lenient [load].
     */
    suspend fun loadChecked(sessionKey: String): HistoryLoad

    suspend fun load(sessionKey: String): List<ChatMessage> =
        (loadChecked(sessionKey) as? HistoryLoad.Ok)?.messages ?: emptyList()

    /**
     * X1-A: the snapshot and the [CacheWatermark] proving what it covers are ONE
     * write — a thread stored against a watermark it does not contain would let a
     * later open skip the seed and lose the difference. Passing null (any caller
     * that has no proof) clears the mark, so the next open owes the full seed.
     */
    suspend fun save(sessionKey: String, messages: List<ChatMessage>, watermark: CacheWatermark? = null)

    /** X1-A: what the stored snapshot covers; null when it never recorded one. */
    suspend fun watermark(sessionKey: String): CacheWatermark? = null

    suspend fun clear(sessionKey: String)

    /** E1 one-time purge: every stored session key under the cache (stored-id and legacy runtime-keyed alike). */
    suspend fun sessionKeys(): List<String>

    /** E1 one-time purge: drop every history entry; returns how many were removed. */
    suspend fun clearAllHistory(): Int

    /** E1 one-time purge's migration flag — lives beside the entries it guards. */
    suspend fun historyCleanupDone(): Boolean

    suspend fun markHistoryCleanupDone()

    /**
     * E2 — the cron watcher's last-seen mark, stored-id keyed beside the cron
     * channel's own history entry (same store, same lifecycle). Null = never baselined.
     */
    suspend fun cronWatchMark(storedSessionId: String): CronWatchMark?

    /** E2 — persist the watch mark (tip id, count, row-id anchor). */
    suspend fun saveCronWatchMark(storedSessionId: String, mark: CronWatchMark)

    /**
     * FX3 (AUD3 F4): drop one chat's watch mark — delete-all clears every
     * deleted id's local trace, and an orphaned mark would re-baseline a
     * re-created id against stale counts. The bot-chat mark never rides
     * this (the cron channel is never a delete target); it exists so the
     * wipe is complete, not selective.
     */
    suspend fun clearCronWatchMark(storedSessionId: String)
}

/** N13 (Fix 3): one cached history read — the rows, or the reason they cannot render. */
sealed interface HistoryLoad {
    data class Ok(val messages: List<ChatMessage>) : HistoryLoad

    /** The entry exists but does not decode (corrupt write, evolved format). */
    data class Unreadable(val reason: String) : HistoryLoad
}

/** DataStore wire format for one session's history: `history.<stored id>`. */
object HistoryKeys {
    fun forSession(storedSessionId: String): String = "history.$storedSessionId"

    /** X1-A: the snapshot's watermark lives beside it, same key space. */
    fun watermarkFor(storedSessionId: String): String = "historywm.$storedSessionId"

    /** Runtime ids are 8-hex; stored ids are `YYYYMMDD_HHMMSS_hex`. The two key spaces never collide. */
    fun isLegacyRuntimeKey(key: String): Boolean =
        key.removePrefix("history.").length == 8 && key.removePrefix("history.").all { it.isDigit() || it in 'a'..'f' }
}

/** In-memory [ChatHistoryStore] — tests. */
class InMemoryChatHistoryStore : ChatHistoryStore {
    private val flags = java.util.concurrent.ConcurrentHashMap<String, String>()

    override suspend fun flag(key: String): String? = flags[key]

    override suspend fun setFlag(key: String, value: String) {
        flags[key] = value
    }

    private val map = mutableMapOf<String, List<ChatMessage>>()
    private val marks = mutableMapOf<String, CacheWatermark>()
    private var cleanupDone = false
    private val watchMarks = mutableMapOf<String, CronWatchMark>()

    override suspend fun loadChecked(sessionKey: String): HistoryLoad =
        HistoryLoad.Ok(map[sessionKey].orEmpty())

    override suspend fun save(sessionKey: String, messages: List<ChatMessage>, watermark: CacheWatermark?) {
        map[sessionKey] = messages.toList()
        if (watermark == null) marks.remove(sessionKey) else marks[sessionKey] = watermark
    }

    override suspend fun watermark(sessionKey: String): CacheWatermark? = marks[sessionKey]

    override suspend fun clear(sessionKey: String) {
        map.remove(sessionKey)
        marks.remove(sessionKey)
    }

    override suspend fun sessionKeys(): List<String> = map.keys.toList()

    override suspend fun clearAllHistory(): Int {
        val removed = map.size
        map.clear()
        marks.clear()
        watchMarks.clear()
        return removed
    }

    override suspend fun historyCleanupDone(): Boolean = cleanupDone

    override suspend fun markHistoryCleanupDone() {
        cleanupDone = true
    }

    override suspend fun cronWatchMark(storedSessionId: String): CronWatchMark? = watchMarks[storedSessionId]

    override suspend fun saveCronWatchMark(storedSessionId: String, mark: CronWatchMark) {
        watchMarks[storedSessionId] = mark
    }

    override suspend fun clearCronWatchMark(storedSessionId: String) {
        watchMarks.remove(storedSessionId)
    }
}

/** DataStore-backed [ChatHistoryStore]: one JSON array per session key. */
class DataStoreChatHistoryStore(private val store: DataStore<Preferences>) : ChatHistoryStore {
    override suspend fun flag(key: String): String? = store.data.first()[stringPreferencesKey("flag.$key")]

    override suspend fun setFlag(key: String, value: String) {
        store.edit { it[stringPreferencesKey("flag.$key")] = value }
    }


    override suspend fun loadChecked(sessionKey: String): HistoryLoad {
        val raw = store.data.first()[keyFor(sessionKey)] ?: return HistoryLoad.Ok(emptyList())
        return runCatching {
            // HQ4-09: the decode is whole-thread JSON work; keep it off the caller's thread.
            withContext(Dispatchers.Default) {
                HistoryLoad.Ok(json.decodeFromString(ListSerializer(EntryDto.serializer()), raw).map { it.toMessage() })
            }
        }.getOrElse { e ->
            // N13 (Fix 3): a corrupt entry is UNREADABLE, not empty — the paint
            // paths surface it; nothing overwrites the entry until a healthy
            // seed reconciles over it.
            HistoryLoad.Unreadable(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * X1-A: one `edit` writes the snapshot and the [CacheWatermark] proving what it
     * covers, so a thread can never be stored against a watermark it does not
     * contain (that pair would let a later open skip the seed and lose the
     * difference). HQ4-09: the encode runs on [Dispatchers.Default].
     */
    override suspend fun save(sessionKey: String, messages: List<ChatMessage>, watermark: CacheWatermark?) {
        val payload = withContext(Dispatchers.Default) {
            json.encodeToString(ListSerializer(EntryDto.serializer()), messages.map { EntryDto.from(it) })
        }
        val mark = watermark?.let { json.encodeToString(CacheWatermark.serializer(), it) }
        store.edit {
            it[keyFor(sessionKey)] = payload
            val wmKey = watermarkKeyFor(sessionKey)
            if (mark == null) it.remove(wmKey) else it[wmKey] = mark
        }
    }

    override suspend fun watermark(sessionKey: String): CacheWatermark? {
        val raw = store.data.first()[watermarkKeyFor(sessionKey)] ?: return null
        return runCatching { json.decodeFromString(CacheWatermark.serializer(), raw) }.getOrNull()
    }

    override suspend fun clear(sessionKey: String) {
        store.edit {
            it.remove(keyFor(sessionKey))
            it.remove(watermarkKeyFor(sessionKey))
        }
    }

    override suspend fun sessionKeys(): List<String> =
        store.data.first().asMap().keys
            .filter { it.name.startsWith("history.") }
            .map { it.name.removePrefix("history.") }

    override suspend fun clearAllHistory(): Int {
        val all = store.data.first().asMap().keys
        val keys = all.filter { it.name.startsWith("history.") }
        if (keys.isEmpty()) return 0
        // X1-A: the per-chat watermarks go with the threads they describe.
        val marks = all.filter { it.name.startsWith("historywm.") }
        store.edit { prefs -> (keys + marks).forEach { prefs.remove(it) } }
        return keys.size
    }

    override suspend fun historyCleanupDone(): Boolean =
        store.data.first()[CLEANUP_FLAG_KEY] == true

    override suspend fun markHistoryCleanupDone() {
        store.edit { it[CLEANUP_FLAG_KEY] = true }
    }

    override suspend fun cronWatchMark(storedSessionId: String): CronWatchMark? {
        val raw = store.data.first()[watchMarkKeyFor(storedSessionId)] ?: return null
        return runCatching { json.decodeFromString(CronWatchMark.serializer(), raw) }.getOrNull()
    }

    override suspend fun saveCronWatchMark(storedSessionId: String, mark: CronWatchMark) {
        store.edit { it[watchMarkKeyFor(storedSessionId)] = json.encodeToString(CronWatchMark.serializer(), mark) }
    }

    override suspend fun clearCronWatchMark(storedSessionId: String) {
        store.edit { it.remove(watchMarkKeyFor(storedSessionId)) }
    }

    @Serializable
    private data class EntryDto(
        val id: String,
        val role: String,
        val text: String,
        val timestamp: Long,
        val pending: Boolean = false,
        val reasoning: String = "",
        val streaming: Boolean = false,
        val error: String? = null,
        val attachments: List<String> = emptyList(),
        /** V1: local sent-image refs — absent on every pre-V1 row (default empty), so old data still loads. */
        val images: List<ImageDto> = emptyList(),
        /** N15: local sent-file refs — same default-empty shape, so pre-N15 rows still load. */
        val files: List<FileDto> = emptyList(),
        val tools: List<ToolDto> = emptyList(),
        /** N7: the row's text in arrival-order segments (concatenation === text);
        *  absent on pre-N7 rows, which render as one text block under the cards. */
        val textSegments: List<String> = emptyList(),
        val interim: String = "",
        /** N10: the interim line's arrival boundary; -1 on pre-N10 rows (their stale line never renders). */
        val interimBeforeSegment: Int = -1,
        /** B1: client-only row (the Stop notice) — survives reconciles scoped to its stored session. */
        val localOnly: Boolean = false,
        // ── N11.3: the busy-ack line, the reaction, the thinking duration, the wire row id ──
        val busyAck: String = "",
        val reaction: String = "",
        val reasoningMs: Long = 0,
        val wireRowId: Long? = null,
        // ── N11.4: the turn usage + the error row's retry flag ──
        val usageModel: String = "",
        val usageTokens: Long = 0,
        val turnMs: Long = 0,
        val retryable: Boolean = false,
        /** D2: the turn ended by interruption — the kept partial takes no meta line. */
        val interrupted: Boolean = false,
        /** N17: the designed guard-notice row (model-switch confirm prose). */
        val guardNotice: Boolean = false,
    ) {
        fun toMessage() = ChatMessage(
            id = id,
            role = runCatching { MessageRole.valueOf(role.uppercase()) }.getOrDefault(MessageRole.SYSTEM),
            text = text,
            timestamp = timestamp,
            pending = pending,
            reasoning = reasoning,
            streaming = false, // never restore mid-stream state
            error = error,
            attachments = attachments,
            images = images.map { it.toImage() },
            files = files.map { it.toFile() },
            tools = tools.map { it.toTool() },
            textSegments = textSegments,
            interim = interim,
            interimBeforeSegment = interimBeforeSegment,
            localOnly = localOnly,
            busyAck = busyAck,
            reaction = reaction,
            reasoningMs = reasoningMs,
            wireRowId = wireRowId,
            usageModel = usageModel,
            usageTokens = usageTokens,
            turnMs = turnMs,
            retryable = retryable,
            interrupted = interrupted,
            guardNotice = guardNotice,
        )

        companion object {
            fun from(m: ChatMessage) = EntryDto(
                id = m.id,
                role = m.role.name,
                text = m.text,
                timestamp = m.timestamp,
                pending = m.pending,
                reasoning = m.reasoning,
                streaming = false,
                error = m.error,
                attachments = m.attachments,
                images = m.images.map { ImageDto.from(it) },
                files = m.files.map { FileDto.from(it) },
                tools = m.tools.map { ToolDto.from(it) },
                textSegments = m.textSegments,
                interim = m.interim,
                interimBeforeSegment = m.interimBeforeSegment,
                localOnly = m.localOnly,
                busyAck = m.busyAck,
                reaction = m.reaction,
                reasoningMs = m.reasoningMs,
                wireRowId = m.wireRowId,
                usageModel = m.usageModel,
                usageTokens = m.usageTokens,
                turnMs = m.turnMs,
                retryable = m.retryable,
                interrupted = m.interrupted,
                guardNotice = m.guardNotice,
            )
        }
    }

    /** V1: the persisted sent-image reference — a name plus the store-relative path. */
    @Serializable
    private data class ImageDto(
        val name: String,
        val path: String,
    ) {
        fun toImage() = com.karga.android.domain.SentImage(name = name, path = path)

        companion object {
            fun from(i: com.karga.android.domain.SentImage) = ImageDto(name = i.name, path = i.path)
        }
    }

    /** N15: the persisted sent-file reference — name, store-relative path, size (for the 6.2 card). */
    @Serializable
    private data class FileDto(
        val name: String,
        val path: String,
        val sizeBytes: Long = 0,
    ) {
        fun toFile() = com.karga.android.domain.SentFile(name = name, path = path, sizeBytes = sizeBytes)

        companion object {
            fun from(f: com.karga.android.domain.SentFile) = FileDto(name = f.name, path = f.path, sizeBytes = f.sizeBytes)
        }
    }

    @Serializable
    private data class ToolDto(
        val id: String,
        val name: String,
        val emoji: String,
        val title: String,
        val command: String,
        val done: Boolean = true,
        /** N7: which text segment this card renders before; pre-N7 rows default 0 (above all text). */
        val beforeSegment: Int = 0,
        // ── N11.1: the reference card data; absent on every pre-N11 row (defaults), so old data still loads ──
        val tone: String = "DEFAULT",
        val labelPending: String = "",
        val labelDone: String = "",
        val status: String = "SUCCESS",
        val durationS: Double? = null,
        val summary: String? = null,
        val countLabel: String? = null,
        val inlineDiff: String? = null,
        val stdout: String? = null,
        val stderr: String? = null,
        val exitCode: Long? = null,
        val terminalCommand: String? = null,
        val searchQuery: String? = null,
        val searchHits: List<SearchHitDto> = emptyList(),
        val fileHits: List<String> = emptyList(),
        val imageUrl: String? = null,
        val todoSnapshot: List<TodoItemDto> = emptyList(),
        val riskNote: String? = null,
        val errorText: String = "",
        val argPath: String? = null,
        val argUrls: List<String> = emptyList(),
    ) {
        fun toTool() = com.karga.android.domain.ToolCall(
            id, name, emoji, title, command,
            done = true,
            beforeSegment = beforeSegment,
            tone = runCatching { com.karga.android.domain.ToolTone.valueOf(tone) }.getOrDefault(com.karga.android.domain.ToolTone.DEFAULT),
            labelPending = labelPending,
            labelDone = labelDone,
            status = runCatching { com.karga.android.domain.ToolStatus.valueOf(status) }.getOrDefault(com.karga.android.domain.ToolStatus.SUCCESS),
            durationS = durationS,
            summary = summary,
            countLabel = countLabel,
            inlineDiff = inlineDiff,
            stdout = stdout,
            stderr = stderr,
            exitCode = exitCode,
            terminalCommand = terminalCommand,
            searchQuery = searchQuery,
            searchHits = searchHits.map { it.toHit() },
            fileHits = fileHits,
            imageUrl = imageUrl,
            todoSnapshot = todoSnapshot.map { it.toItem() },
            riskNote = riskNote,
            errorText = errorText,
            argPath = argPath,
            argUrls = argUrls,
        )

        companion object {
            fun from(t: com.karga.android.domain.ToolCall) = ToolDto(
                t.id, t.name, t.emoji, t.title, t.command, t.done, t.beforeSegment,
                tone = t.tone.name,
                labelPending = t.labelPending,
                labelDone = t.labelDone,
                status = t.status.name,
                durationS = t.durationS,
                summary = t.summary,
                countLabel = t.countLabel,
                inlineDiff = t.inlineDiff,
                stdout = t.stdout,
                stderr = t.stderr,
                exitCode = t.exitCode,
                terminalCommand = t.terminalCommand,
                searchQuery = t.searchQuery,
                searchHits = t.searchHits.map { SearchHitDto.from(it) },
                fileHits = t.fileHits,
                imageUrl = t.imageUrl,
                todoSnapshot = t.todoSnapshot.map { TodoItemDto.from(it) },
                riskNote = t.riskNote,
                errorText = t.errorText,
                argPath = t.argPath,
                argUrls = t.argUrls,
            )
        }
    }

    /** N11.1: a web-search hit row (Desktop SearchResultRow). */
    @Serializable
    private data class SearchHitDto(val title: String, val url: String, val snippet: String) {
        fun toHit() = com.karga.android.domain.ToolMeta.SearchHit(title, url, snippet)

        companion object {
            fun from(h: com.karga.android.domain.ToolMeta.SearchHit) = SearchHitDto(h.title, h.url, h.snippet)
        }
    }

    /** N11.1: one todo row (reference 3.14). */
    @Serializable
    private data class TodoItemDto(val content: String, val state: String) {
        fun toItem() = com.karga.android.domain.ToolCall.TodoItem(content, state)

        companion object {
            fun from(i: com.karga.android.domain.ToolCall.TodoItem) = TodoItemDto(i.content, i.state)
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        private val CLEANUP_FLAG_KEY = booleanPreferencesKey("e1_history_cleanup_done")

        private fun keyFor(sessionKey: String) = stringPreferencesKey(HistoryKeys.forSession(sessionKey))

        /** E2: the watch mark lives beside the history entry, same key space (`cronwatch.<stored id>`). */
        private fun watchMarkKeyFor(storedSessionId: String) =
            stringPreferencesKey("cronwatch.$storedSessionId")

        /** X1-A: the snapshot's watermark, same key space (`historywm.<stored id>`). */
        private fun watermarkKeyFor(storedSessionId: String) =
            stringPreferencesKey(HistoryKeys.watermarkFor(storedSessionId))

        fun fromContext(context: Context): DataStoreChatHistoryStore =
            DataStoreChatHistoryStore(context.applicationContext.chatHistoryDataStore)
    }
}
