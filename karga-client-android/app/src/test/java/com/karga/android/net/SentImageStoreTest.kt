package com.karga.android.net

import com.karga.android.domain.SentImage
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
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

    // F19.05 (issue #4): the pictures sent with a message, kept by the row the server filed it under

    @Test
    fun `a kept picture comes back by its row, in the order sent, with the name and size its pill showed`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        val first = SentPicture("IMG_0004.jpg", "2.4 MB", byteArrayOf(1))
        val second = SentPicture("résumé.final.v2.png", "180 KB", byteArrayOf(2, 3))
        assertEquals(2, store.keep("chat-7", 145011L, listOf(first, second)))
        val kept = store.kept("chat-7")[145011L].orEmpty()
        assertEquals(listOf("IMG_0004.jpg", "résumé.final.v2.png"), kept.map { it.name })
        assertEquals(listOf("2.4 MB", "180 KB"), kept.map { it.size })
        assertArrayEquals(byteArrayOf(1), kept[0].thumbnail)
        assertArrayEquals(byteArrayOf(2, 3), kept[1].thumbnail)
    }

    @Test
    fun `a kept picture is read back by its chat only, and dies with it`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        store.keep("chat-7", 145011L, listOf(SentPicture("a.jpg", "1 KB", byteArrayOf(1))))
        store.keep("chat-8", 145011L, listOf(SentPicture("b.jpg", "1 KB", byteArrayOf(2))))
        assertEquals(listOf("b.jpg"), store.kept("chat-8")[145011L].orEmpty().map { it.name })
        store.clearSession("chat-7")
        assertEquals(emptyMap<Long, List<SentPicture>>(), store.kept("chat-7"))
        assertEquals(1, store.kept("chat-8").size)
    }

    @Test
    fun `the older saved images are never read as kept pictures`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        store.save("chat-7", "m-1", 0, byteArrayOf(9), "old.jpg")
        assertEquals(emptyMap<Long, List<SentPicture>>(), store.kept("chat-7"))
    }

    @Test
    fun `a session id that would escape the layout keeps nothing`() = runBlocking {
        val store = FileSentImageStore(tmp.newFolder("sent_images"))
        assertEquals(0, store.keep("../escape", 1L, listOf(SentPicture("a.jpg", "1 KB", byteArrayOf(1)))))
        assertTrue(!File(tmp.root, "escape").exists())
    }

    @Test
    fun `the in-memory store keeps and reads back the same way`() = runBlocking {
        val store = InMemorySentImageStore()
        assertEquals(2, store.keep("chat-7", 145011L, listOf(SentPicture("a.jpg", "1 KB", byteArrayOf(1)), SentPicture("b.jpg", "2 KB", byteArrayOf(2)))))
        assertEquals(listOf("a.jpg", "b.jpg"), store.kept("chat-7")[145011L].orEmpty().map { it.name })
        assertEquals(emptyMap<Long, List<SentPicture>>(), store.kept("chat-8"))
        store.clearSession("chat-7")
        assertEquals(emptyMap<Long, List<SentPicture>>(), store.kept("chat-7"))
    }

    @Test
    fun `a kept name parses back to what it was built from, and nothing else parses`() {
        val name = SentImagePaths.keptName(145011L, 3, "a.b.jpg", "1 KB")
        assertTrue("$name", name.startsWith("145011.3.") && name.endsWith(".jpg"))
        assertEquals(KeptName(145011L, 3, "a.b.jpg", "1 KB"), SentImagePaths.parseKept(name))
        assertEquals(KeptName(1L, 0, "çelik ü.jpg", ""), SentImagePaths.parseKept(SentImagePaths.keptName(1L, 0, "çelik ü.jpg", "")))
        assertNull("the older saved names", SentImagePaths.parseKept("m-1-0.jpg"))
        assertNull("an index that is not a number", SentImagePaths.parseKept("145011.x.YQ.ZA.jpg"))
        assertNull("one part too few", SentImagePaths.parseKept("145011.0.YQ.jpg"))
    }
}
