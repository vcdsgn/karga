package com.karga.android.net

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * B1: stored-id keying. The wire key is `history.<stored id>`; legacy
 * runtime-keyed entries (`history.<8-hex>`, 31 of them on V's phone) are
 * never read, overwritten or deleted — read-only migration of V's data.
 */
class ChatHistoryStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newStore() = DataStoreChatHistoryStore(
        PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("history.preferences_pb") },
    )

    private fun msg(id: String, text: String) =
        ChatMessage(id = id, role = MessageRole.USER, text = text, timestamp = 1_791_000_000_000)

    @Test
    fun `history round-trips under the stored session id`() = runBlocking {
        val store = newStore()
        val stored = "20261002_012213_7ffe46"

        store.save(stored, listOf(msg("m-1", "hello"), msg("m-2", "world")))
        // a LATER runtime id (resume re-mints one every open) reads the SAME history
        assertEquals(emptyList<ChatMessage>(), store.load("e6daefa9"))
        assertEquals(listOf("hello", "world"), store.load(stored).map { it.text })

        // overwrite is whole-list (snapshot semantics)
        store.save(stored, listOf(msg("m-1", "hello")))
        assertEquals(1, store.load(stored).size)
    }

    @Test
    fun `legacy runtime-keyed entries stay untouched - read only migration`() = runBlocking {
        val file = tmp.newFile("history.preferences_pb")
        val raw = PreferenceDataStoreFactory.create(scope = scope) { file }
        val legacyKey = stringPreferencesKey("history.e6daefa9")
        raw.edit { it[legacyKey] = """[{"id":"m-1","role":"USER","text":"V's old data","timestamp":1791000000000}]""" }

        val store = DataStoreChatHistoryStore(raw)
        store.save("20261002_012213_7ffe46", listOf(msg("m-9", "new era")))

        // the legacy entry survives byte-for-byte; the stored-id key is a SEPARATE entry
        val legacy = raw.data.first()[legacyKey]
        assertTrue(legacy!!.contains("V's old data"))
        assertEquals(1, store.load("20261002_012213_7ffe46").size)
        // and clearing the NEW key never deletes legacy data either
        store.clear("20261002_012213_7ffe46")
        assertTrue(raw.data.first()[legacyKey]!!.contains("V's old data"))
        assertEquals(emptyList<ChatMessage>(), store.load("20261002_012213_7ffe46"))
    }

    @Test
    fun `key spaces never collide`() {
        assertEquals("history.20261002_012213_7ffe46", HistoryKeys.forSession("20261002_012213_7ffe46"))
        assertTrue(HistoryKeys.isLegacyRuntimeKey("history.e6daefa9"))
        assertTrue(HistoryKeys.isLegacyRuntimeKey("history.f88e7ae8"))
        assertFalse(HistoryKeys.isLegacyRuntimeKey("history.20261002_012213_7ffe46")) // hex runtime-length only
    }

    // ── E2: the cron watch mark, stored-id keyed beside the history ────

    @Test
    fun `cron watch mark round-trips under the stored session id`() = runBlocking {
        val store = newStore()
        val stored = "20261002_012213_7ffe46"

        assertNull("never baselined reads null", store.cronWatchMark(stored))
        store.saveCronWatchMark(stored, CronWatchMark(tipId = stored, count = 8, rowId = 91))
        assertEquals(CronWatchMark(tipId = stored, count = 8, rowId = 91), store.cronWatchMark(stored))

        // the mark lives beside — never inside — the history entry, and keys never collide
        store.save(stored, listOf(msg("m-1", "hello")))
        assertEquals(CronWatchMark(tipId = stored, count = 8, rowId = 91), store.cronWatchMark(stored))
        assertEquals(1, store.load(stored).size)
        assertEquals("another channel's mark is its own entry", null, store.cronWatchMark("20261003_000000_other"))
    }

    @Test
    fun `in-memory cron watch mark round-trips too`() = runBlocking {
        val store = InMemoryChatHistoryStore()
        store.saveCronWatchMark("tip", CronWatchMark(tipId = "tip", count = 3))
        assertEquals(CronWatchMark(tipId = "tip", count = 3), store.cronWatchMark("tip"))
    }

    // ── FX3 (AUD3 F4): delete-all drops the mark with its chat ─────────

    @Test
    fun `clearCronWatchMark drops only its own mark`() = runBlocking {
        val store = newStore()
        store.saveCronWatchMark("20261002_012213_7ffe46", CronWatchMark(tipId = "a", count = 8))
        store.saveCronWatchMark("20261003_000000_other", CronWatchMark(tipId = "b", count = 1))

        store.clearCronWatchMark("20261002_012213_7ffe46")

        assertNull("the cleared id's mark is gone", store.cronWatchMark("20261002_012213_7ffe46"))
        assertEquals("another chat's mark stays", CronWatchMark(tipId = "b", count = 1), store.cronWatchMark("20261003_000000_other"))
    }

    @Test
    fun `in-memory clearCronWatchMark drops only its own mark too`() = runBlocking {
        val store = InMemoryChatHistoryStore()
        store.saveCronWatchMark("a", CronWatchMark(tipId = "a", count = 1))
        store.saveCronWatchMark("b", CronWatchMark(tipId = "b", count = 2))

        store.clearCronWatchMark("a")

        assertNull(store.cronWatchMark("a"))
        assertEquals(CronWatchMark(tipId = "b", count = 2), store.cronWatchMark("b"))
    }

    // ── V1: sent-image refs persist with the row ───────────────────────

    @Test
    fun `image refs round-trip with the row`() = runBlocking {
        val store = newStore()
        val stored = "20261002_012213_7ffe46"
        val ref = com.karga.android.domain.SentImage("beach.jpg", "$stored/m-1-0.jpg")

        store.save(
            stored,
            listOf(
                msg("m-1", "what is this?").copy(attachments = listOf("beach.jpg"), images = listOf(ref)),
            ),
        )

        val row = store.load(stored).single()
        assertEquals(listOf("beach.jpg"), row.attachments)
        assertEquals(listOf(ref), row.images)
    }

    /** Pre-V1 rows carry names only — the JSON has no images field and must still load. */
    @Test
    fun `pre-V1 rows without image refs still load`() = runBlocking {
        val file = tmp.newFile("history.preferences_pb")
        val raw = PreferenceDataStoreFactory.create(scope = scope) { file }
        val legacyKey = stringPreferencesKey("history.20261001_220000_aa11bb")
        raw.edit {
            it[legacyKey] =
                """[{"id":"m-9","role":"USER","text":"V's pre-V1 row","timestamp":1791000000000,"attachments":["old.jpg"]}]"""
        }

        val row = DataStoreChatHistoryStore(raw).load("20261001_220000_aa11bb").single()

        assertEquals("V's pre-V1 row", row.text)
        assertEquals(listOf("old.jpg"), row.attachments)
        assertEquals("no image refs on old data", emptyList<com.karga.android.domain.SentImage>(), row.images)
    }

    // ── N11.1: the reference card data persists ─────────────────────

    /** A settled card with all N11.1 fields round-trips byte-for-byte in meaning. */
    @Test
    fun `n11 tool card fields round-trip`() = runBlocking {
        val store = newStore()
        val stored = "20261003_101010_n11rt"
        val card = com.karga.android.domain.ToolCall(
            id = "t-1",
            name = "terminal",
            emoji = "💻",
            title = "Shell",
            command = "adb devices",
            done = true,
            beforeSegment = 1,
            tone = com.karga.android.domain.ToolTone.TERMINAL,
            labelPending = "Running command",
            labelDone = "Ran command",
            status = com.karga.android.domain.ToolStatus.ERROR,
            durationS = 0.1,
            summary = "exit 127",
            countLabel = null,
            inlineDiff = null,
            stdout = "adb: command not found",
            stderr = null,
            exitCode = 127L,
            terminalCommand = "adb devices",
            searchQuery = null,
            searchHits = listOf(com.karga.android.domain.ToolMeta.SearchHit("t", "https://x", "s")),
            imageUrl = null,
            todoSnapshot = listOf(com.karga.android.domain.ToolCall.TodoItem("step", "pending")),
            riskNote = "injection warning",
            errorText = "bash: adb: command not found",
        )
        store.save(
            stored,
            listOf(
                ChatMessage(
                    id = "m-1",
                    role = MessageRole.ASSISTANT,
                    text = "done",
                    timestamp = 1_791_000_000_000,
                    tools = listOf(card),
                ),
            ),
        )
        val round = store.load(stored).single().tools.single()

        assertEquals(card, round)
    }

    /** N11.3: the busy-ack line, the reaction, the thinking duration and the wire row id. */
    @Test
    fun `n11_3 turn extras round-trip`() = runBlocking {
        val store = newStore()
        val stored = "20261003_101010_n113rt"
        val extras =
            listOf(
                ChatMessage(
                    id = "m-u",
                    role = MessageRole.USER,
                    text = "fix the logs",
                    timestamp = 1_791_000_000_000,
                    busyAck = "⏳ Queued for the next turn. I'll respond once the current task finishes.",
                    reaction = "👍",
                    wireRowId = 41,
                ),
                ChatMessage(
                    id = "m-a",
                    role = MessageRole.ASSISTANT,
                    text = "done",
                    timestamp = 1_791_000_001_000,
                    reasoning = "checking the journal first",
                    reasoningMs = 12_300,
                ),
            )
        store.save(stored, extras)

        val round = store.load(stored)
        assertEquals(extras, round)
    }

    /** N11.3: pre-N11.3 rows (no extras) still load with defaults. */
    @Test
    fun `pre-N11_3 rows still load with default extras`() = runBlocking {
        val file = tmp.newFile("history.preferences_pb")
        val raw = PreferenceDataStoreFactory.create(scope = scope) { file }
        val legacyKey = stringPreferencesKey("history.20261003_230000_preN113")
        raw.edit {
            it[legacyKey] =
                """[{"id":"m-1","role":"USER","text":"hi","timestamp":1791000000000}]"""
        }

        val row = DataStoreChatHistoryStore(raw).load("20261003_230000_preN113").single()
        assertEquals("", row.busyAck)
        assertEquals("", row.reaction)
        assertEquals(0L, row.reasoningMs)
        assertEquals(null, row.wireRowId)
        // the N11.4 defaults
        assertEquals("", row.usageModel)
        assertEquals(0L, row.usageTokens)
        assertEquals(0L, row.turnMs)
        assertEquals(false, row.retryable)
    }

    /** N11.4 (5.4/5.9): usage + retry round-trip; the footer setting persists as a flag. */
    @Test
    fun `n11_4 usage and retry round-trip and the flag persists`() = runBlocking {
        val store = newStore()
        val stored = "20261007_120000_n114rt"
        store.save(
            stored,
            listOf(
                ChatMessage(
                    id = "m-a",
                    role = MessageRole.ASSISTANT,
                    text = "done",
                    timestamp = 1_791_000_000_000,
                    usageModel = "opus-5.5",
                    usageTokens = 4_200,
                    turnMs = 18_000,
                ),
                ChatMessage(
                    id = "m-e",
                    role = MessageRole.SYSTEM,
                    text = "rate limit reached",
                    timestamp = 1_791_000_001_000,
                    localOnly = true,
                    retryable = true,
                ),
            ),
        )
        val round = store.load(stored)
        assertEquals("opus-5.5", round[0].usageModel)
        assertEquals(4_200L, round[0].usageTokens)
        assertEquals(18_000L, round[0].turnMs)
        assertEquals(true, round[1].retryable)

        store.setFlag("usage_footer", "true")
        assertEquals("true", store.flag("usage_footer"))
    }

    /**
     * X1-A: the snapshot and the watermark of what it covers are one write — a
     * thread paired with a watermark it does not contain would let a later open
     * skip the seed and lose the difference.
     */
    @Test
    fun `the watermark rides the snapshot write`() = runBlocking {
        val store = newStore()
        val stored = "20261002_012213_7ffe46"

        store.save(stored, listOf(msg("m-1", "hello")), CacheWatermark("e6daefa9", 41))
        assertEquals(CacheWatermark("e6daefa9", 41), store.watermark(stored))

        // a snapshot saved without proof clears it — never a stale watermark on new content
        store.save(stored, listOf(msg("m-1", "hello"), msg("m-2", "world")))
        assertNull(store.watermark(stored))

        store.save(stored, listOf(msg("m-1", "hello")), CacheWatermark("e6daefa9", 44))
        store.clear(stored)
        assertNull("clearing a chat drops its watermark too", store.watermark(stored))
        assertNull(store.watermark("20260101_000000_nope"))
    }

    /** Pre-N11 tool rows (id/name/emoji/title/command/done only) load with the new defaults. */
    @Test
    fun `pre-N11 tool rows still load with defaults`() = runBlocking {
        val file = tmp.newFile("history.preferences_pb")
        val raw = PreferenceDataStoreFactory.create(scope = scope) { file }
        val legacyKey = stringPreferencesKey("history.20261002_230000_preN11")
        raw.edit {
            it[legacyKey] =
                """[{"id":"m-1","role":"ASSISTANT","text":"ok","timestamp":1791000000000,"tools":[{"id":"t-7","name":"terminal","emoji":"💻","title":"Shell","command":"ls","done":true,"beforeSegment":0}]}]"""
        }

        val tool = DataStoreChatHistoryStore(raw).load("20261002_230000_preN11").single().tools.single()

        assertEquals("terminal", tool.name)
        assertTrue(tool.done)
        // the N11.1 defaults: settled, default tone, empty labels — the renderer falls back to title
        assertEquals(com.karga.android.domain.ToolStatus.SUCCESS, tool.status)
        assertEquals(com.karga.android.domain.ToolTone.DEFAULT, tool.tone)
        assertEquals("", tool.labelDone)
        assertEquals("", tool.errorText)
        assertEquals(emptyList<com.karga.android.domain.ToolCall.TodoItem>(), tool.todoSnapshot)
    }
}
