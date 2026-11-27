package com.karga.android.net

import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 one-time history purge (V approved): every `history.*` entry — including
 * the 31 legacy runtime-keyed ones — and the last-session pointer go; pairing,
 * device key, STT config and settings live in OTHER stores and are never
 * opened. Runs exactly once. Logs counts only.
 */
class HistoryCleanupTest {

    private fun msg(id: String) = ChatMessage(id = id, role = MessageRole.USER, text = "x", timestamp = 0)

    @Test
    fun `purges stored-id and legacy runtime-keyed history plus the pointer, once`() = runTest {
        val history = InMemoryChatHistoryStore()
        history.save("20261001_120000_ab12cd", listOf(msg("m-1"))) // B1 stored-id key
        history.save("20260901_101808_4a41bd", listOf(msg("m-2")))
        repeat(31) { i -> history.save("%08x".format(0xa0000000 + i), listOf(msg("legacy-$i"))) } // the 31 old runtime keys
        val sessionStore = InMemorySessionStore()
        sessionStore.save(SessionStore.OwnSession("20261001_120000_ab12cd", "rt-1", "old chat"))
        val logged = mutableListOf<String>()

        val ran = HistoryCleanup.runOnce(history, sessionStore) { logged += it }

        assertTrue(ran)
        assertTrue("all history keys gone", history.sessionKeys().isEmpty())
        assertEquals("pointer cleared", null, sessionStore.own())
        assertEquals(1, logged.size)
        // counts only — no message text on the log line
        assertTrue(logged[0].contains("removed=33"))
        assertTrue(logged[0].contains("legacy runtime-keyed=31"))
        assertFalse(logged[0].contains("legacy-"))

        // second launch: the flag holds, nothing to do
        history.save("20261003_090000_newkey", listOf(msg("fresh")))
        val ranAgain = HistoryCleanup.runOnce(history, sessionStore) { logged += it }
        assertFalse(ranAgain)
        assertEquals("the new key survives the flag", 1, history.sessionKeys().size)
        assertEquals(1, logged.size)
    }

    @Test
    fun `an empty cache still plants the flag`() = runTest {
        val history = InMemoryChatHistoryStore()
        val sessionStore = InMemorySessionStore()
        assertTrue(HistoryCleanup.runOnce(history, sessionStore))
        assertFalse(HistoryCleanup.runOnce(history, sessionStore))
        assertTrue(history.historyCleanupDone())
    }

    @Test
    fun `the legacy-key detector sees 8-hex runtime ids only`() {
        assertTrue(HistoryKeys.isLegacyRuntimeKey("history.deadbeef"))
        assertFalse(HistoryKeys.isLegacyRuntimeKey("history.20260901_101808_4a41bd"))
        assertFalse(HistoryKeys.isLegacyRuntimeKey("history.zzzzzzzz"))
    }

    /** V1: the sent-image folder is history too — the purge removes it with the rows. */
    @Test
    fun `the purge also removes the sent-image store`() = runTest {
        val history = InMemoryChatHistoryStore()
        val sessionStore = InMemorySessionStore()
        val images = InMemorySentImageStore()
        images.save("20261001_120000_ab12cd", "m-1", 0, byteArrayOf(1), "a.jpg")
        images.save("20261002_130000_ff0033", "m-2", 0, byteArrayOf(2), "b.jpg")
        val logged = mutableListOf<String>()

        val ran = HistoryCleanup.runOnce(history, sessionStore, images = images) { logged += it }

        assertTrue(ran)
        assertNull("every chat's images went", images.read("20261001_120000_ab12cd/m-1-0.jpg"))
        assertNull(images.read("20261002_130000_ff0033/m-2-0.jpg"))
        assertTrue(logged[0].contains("image folders="))
    }
}
