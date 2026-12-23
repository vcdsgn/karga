package com.karga.android.net

import android.app.Application
import com.karga.android.ui.chat.MAX_PICTURES
import com.karga.android.ui.chat.HeldAttachment
import com.karga.android.ui.chat.StagedAttachment
import com.karga.android.ui.chat.WaitingMessage
import com.karga.android.ui.chat.message
import com.karga.android.ui.chat.toOutbound
import com.karga.android.ui.karga.chat.ATTACH_LIMIT_BYTES
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaChatCopy
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-11: the outbox on disk, in one file of the phone's: what is kept is there when the app runs again, a damaged file
 * is set aside and is not a crash, and a chat, a bot and a server take their entries with them. BL-12: a waiting
 * picture's bytes are kept beside it, one file per picture in a folder of the outbox's own, for exactly as long as its
 * entry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MessageOutboxTest {

    private val dir: File = Files.createTempDirectory("karga-outbox").toFile()

    @After
    fun delete() {
        dir.deleteRecursively()
    }

    private fun entry(id: String, chat: String = "stored-1", bot: String = "default", server: String = "192.0.2.10", state: OutboundMessage.State = OutboundMessage.State.Waiting, created: Long = 1L) =
        OutboundMessage(id = id, chat = chat, server = server, bot = bot, wire = if (state == OutboundMessage.State.Sent) "the logs" else "", shown = "the logs", state = state, created = created)

    private fun onDisk() = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)

    /** BL-12: the folder where the outbox keeps pictures' bytes. */
    private fun pictures() = File(dir, FileMessageOutbox.PICTURES)

    /** The files of that folder, by name. */
    private fun kept() = pictures().listFiles().orEmpty().map { it.name }.toSet()

    /** BL-12: a waiting message kept with [bytes] staged, one picture each, as a waiting message holds them before they go up. */
    private fun waiting(id: String, vararg bytes: ByteArray, created: Long = 1L): Pair<OutboundMessage, List<HeldAttachment?>> {
        val staged = bytes.mapIndexed { index, picture ->
            StagedAttachment(index, KargaAttachment("shot-$index.png", "${picture.size} B", KargaAttachKind.Image, KargaAttachState.Ready), ref = null, held = HeldAttachment("image/png", picture))
        }
        val message = WaitingMessage("see this", staged = staged, id = id)
        return message.toOutbound("stored-1", server = "192.0.2.10", created = created) to staged.map { it.held }
    }

    @Test
    fun `what is kept is on the disk when the app runs again, and leaves when it is taken`() = runBlocking {
        val first = onDisk()
        first.put(entry("a1", state = OutboundMessage.State.Sent))
        first.put(entry("w1", chat = OutboundMessage.newChat(null)))
        assertEquals(listOf("a1", "w1"), first.all().map { it.id })

        // the app runs again
        val again = onDisk()
        assertEquals("a Sent one before a Waiting one", listOf("a1", "w1"), again.all().map { it.id })
        assertEquals("the logs", again.of("stored-1").single().wire)
        assertTrue(again.sent("w1", "the logs"))
        assertEquals(listOf("stored-1", OutboundMessage.newChat(null)), again.all().map { it.chat })

        again.remove("a1")
        assertEquals(listOf("w1"), onDisk().all().map { it.id })
        assertTrue(File(dir, FileMessageOutbox.FILE).isFile)
        assertFalse("nothing is left over from the write", File(dir, FileMessageOutbox.FILE + ".bak").exists())
    }

    @Test
    fun `a damaged file is set aside, and the outbox starts empty`() = runBlocking {
        File(dir, FileMessageOutbox.FILE).apply { parentFile!!.mkdirs(); writeText("{\"version\":1,[not json") }
        val outbox = onDisk()
        assertTrue("nothing is kept of what cannot be read", outbox.all().isEmpty())
        val aside = File(dir, FileMessageOutbox.FILE + ".damaged")
        assertTrue("set aside, for the person to look at", aside.isFile)
        assertEquals("{\"version\":1,[not json", aside.readText())
        assertFalse("the outbox's own file is gone", File(dir, FileMessageOutbox.FILE).exists())

        // and it works from there
        outbox.put(entry("w1"))
        assertEquals(listOf("w1"), onDisk().all().map { it.id })
        assertEquals("the damaged one is left alone", "{\"version\":1,[not json", aside.readText())
    }

    @Test
    fun `a chat and a server take their entries with them`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        outbox.put(entry("one"))
        outbox.put(entry("two", chat = "stored-2", bot = "other"))
        outbox.put(entry("three", chat = "stored-3", bot = "other", server = "192.0.2.99"))
        outbox.put(entry("moved", chat = "stored-2", bot = "", server = ""))

        outbox.removeChat("stored-1")
        assertEquals(listOf("two", "three", "moved"), outbox.all().map { it.id })
        outbox.removeServer("192.0.2.99")
        assertEquals(listOf("two", "moved"), outbox.all().map { it.id })
        outbox.removeServer("192.0.2.10")
        assertEquals(listOf("moved"), outbox.all().map { it.id })
        // what an older version kept named no server; it goes with the one it was moved under
        outbox.removeServer("")
        assertTrue(outbox.all().isEmpty())
    }

    @Test
    fun `a chat that did not exist yet has its entries under a key of the bot's, until it does`() = runBlocking {
        // the default bot's new chat and another bot's are two chats, both before the roster is known and after it
        assertEquals("new:", OutboundMessage.newChat(null))
        assertEquals("new:", OutboundMessage.newChat(""))
        assertEquals("new:other", OutboundMessage.newChat("other"))
        val outbox = InMemoryMessageOutbox()
        outbox.put(entry("w1", chat = OutboundMessage.newChat(null)))
        outbox.put(entry("w2", chat = OutboundMessage.newChat("other")))
        assertEquals(listOf("w1"), outbox.of(OutboundMessage.newChat(null)).map { it.id })
        assertEquals(listOf("w2"), outbox.of(OutboundMessage.newChat("other")).map { it.id })
        assertTrue(outbox.of("stored-7").isEmpty())
        outbox.rekey(OutboundMessage.newChat(null), "stored-7")
        assertTrue(outbox.of(OutboundMessage.newChat(null)).isEmpty())
        assertEquals(listOf("w1"), outbox.of("stored-7").map { it.id })
        assertEquals("the other bot's new chat is not that chat", listOf("w2"), outbox.of(OutboundMessage.newChat("other")).map { it.id })
    }

    @Test
    fun `an entry put again under its id keeps its place`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        outbox.put(entry("one", created = 1L))
        outbox.put(entry("two", created = 2L))
        outbox.put(entry("one", created = 5L))
        assertEquals("one does not move behind two", listOf("one", "two"), outbox.all().map { it.id })
        val onDisk = onDisk()
        onDisk.put(entry("three", created = 1L))
        onDisk.put(entry("four", created = 2L))
        onDisk.put(entry("three", created = 9L))
        assertEquals(listOf("three", "four"), onDisk.all().map { it.id })
    }

    @Test
    fun `a write that fails is not a throw, and the outbox goes on in memory`() = runBlocking {
        val folder = Files.createTempDirectory("karga-outbox-readonly").toFile()
        try {
            // a folder nothing can be written to (the disk full, for the outbox)
            assertTrue(folder.setWritable(false))
            val outbox = FileMessageOutbox(File(folder, FileMessageOutbox.FILE), io = Dispatchers.Unconfined)
            outbox.put(entry("w1"))
            outbox.sent("w1", "the logs")
            assertEquals("what the app keeps in memory stands", listOf(OutboundMessage.State.Sent), outbox.all().map { it.state })
            outbox.remove("w1")
            assertTrue(outbox.all().isEmpty())
        } finally {
            folder.setWritable(true)
            folder.deleteRecursively()
        }
    }

    /** A dispatcher of one thread of its own that, once [arm]ed, keeps the next task until [open]: the caller can be cancelled before it begins. */
    private class GatedIo : CoroutineDispatcher() {
        val thread = Executors.newSingleThreadExecutor { Thread(it, "outbox-io") }
        val ranOn = mutableListOf<Thread>()
        private var armed = false
        private var kept: Runnable? = null

        /** The next task given holds until [open]. */
        fun arm() { armed = true }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (armed && kept == null) kept = block else run(block)
        }
        private fun run(block: Runnable) = thread.execute {
            ranOn += Thread.currentThread()
            block.run()
        }
        fun open() { kept?.let(::run) }
        fun settled() = thread.submit {}.get()
    }

    @Test
    fun `a write runs on io, and once begun is not cut by the caller's cancellation`() = runBlocking {
        val io = GatedIo()
        val outbox = FileMessageOutbox(File(dir, FileMessageOutbox.FILE), io = io)
        try {
            outbox.all()
            assertEquals("the load ran on io", 1, io.ranOn.size)
            io.arm()
            val caller = launch(Dispatchers.Unconfined) { outbox.put(entry("w1")) }
            // the write is handed to io, and the caller is cancelled before it begins (Stop, a chat left)
            assertTrue("the write waits", io.ranOn.size == 1)
            caller.cancel()
            // ... then it begins, and ends, whatever became of the caller
            io.open()
            io.settled()
            caller.join()
            assertEquals("written to the disk", listOf("w1"), onDisk().all().map { it.id })
            assertTrue("and never on the caller's thread", Thread.currentThread() !in io.ranOn)
            assertEquals("both the load and the write ran on io", 2, io.ranOn.size)
        } finally {
            io.thread.shutdown()
        }
    }

    @Test
    fun `a picture is kept in one file of the outbox's folder, named by ids, written on io before the entry that names it`() = runBlocking {
        val bytes = byteArrayOf(9, 8, 7, 6)
        val io = GatedIo()
        val outbox = FileMessageOutbox(File(dir, FileMessageOutbox.FILE), io = io)
        try {
            val (entry, held) = waiting("0f3a-uuid", bytes)
            outbox.put(entry, held)

            assertEquals("one file per picture, named by the message's id and the picture's place in it, never by the picture's name", setOf("0f3a-uuid-0"), kept())
            assertArrayEquals(bytes, File(pictures(), "0f3a-uuid-0").readBytes())
            val item = outbox.of("stored-1").single().items.single()
            assertEquals("the entry names its file, and how many bytes it holds", "0f3a-uuid-0" to 4L, item.file to item.length)
            val json = File(dir, FileMessageOutbox.FILE).readText()
            assertFalse("no bytes in the entry", json.contains(java.util.Base64.getEncoder().encodeToString(bytes)))
            assertFalse("nothing is left over from either write", kept().any { it.endsWith(".bak") || it.endsWith(".new") } || File(dir, FileMessageOutbox.FILE + ".bak").exists())
            assertTrue("written on io, as the entry is, and never on the caller's thread", io.ranOn.size >= 2 && Thread.currentThread() !in io.ranOn)

            // the app runs again: the bytes are there
            val again = onDisk()
            assertArrayEquals(bytes, again.bytes(again.of("stored-1").single().items.single()))
        } finally {
            io.thread.shutdown()
        }
    }

    @Test
    fun `a file lives exactly as long as its entry`() = runBlocking {
        val outbox = onDisk()
        val (one, oneHeld) = waiting("one", byteArrayOf(1))
        outbox.put(one, oneHeld)
        val (two, twoHeld) = waiting("two", byteArrayOf(2), byteArrayOf(3), created = 2L)
        outbox.put(two, twoHeld)
        val (three, threeHeld) = waiting("three", byteArrayOf(4))
        outbox.put(three.copy(chat = "stored-2"), threeHeld)
        val (far, farHeld) = waiting("far", byteArrayOf(5))
        outbox.put(far.copy(server = "192.0.2.99"), farHeld)
        assertEquals(setOf("one-0", "two-0", "two-1", "three-0", "far-0"), kept())

        // Hermes has the message, or the person took it back: the entry leaves, and its files with it
        outbox.remove("one")
        assertFalse(File(pictures(), "one-0").exists())
        // put again with one picture fewer: the file of the picture that left goes
        outbox.put(two.copy(items = two.items.take(1)), listOf(twoHeld[0]))
        assertEquals(setOf("two-0", "three-0", "far-0"), kept())
        // with its chat
        outbox.removeChat("stored-2")
        assertEquals(setOf("two-0", "far-0"), kept())
        // with its pairing
        outbox.removeServer("192.0.2.99")
        assertEquals(setOf("two-0"), kept())
        // by the bound of the outbox: the oldest waiting entry goes when it is full, and its file with it
        repeat(MessageOutbox.MAX_ENTRIES) { outbox.put(entry("w$it", created = 10L + it)) }
        assertEquals("the oldest one went", MessageOutbox.MAX_ENTRIES, outbox.all().size)
        assertTrue(outbox.all().none { it.id == "two" })
        assertTrue("and nothing is left in the folder", kept().isEmpty())
    }

    @Test
    fun `the first load sweeps files no entry names`() = runBlocking {
        val outbox = onDisk()
        val (entry, held) = waiting("kept-1", byteArrayOf(1))
        outbox.put(entry, held)
        // a write cut between a file and its entry, or an entry whose leaving was never written: files nothing names
        File(pictures(), "kept-1-1").apply { parentFile!!.mkdirs() }.writeBytes(byteArrayOf(2))
        File(pictures(), "gone-0").writeBytes(byteArrayOf(3))
        File(pictures(), "gone-0.bak").writeBytes(byteArrayOf(4))

        val again = onDisk()
        again.all()
        assertEquals("only what an entry names stays", setOf("kept-1-0"), kept())
        assertArrayEquals(byteArrayOf(1), again.bytes(again.all().single().items.single()))

        // a damaged entry file keeps nothing: the folder keeps nothing either
        File(dir, FileMessageOutbox.FILE).writeText("{\"version\":1,[not json")
        FileMessageOutbox.from(dir, io = Dispatchers.Unconfined).all()
        assertTrue(kept().isEmpty())
    }

    @Test
    fun `the folder is bounded, and a picture over it is not kept`() = runBlocking {
        val outbox = FileMessageOutbox(File(dir, FileMessageOutbox.FILE), io = Dispatchers.Unconfined, maxKeptBytes = 10)
        val (first, firstHeld) = waiting("first", byteArrayOf(1, 2, 3, 4, 5, 6))
        outbox.put(first, firstHeld)
        assertEquals("six bytes, within ten", "first-0", outbox.all().single().items.single().file)
        val (second, secondHeld) = waiting("second", byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3), created = 2L)
        outbox.put(second, secondHeld)
        val items = outbox.all().first { it.id == "second" }.items
        assertEquals("the first fits beside what is there, the second does not: it is not kept, and what is kept stays", listOf("second-0", null), items.map { it.file })
        assertEquals(setOf("first-0", "second-0"), kept())
        val back = outbox.all().first { it.id == "second" }.message(read = outbox::bytes)
        assertEquals(KargaAttachState.Ready, back.staged[0].attachment.state)
        assertEquals("the tile stands, as it does for a picture whose bytes were never kept", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), back.staged[1].attachment.state)
        // the bound: ten pictures of the largest size the app stages before upload, the most one message carries
        assertEquals(MAX_PICTURES * ATTACH_LIMIT_BYTES, FileMessageOutbox.MAX_KEPT_BYTES)
    }

    @Test
    fun `a disk that cannot be written to never ends a send or delays it, so the picture is not kept and the entry is`() = runBlocking {
        val folder = Files.createTempDirectory("karga-outbox-readonly").toFile()
        try {
            assertTrue(folder.setWritable(false))
            val outbox = FileMessageOutbox(File(folder, FileMessageOutbox.FILE), io = Dispatchers.Unconfined)
            val (entry, held) = waiting("w1", byteArrayOf(1))
            withTimeout(5_000) { outbox.put(entry, held) }
            val keptEntry = outbox.all().single()
            assertEquals("the entry is kept, in memory for this run", "w1" to OutboundMessage.State.Waiting, keptEntry.id to keptEntry.state)
            assertNull("the bytes could not be, and the entry says so", keptEntry.items.single().file)
        } finally {
            folder.setWritable(true)
            folder.deleteRecursively()
        }
    }

    @Test
    fun `a write under way when the message is admitted leaves no file`() = runBlocking {
        val io = GatedIo()
        val outbox = FileMessageOutbox(File(dir, FileMessageOutbox.FILE), io = io)
        try {
            val (entry, held) = waiting("w1", byteArrayOf(1))
            outbox.all()
            // the files, then the entry that names them: written on io, and done
            outbox.put(entry, held)
            assertTrue("kept, and named", File(pictures(), "w1-0").isFile && outbox.all().single().items.single().file == "w1-0")
            // Hermes has the message: its leaving is under way on io when the test looks
            io.arm()
            val remove = launch(Dispatchers.Unconfined) { outbox.remove("w1") }
            assertTrue("still there while the write is under way", File(pictures(), "w1-0").isFile)
            io.open()
            io.settled()
            remove.join()
            assertTrue("no entry", outbox.all().isEmpty())
            assertTrue("and no file: it lived exactly as long as its entry", kept().isEmpty())
            assertFalse("nothing is left over from the write", File(dir, FileMessageOutbox.FILE + ".bak").exists())
        } finally {
            io.thread.shutdown()
        }
    }

    @Test
    fun `a file that is missing or short is as none`() = runBlocking {
        val outbox = onDisk()
        val (gone, goneHeld) = waiting("gone", byteArrayOf(1, 2))
        outbox.put(gone, goneHeld)
        val (short, shortHeld) = waiting("short", byteArrayOf(1, 2), created = 2L)
        outbox.put(short, shortHeld)
        File(pictures(), "gone-0").apply { parentFile!!.mkdirs() }.delete()
        File(pictures(), "short-0").writeBytes(byteArrayOf(1))

        // the app runs again: both tiles say to attach it again, and nothing is read for them
        val again = onDisk()
        val back = again.of("stored-1").map { it.message(read = again::bytes) }
        assertTrue(back.all { it.staged.single().attachment.state == KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN) })
        assertTrue(back.all { it.staged.single().held == null })

        // and one that goes after the first load, before it is read
        val (later, laterHeld) = waiting("later", byteArrayOf(1, 2), created = 3L)
        again.put(later, laterHeld)
        val item = again.of("stored-1").first { it.id == "later" }.items.single()
        assertNotNull(item.file)
        File(pictures(), item.file).delete()
        assertNull(again.bytes(item))

        // a folder with nothing in it, and entries that still name files: every one of them is as none
        File(pictures(), "short-0").delete()
        assertTrue(kept().isEmpty())
        val last = onDisk()
        assertTrue(last.of("stored-1").map { it.message(read = last::bytes) }.all { message -> message.staged.single().attachment.state == KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN) })
    }

    @Test
    fun `the bytes are read when they are needed, not at the first load`() = runBlocking {
        val outbox = onDisk()
        val (entry, held) = waiting("w1", byteArrayOf(1, 2, 3))
        outbox.put(entry, held)
        // the app runs again: the first load looks at the folder, finds the file whole, and keeps nothing of its bytes
        val again = onDisk()
        val item = again.of("stored-1").single().items.single()
        assertNotNull(item.file)
        File(pictures(), item.file).delete()
        assertNull("nothing of the bytes was read at the load: the file is gone now, and so are they", again.bytes(item))
    }
}
