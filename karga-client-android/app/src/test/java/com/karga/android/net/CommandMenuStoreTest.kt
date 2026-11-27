package com.karga.android.net

import com.karga.android.domain.TelegramMenuEntry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * C3: the menu's on-disk snapshot — round-trip, atomic write, and a corrupt
 * or old-schema file is ignored AND removed so the next good fetch rewrites it.
 */
class CommandMenuStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val entries = listOf(
        TelegramMenuEntry("help", "Show available commands"),
        TelegramMenuEntry("model", "Switch model"),
    )

    private fun newStore(): Pair<FileCommandMenuStore, File> {
        val dir = tmp.newFolder("menu")
        val file = File(dir, "command_menu.json")
        return FileCommandMenuStore(file) to file
    }

    @Test
    fun `the last good payload round-trips with its timestamp`() {
        val (store, _) = newStore()
        store.save(CommandMenuStore.StoredCommandMenu(entries, savedAtMs = 1_791_000_000_000))
        val loaded = store.load()!!
        assertEquals(entries, loaded.entries)
        assertEquals(1_791_000_000_000L, loaded.savedAtMs)
    }

    @Test
    fun `a corrupt file is ignored and removed`() {
        val (store, file) = newStore()
        file.writeText("{ not json at all")

        assertNull(store.load())
        assertTrue("the corrupt file is gone", !file.exists())
    }

    @Test
    fun `an old-schema file is ignored and removed`() {
        val (store, file) = newStore()
        // version 2 from some future build: this one cannot read it
        file.writeText("""{"version":2,"savedAt":1791000000000,"entries":[{"name":"help","description":"d"}]}""")

        assertNull(store.load())
        assertTrue(!file.exists())
    }

    @Test
    fun `a versionless or empty-entries file is refused too`() {
        val (store, file) = newStore()
        file.writeText("""{"savedAt":1791000000000,"entries":[{"name":"help","description":"d"}]}""")
        assertNull("no version: not ours", store.load())
        assertTrue(!file.exists())

        file.writeText("""{"version":1,"savedAt":1791000000000,"entries":[]}""")
        assertNull("an empty entries list is not a menu", store.load())
        assertTrue(!file.exists())
    }

    @Test
    fun `a missing file simply loads null`() {
        val (store, _) = newStore()
        assertNull(store.load())
    }

    @Test
    fun `saving leaves no temp file behind`() {
        val (store, file) = newStore()
        store.save(CommandMenuStore.StoredCommandMenu(entries, savedAtMs = 5))
        val dir = file.parentFile!!
        assertEquals("only the payload file remains", listOf("command_menu.json"), dir.list()!!.toList())
    }

    // ── PF1-3b: the validator persists beside the body (PROTOCOL.md: "store
    //    the body together with its ETag") ──

    @Test
    fun `the etag round-trips beside the entries`() {
        val (store, _) = newStore()
        val etag = "\"0f1e2d3c4b5a69788796a5b4c3d2e1f0\""
        store.save(CommandMenuStore.StoredCommandMenu(entries, savedAtMs = 7, etag = etag))
        val loaded = store.load()!!
        assertEquals(etag, loaded.etag)
        assertEquals(entries, loaded.entries)
    }

    @Test
    fun `a pre-PF1-3b schema-1 file without an etag still loads - validator null`() {
        val (store, file) = newStore()
        // the exact shape an older build wrote: same version, no etag key
        file.writeText(
            """{"version":1,"savedAt":1791000000000,"entries":[""" +
                """{"name":"help","description":"d"},{"name":"model","description":"d"}]}""",
        )
        val loaded = store.load()!!
        assertNull("no validator stored by an older build", loaded.etag)
        assertEquals(2, loaded.entries.size)
    }
}
