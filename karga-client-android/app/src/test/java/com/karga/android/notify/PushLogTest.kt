package com.karga.android.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * N14.1 (R4f §5): the content-free push log — a 50-entry ring buffer that
 * survives process death, tolerates corruption, and shares as plain text.
 * No message content, no tokens: exactly four fields per event.
 */
class PushLogTest {

    private fun dir(): File = Files.createTempDirectory("pushlog").toFile()

    private fun entry(i: Int, reason: String = "wake window opened (doorbell)") =
        PushLogEntry(1_700_000_000_000L + i, "DOORBELL", "opened", reason)

    @Test
    fun `ring keeps the last 50 - the oldest events drop`() {
        val store = FilePushLogStore(File(dir(), "push-log.tsv"))
        repeat(60) { store.append(entry(it)) }
        val read = store.read()
        assertEquals(PushLog.MAX_ENTRIES, read.size)
        assertEquals("the newest survives", 59L, read.last().timeMs - 1_700_000_000_000L)
        assertEquals("the oldest is gone", 10L, read.first().timeMs - 1_700_000_000_000L)
    }

    @Test
    fun `survives process death - a new store instance reads what the old one wrote`() {
        val file = File(dir(), "push-log.tsv")
        FilePushLogStore(file).apply {
            append(entry(1, reason = "foreground — the live socket carries everything"))
            append(PushLogEntry(1_700_000_000_500L, "FALLBACK", "ignored", "no paired config"))
        }
        val reborn = FilePushLogStore(file).read() // a fresh process, same file
        assertEquals(2, reborn.size)
        assertEquals("DOORBELL", reborn[0].trigger)
        assertEquals("FALLBACK", reborn[1].trigger)
        assertEquals("ignored", reborn[1].outcome)
        assertEquals("no paired config", reborn[1].reason)
    }

    @Test
    fun `a corrupt line is skipped and the file heals on the next append`() {
        val file = File(dir(), "push-log.tsv")
        FilePushLogStore(file).append(entry(1))
        file.appendText("garbage without tabs\n{\"maybe\":\"json\"}\n")
        FilePushLogStore(file).append(entry(2)) // the rewrite drops the corrupt lines
        val read = FilePushLogStore(file).read()
        assertEquals(listOf(1L, 2L), read.map { it.timeMs - 1_700_000_000_000L })
        assertEquals(2, file.readLines().size)
    }

    @Test
    fun `entries are content-free - four fields exactly, schema pinned`() {
        val line = PushLog.encode(entry(0, reason = "wake window opened (doorbell)"))
        assertEquals("four tab-separated fields, nothing else", 4, line.split('\t').size)
        assertEquals(entry(0), PushLog.decode(line))
        assertNull("a 5th field is rejected", PushLog.decode(line + "\tsecret"))
        assertNull("a non-numeric time is rejected", PushLog.decode("soon\tDOORBELL\topened\tr"))
    }

    @Test
    fun `reasons with tabs and newlines stay one line`() {
        val messy = "reason with\ttab\nand newline\rreturn"
        val e = PushLogEntry(1L, "SERVICE_RESTART", "fgs-rejected", messy)
        val decoded = PushLog.decode(PushLog.encode(e))!!
        assertEquals("round-trips as the sanitized reason", e.copy(reason = PushLog.sanitize(messy)), decoded)
        assertTrue(decoded.reason.contains('\t').not() && decoded.reason.contains('\n').not())
    }

    @Test
    fun `share text is plain lines, newest first, with a header`() {
        val store = FilePushLogStore(File(dir(), "push-log.tsv"))
        store.append(PushLogEntry(1L, "DOORBELL", "ignored", "foreground — the live socket carries everything"))
        store.append(PushLogEntry(2L, "DOORBELL", "opened", "wake window opened (doorbell)"))
        val text = PushLog.formatShare(store.read())
        val lines = text.trim().lines()
        assertEquals("header + one line per event", 3, lines.size)
        assertTrue(lines[0].startsWith("Karga push log"))
        assertTrue("newest first", lines[1].contains("opened") && lines[2].contains("ignored"))
        assertTrue("timestamps are UTC ISO", lines[1].contains("T") && lines[1].contains("Z"))
    }
}
