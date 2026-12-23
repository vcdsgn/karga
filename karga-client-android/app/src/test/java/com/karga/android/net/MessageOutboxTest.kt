package com.karga.android.net

import android.app.Application
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-11: the outbox on disk, in one file of the phone's: what is kept is there when the app runs again, a damaged file
 * is set aside and is not a crash, and a chat, a bot and a server take their entries with them.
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

    /** A dispatcher of one thread of its own that keeps its [hold]th task until [open]: the caller can be cancelled before it begins. */
    private class GatedIo(private val hold: Int) : CoroutineDispatcher() {
        val thread = Executors.newSingleThreadExecutor { Thread(it, "outbox-io") }
        val ranOn = mutableListOf<Thread>()
        private var tasks = 0
        private var kept: Runnable? = null
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (++tasks == hold) kept = block else run(block)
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
        val io = GatedIo(hold = 2)
        val outbox = FileMessageOutbox(File(dir, FileMessageOutbox.FILE), io = io)
        try {
            outbox.all()
            assertEquals("the load ran on io", 1, io.ranOn.size)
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
}
