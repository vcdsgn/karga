package com.karga.android.net

import com.karga.android.domain.SentImage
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
 * V1: the sent-image store — layout and lifecycle. Bytes land under
 * `<root>/<stored session id>/<message id>-<index>.jpg`, a chat's images
 * die with that chat's directory, and ids that could escape the layout
 * (path separators) are refused.
 */
class SentImageStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `save and read round-trip under the session and message key`() = runBlocking {
        val root = tmp.newFolder("sent_images")
        val store = FileSentImageStore(root)
        val bytes = byteArrayOf(1, 2, 3, 4)

        val ref = store.save("20261002_012213_7ffe46", "m-abc123-1", 0, bytes, "beach.jpg")

        assertNotNull(ref)
        assertEquals(SentImage("beach.jpg", "20261002_012213_7ffe46/m-abc123-1-0.jpg"), ref)
        assertTrue("the bytes come back", store.read(ref!!.path).contentEquals(bytes))
        assertTrue("the file sits in the chat's own directory", File(root, ref.path).isFile)
    }

    @Test
    fun `several images in one message get distinct indexes`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        val a = store.save("st-1", "m-1", 0, byteArrayOf(1), "a.jpg")!!
        val b = store.save("st-1", "m-1", 1, byteArrayOf(2), "b.jpg")!!
        assertEquals("st-1/m-1-0.jpg", a.path)
        assertEquals("st-1/m-1-1.jpg", b.path)
        assertEquals(1, store.read(a.path)!![0].toInt())
        assertEquals(2, store.read(b.path)!![0].toInt())
    }

    @Test
    fun `a different chat never reads another chat's images`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        store.save("20261001_000000_aaaa", "m-1", 0, byteArrayOf(9), "x.jpg")!!
        assertNull(
            "keyed to its own chat: another session's directory has nothing",
            store.read("20261002_111111_bbbb/m-1-0.jpg"),
        )
    }

    @Test
    fun `clearing one chat removes only its images`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        val a = store.save("st-a", "m-1", 0, byteArrayOf(1), "a.jpg")!!
        val b = store.save("st-b", "m-1", 0, byteArrayOf(2), "b.jpg")!!

        store.clearSession("st-a")

        assertNull("the cleared chat's bytes are gone", store.read(a.path))
        assertTrue("the other chat keeps its image", store.read(b.path)!!.contentEquals(byteArrayOf(2)))
    }

    @Test
    fun `clearing all wipes the store`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        val a = store.save("st-a", "m-1", 0, byteArrayOf(1), "a.jpg")!!
        val b = store.save("st-b", "m-2", 0, byteArrayOf(2), "b.jpg")!!

        store.clearAll()

        assertNull(store.read(a.path))
        assertNull(store.read(b.path))
    }

    @Test
    fun `ids that could escape the layout are refused`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        assertNull(store.save("../escape", "m-1", 0, byteArrayOf(1), "x.jpg"))
        assertNull(store.save("st-1", "m/../1", 0, byteArrayOf(1), "x.jpg"))
        // the good id still works after the bad ones were refused
        assertEquals(7, store.save("st-1", "m-1", 0, byteArrayOf(7), "x.jpg")?.let { store.read(it.path) }!![0].toInt())
    }

    @Test
    fun `in-memory store keeps the same contract`() = runBlocking {
        val store = InMemorySentImageStore()
        val ref = store.save("st-1", "m-1", 0, byteArrayOf(5), "pic.jpg")!!
        assertEquals("st-1/m-1-0.jpg", ref.path)
        assertTrue(store.read(ref.path).contentEquals(byteArrayOf(5)))
        store.clearSession("st-1")
        assertNull(store.read(ref.path))
    }
}
