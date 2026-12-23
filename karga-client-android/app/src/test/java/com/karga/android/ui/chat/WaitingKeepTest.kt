package com.karga.android.ui.chat

import android.app.Application
import com.karga.android.net.FileMessageOutbox
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboundMessage
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import com.karga.android.ui.karga.chat.KARGA_CHAT_PREFS
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaChatCopy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** BL-11: what the outbox gives back for [message] kept in [chat], as a chat reads it when it opens again. */
internal fun keptThroughOutbox(message: WaitingMessage, chat: String = "stored-1"): WaitingMessage = runBlocking {
    val outbox = InMemoryMessageOutbox()
    outbox.put(message.toOutbound(chat, server = "192.0.2.10", bot = "default"))
    outbox.of(chat).single().message()
}

/** BL-12: what the outbox gives back for [message] kept in [chat] with its pictures' bytes, as a chat reads it when it opens again. */
internal fun keptWithBytes(message: WaitingMessage, chat: String = "stored-1"): WaitingMessage = runBlocking {
    val outbox = InMemoryMessageOutbox()
    outbox.put(message.toOutbound(chat, server = "192.0.2.10", bot = "default"), message.staged.map { it.held })
    outbox.of(chat).single().message(read = outbox::bytes)
}

/**
 * karga-dev #24, BL-11: what waits, as the outbox keeps it and reads it back — its identity with it, no bytes, a
 * picture marked to be attached again — and what an older version kept in the preferences goes into the outbox once.
 * BL-12: a picture whose bytes the outbox kept comes back Ready with them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WaitingKeepTest {

    private val picture = StagedAttachment(
        7,
        KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready),
        ref = null,
        path = "/home/user/karga/shot.png",
    )

    @Test
    fun `what waits survives the outbox with its identity, and a picture comes back marked`() {
        val kept = WaitingMessage("see this", staged = listOf(picture), id = "9d2a")
        val back = keptThroughOutbox(kept)

        assertEquals("see this", back.text)
        assertEquals("the same message, not a new one", "9d2a", back.id)
        assertNull("it never left the phone", back.wire)
        val tile = back.staged.single()
        assertEquals("shot.png", tile.attachment.name)
        assertEquals("1 KB", tile.attachment.size)
        assertEquals(KargaAttachKind.Image, tile.attachment.kind)
        assertEquals("its bytes are gone: it says so", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
        assertTrue(back.staged.single().held == null)
        assertTrue(keptThroughOutbox(WaitingMessage("and then the logs")).staged.isEmpty())
    }

    @Test
    fun `a message that left with pictures keeps where the server keeps them, and comes back Ready with them`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        val up = StagedAttachment(
            7, KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready), ref = null,
            path = "/home/user/cache/images/upload-1.png", mime = "image/png", held = HeldAttachment("image/png", byteArrayOf(1)),
        )
        outbox.put(WaitingMessage("see this", staged = listOf(up), id = "9d2a", wire = "see this").toOutbound("stored-1"))
        val entry = outbox.of("stored-1").single()
        assertEquals(OutboundMessage.State.Sent, entry.state)
        assertEquals("the entry keeps where the server keeps the picture, and its type", "/home/user/cache/images/upload-1.png", entry.items.single().path)
        assertEquals("image/png", entry.items.single().mime)
        val back = entry.message()
        val tile = back.staged.single()
        assertEquals(KargaAttachState.Ready, tile.attachment.state)
        assertEquals("it goes again under its id with the same list, as it came", "/home/user/cache/images/upload-1.png", tile.path)
        assertEquals("image/png", tile.mime)
        assertNull("no bytes: a path the server no longer has cannot be put up again", tile.held)

        // one that never left is marked, as before
        outbox.put(WaitingMessage("see this", staged = listOf(up), id = "9d2b").toOutbound("stored-1"))
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), outbox.of("stored-1").first { it.id == "9d2b" }.message().staged.single().attachment.state)
        // and so is one an older version kept: it names no path
        outbox.put(WaitingMessage("see this", staged = listOf(up.copy(path = null, mime = null)), id = "9d2c", wire = "see this").toOutbound("stored-1"))
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), outbox.of("stored-1").first { it.id == "9d2c" }.message().staged.single().attachment.state)
    }

    @Test
    fun `a picture whose bytes the outbox kept comes back Ready with them, a waiting one and a sent one`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        val bytes = byteArrayOf(1, 2, 3)
        val tile = KargaAttachment("shot.png", "3 B", KargaAttachKind.Image, KargaAttachState.Ready)
        val waiting = WaitingMessage("see this", staged = listOf(StagedAttachment(7, tile, ref = null, held = HeldAttachment("image/png", bytes))), id = "w1")
        outbox.put(waiting.toOutbound("stored-1"), waiting.staged.map { it.held })
        val sent = WaitingMessage("see this", staged = listOf(StagedAttachment(7, tile, ref = null, path = "/home/user/cache/images/upload-1.png", mime = "image/png", held = HeldAttachment("image/png", bytes))), id = "s1", wire = "see this")
        outbox.put(sent.toOutbound("stored-1"), sent.staged.map { it.held })

        val line = outbox.of("stored-1").first { it.id == "w1" }.message(read = outbox::bytes)
        val kept = line.staged.single()
        assertEquals("it never left the phone, and goes up right before its message", KargaAttachState.Ready, kept.attachment.state)
        assertNull(kept.path)
        assertNotNull("its bytes are kept, and read when they are needed", kept.held)
        assertTrue(bytes.contentEquals(kept.held!!.bytes()))

        val again = outbox.of("stored-1").first { it.id == "s1" }.message(read = outbox::bytes).staged.single()
        assertEquals(KargaAttachState.Ready, again.attachment.state)
        assertEquals("it goes again under its id with the same list", "/home/user/cache/images/upload-1.png", again.path)
        assertEquals("image/png", again.mime)
        assertNotNull("and has its bytes, for a path the server no longer has", again.held)
        assertTrue(bytes.contentEquals(again.held!!.bytes()))

        // the older wire: the waiting one is the same (it is uploaded when it goes); a sent one stays as today
        assertEquals(KargaAttachState.Ready, outbox.of("stored-1").first { it.id == "w1" }.message(namesPictures = false, read = outbox::bytes).staged.single().attachment.state)
        val marked = outbox.of("stored-1").first { it.id == "s1" }.message(namesPictures = false, read = outbox::bytes).staged.single()
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), marked.attachment.state)
        assertNull("nothing is read for it", marked.held)
    }

    @Test
    fun `a picture a send put up itself, whose entry learned no place, comes back Ready with its bytes, to go up again right before its message`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        val bytes = byteArrayOf(1, 2, 3)
        val tile = KargaAttachment("shot.png", "3 B", KargaAttachKind.Image, KargaAttachState.Ready)
        // the entry as a send writes it before anything goes, and says Sent as its frame goes out: the place the server gives
        // the picture right before that is the port's alone, and the entry never learns it
        val sent = WaitingMessage("see this", staged = listOf(StagedAttachment(7, tile, ref = null, held = HeldAttachment("image/png", bytes))), id = "s2")
        outbox.put(sent.toOutbound("stored-1"), sent.staged.map { it.held })
        assertTrue(outbox.sent("s2", "see this"))

        val back = outbox.of("stored-1").first { it.id == "s2" }.message(read = outbox::bytes)
        val again = back.staged.single()
        assertEquals("it goes again under its id, its picture put up right before it, as a waiting one's", KargaAttachState.Ready, again.attachment.state)
        assertNull("with no place to name", again.path)
        assertNotNull("and with its bytes, from its file", again.held)
        assertTrue(bytes.contentEquals(again.held!!.bytes()))
        assertEquals("see this", back.wire)

        // the older wire: a sent one stays as today
        val marked = outbox.of("stored-1").first { it.id == "s2" }.message(namesPictures = false, read = outbox::bytes).staged.single()
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), marked.attachment.state)
        assertNull(marked.held)
    }

    @Test
    fun `a message that left without an answer comes back with the text that went out`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        val chat = OutboundMessage.newChat(null)
        outbox.put(WaitingMessage("the logs", id = "a1").toOutbound(chat, server = "192.0.2.10", bot = "default"))
        assertFalse("nothing went out yet", outbox.sent("nope", "the logs"))
        assertTrue(outbox.sent("a1", "the logs @file:attachments/1"))

        val entry = outbox.of(chat).single()
        assertEquals(OutboundMessage.State.Sent, entry.state)
        assertEquals(chat, entry.chat)
        // the chat did not exist yet and does now: its entries are the new chat's
        outbox.rekey(chat, "stored-7")
        val back = outbox.of("stored-7").single().message()
        assertEquals("the logs", back.text)
        assertEquals("the logs @file:attachments/1", back.wire)
        assertEquals("a1", back.id)

        // the oldest Sent goes first when the outbox is full, before any Waiting one
        outbox.put(WaitingMessage("later", id = "w1").toOutbound("stored-7", created = 5L))
        assertEquals(listOf("a1", "w1"), outbox.of("stored-7").map { it.id })
        outbox.remove("a1")
        assertTrue(outbox.of("stored-7").none { it.id == "a1" })
    }

    @Test
    fun `the outbox is bounded, and the oldest Sent goes first`() = runBlocking {
        val outbox = InMemoryMessageOutbox()
        repeat(MessageOutbox.MAX_ENTRIES) { outbox.put(WaitingMessage("w$it", id = "w$it").toOutbound("c", created = it.toLong())) }
        assertEquals(MessageOutbox.MAX_ENTRIES, outbox.all().size)
        outbox.put(WaitingMessage("sent", id = "s1", wire = "sent").toOutbound("c", created = 1_000L))
        assertEquals(MessageOutbox.MAX_ENTRIES, outbox.all().size)
        // a message that went out is probably Hermes's: its entry goes before one that never left the phone
        assertTrue(outbox.all().none { it.id == "s1" })
        outbox.put(WaitingMessage("w200", id = "w200").toOutbound("c", created = 200L))
        assertEquals(MessageOutbox.MAX_ENTRIES, outbox.all().size)
        assertEquals("the oldest waiting one goes then", "w1", outbox.all().first { it.state == OutboundMessage.State.Waiting }.id)
    }

    @Test
    fun `an entry that cannot be read keeps nothing`() {
        assertTrue(KeptWaiting.decode("not json").isEmpty())
        assertTrue(KeptWaiting.decode("""[{"pictures":[]}]""").isEmpty())
        assertTrue(KeptWaiting.decode("""[{"text":"ok","pictures":[["shot.png","1 KB","Postcard"]]}]""").single().staged.isEmpty())
    }

    /** The preferences as an older version left them (karga-dev #24): two chats' waiting messages, and a key of another kind. */
    private fun legacyPreferences(): android.content.SharedPreferences {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(KARGA_CHAT_PREFS, android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit()
            .putString("waiting_messages.stored-9", """[{"text":"kept while away","pictures":[]},{"text":"see this","pictures":[["shot.png","1 KB","Image"]]}]""")
            .putString("waiting_messages.stored-10", """[{"text":"another chat","pictures":[]}]""")
            .putString("unrelated", "stays")
            .commit()
        return prefs
    }

    @Test
    fun `what an older version kept in the preferences is part of the outbox's first load, once, under the current server`() = runBlocking {
        val prefs = legacyPreferences()
        val dir = Files.createTempDirectory("karga-outbox-move").toFile()
        try {
            fun outbox() = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined, legacy = KeptInPreferences(prefs, server = { "192.0.2.10" }))
            // the first read finds it where the chat a launch restores looks: the move is the load's, not beside it
            val ofNine = outbox().of("stored-9")
            assertEquals(listOf("kept while away", "see this"), ofNine.map { it.shown })
            assertEquals(listOf("another chat"), outbox().of("stored-10").map { it.shown })
            assertTrue("each is a message of its own", ofNine.map { it.id }.toSet().size == 2 && ofNine.none { it.id.isEmpty() })
            assertNotEquals(ofNine[0].id, ofNine[1].id)
            assertEquals(OutboundMessage.State.Waiting, ofNine[0].state)
            assertEquals("the picture is kept by name, to be attached again", listOf("shot.png"), ofNine[1].items.map { it.name })
            assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), ofNine[1].message().staged.single().attachment.state)
            assertTrue("the entries are the paired server's, so that unpairing removes them", ofNine.all { it.server == "192.0.2.10" })
            assertFalse("the preferences keep nothing of it any more", prefs.contains("waiting_messages.stored-9"))
            assertEquals("stays", prefs.getString("unrelated", null))

            // once: the app runs again, and a message kept after the move is not moved
            outbox().put(WaitingMessage("typed since", id = "new-1").toOutbound("stored-9", server = "192.0.2.10"))
            prefs.edit().putString("waiting_messages.stored-11", """[{"text":"too late","pictures":[]}]""").commit()
            val again = outbox()
            assertEquals(listOf("kept while away", "see this", "typed since"), again.of("stored-9").map { it.shown })
            assertTrue("what the outbox holds is the outbox's alone", again.of("stored-11").isEmpty())

            // unpairing removes them with the server's
            again.removeServer("192.0.2.10")
            assertTrue(again.all().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the preferences are cleared only once the file holds what they kept`() = runBlocking {
        val prefs = legacyPreferences()
        val folder = Files.createTempDirectory("karga-outbox-move-readonly").toFile()
        try {
            assertTrue(folder.setWritable(false))
            val outbox = FileMessageOutbox.from(folder, io = Dispatchers.Unconfined, legacy = KeptInPreferences(prefs, server = { "192.0.2.10" }))
            assertEquals("in memory all the same", listOf("kept while away", "see this"), outbox.of("stored-9").map { it.shown })
            assertTrue("but the preferences keep it until the disk has it", prefs.contains("waiting_messages.stored-9"))
            folder.setWritable(true)
            val again = FileMessageOutbox.from(folder, io = Dispatchers.Unconfined, legacy = KeptInPreferences(prefs, server = { "192.0.2.10" }))
            assertEquals("the next start moves it, and loses nothing", listOf("kept while away", "see this"), again.of("stored-9").map { it.shown })
            assertFalse(prefs.contains("waiting_messages.stored-9"))
            assertEquals(File(folder, FileMessageOutbox.FILE).isFile, true)
        } finally {
            folder.setWritable(true)
            folder.deleteRecursively()
        }
    }
}
