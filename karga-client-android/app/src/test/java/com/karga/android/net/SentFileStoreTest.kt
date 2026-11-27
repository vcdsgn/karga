package com.karga.android.net

import com.karga.android.domain.SentFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * N15: the sent-file store — the V1 sent-image contract, one directory per
 * message with the file under its own (sanitized) name, a chat's files die
 * with that chat's directory, and ids that could escape the layout are
 * refused.
 */
class SentFileStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `save and read round-trip under the session and message key`() = runBlocking {
        val root = tmp.newFolder("sent_files")
        val store = FileSentFileStore(root)
        val bytes = byteArrayOf(1, 2, 3, 4)

        val ref = store.save("st-s-1", "m-1", 0, bytes, "report.pdf")

        assertNotNull(ref)
        assertEquals(SentFile("report.pdf", "st-s-1/m-1-0/report.pdf", 4), ref)
        assertTrue("the bytes come back", store.read(ref!!.path).contentEquals(bytes))
        assertTrue("the file sits in the chat's own directory", File(root, ref.path).isFile)
    }

    @Test
    fun `a name that could escape its segment is sanitized not refused`() = runBlocking {
        val root = tmp.newFolder("sent_files")
        val store = FileSentFileStore(root)
        val ref = store.save("st-1", "m-1", 0, byteArrayOf(1), "../esc/ape.pdf")!!
        assertEquals("the gateway's own sanitizer shape", "st-1/m-1-0/ape.pdf", ref.path)
        assertTrue("the sanitized name stays inside the message's directory", File(root, ref.path).isFile)
    }

    @Test
    fun `several files in one message get distinct directories`() = runBlocking {
        val store = FileSentFileStore(tmp.newFolder("sent_files"))
        val a = store.save("st-1", "m-1", 0, byteArrayOf(1), "a.zip")!!
        val b = store.save("st-1", "m-1", 1, byteArrayOf(2), "b.pdf")!!
        assertEquals("st-1/m-1-0/a.zip", a.path)
        assertEquals("st-1/m-1-1/b.pdf", b.path)
        assertEquals(1, store.read(a.path)!![0].toInt())
        assertEquals(2, store.read(b.path)!![0].toInt())
    }

    @Test
    fun `a reference cannot walk outside the root`() = runBlocking {
        val store = FileSentFileStore(tmp.newFolder("sent_files"))
        assertNull("traversal stays inside the chat's storage", store.read("../../etc/passwd"))
        assertNull("an absolute path is not inside the root", store.read("/etc/passwd"))
    }

    @Test
    fun `clearing one chat removes only its files`() = runBlocking {
        val store = FileSentFileStore(tmp.newFolder("sent_files"))
        val a = store.save("st-a", "m-1", 0, byteArrayOf(1), "a.pdf")!!
        val b = store.save("st-b", "m-1", 0, byteArrayOf(2), "b.pdf")!!

        val removed = store.clearSession("st-a")

        assertEquals(1, removed)
        assertNull("the cleared chat's bytes are gone", store.read(a.path))
        assertTrue("the other chat keeps its file", store.read(b.path)!!.contentEquals(byteArrayOf(2)))
    }

    @Test
    fun `clearing all wipes the store`() = runBlocking {
        val store = FileSentFileStore(tmp.newFolder("sent_files"))
        val a = store.save("st-a", "m-1", 0, byteArrayOf(1), "a.pdf")!!
        val b = store.save("st-b", "m-2", 0, byteArrayOf(2), "b.pdf")!!

        assertEquals(2, store.clearAll())

        assertNull(store.read(a.path))
        assertNull(store.read(b.path))
    }

    @Test
    fun `ids that could escape the layout are refused`() = runBlocking {
        val store = FileSentFileStore(tmp.newFolder("sent_files"))
        assertNull(store.save("../escape", "m-1", 0, byteArrayOf(1), "x.pdf"))
        assertNull(store.save("st-1", "m/../1", 0, byteArrayOf(1), "x.pdf"))
        assertEquals(7, store.save("st-1", "m-1", 0, byteArrayOf(7), "x.pdf")?.let { store.read(it.path) }!![0].toInt())
    }

    @Test
    fun `in-memory store keeps the same contract`() = runBlocking {
        val store = InMemorySentFileStore()
        val ref = store.save("st-1", "m-1", 0, byteArrayOf(5), "spec.pdf")!!
        assertEquals("st-1/m-1-0/spec.pdf", ref.path)
        assertEquals("the size rides in the ref (one byte staged)", 1, ref.sizeBytes)
        assertTrue(store.read(ref.path).contentEquals(byteArrayOf(5)))
        assertEquals(1, store.clearSession("st-1"))
        assertNull(store.read(ref.path))
    }
}
