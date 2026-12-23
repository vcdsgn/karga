package com.karga.android.ui.chat

import android.app.Application
import com.karga.android.net.FileMessageOutbox
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboundMessage
import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaChatCopy
import com.karga.android.ui.karga.chat.PictureFixtures
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * BL-12, the last part: a waiting picture survives a restart. Its bytes are kept in the outbox's folder, and after the
 * app runs again a Waiting message is back on the line with its pictures and goes by itself, in order; a Sent one goes
 * again under its id with the same list, and has its bytes for a path that is gone; a file that is missing leaves the
 * tile "Attach it again" and the message in the composer; the tiles show the pictures again; and on the older wire a
 * Waiting one is the same, since it is uploaded when it goes. Over the real outbox on disk, with the platform's decoders.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class TypedChatRestoredPicturesTest {

    @Before
    fun warmThePlatformDecoder() = PictureFixtures.warmPlatformDecoder()

    /** A picture as the picker gives it: a PNG of a few hundred bytes. */
    private val one = PictureFixtures.png(40, 30, PictureFixtures.BLUE)
    private val two = PictureFixtures.png(30, 40, PictureFixtures.RED)

    /**
     * The port as the screen sees it, over the outbox the test gives it: what is kept is the outbox's, as the real
     * port keeps it; a picture goes up inside its message's send, as the real port puts one up that is not on the
     * server ([attached]); a send is admitted and ends at once, up to [answersUntil]; the rest stay open, as replies that run.
     */
    private class Port(private val outbox: MessageOutbox, private val ids: Boolean = true) : TypedChatPort {
        val attached = mutableListOf<String>()

        /** Each send's text, the id it went under, and what was staged with it. */
        val sent = mutableListOf<Triple<String, String, List<StagedAttachment>>>()

        /** The thumbnails each send carried, for the rows (F19.05). */
        val thumbnails = mutableListOf<List<SentPicture>>()

        /** The sends that are admitted and end at once, counted from the first; the rest stay open, as replies that run. */
        var answersUntil = Int.MAX_VALUE

        override fun repeatsUnderId(): Boolean? = ids

        override suspend fun keep(message: WaitingMessage) {
            outbox.put(message.toOutbound("c", server = "192.0.2.10"), message.staged.map { it.held })
        }

        override suspend fun drop(id: String) = outbox.remove(id)

        override suspend fun held(): List<HeldMessage> =
            outbox.of("c").map { HeldMessage(it.message(ids, outbox::bytes), it.state == OutboundMessage.State.Sent) }

        override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome {
            attached += name
            return AttachOutcome.Up(null, path = "/home/user/cache/images/$name", mime = mime)
        }

        override fun send(text: String): Flow<TypedChatUpdate> = error("a message is sent under its id")

        override fun send(text: String, pictures: List<SentPicture>): Flow<TypedChatUpdate> = error("a message is sent under its id")

        override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> = flow {
            // as the real port on the older wire: a message that left is not sent again on its own; its entry leaves, and
            // the turn is the person's to Retry
            if (!ids && outbox.of("c").any { it.id == id && it.state == OutboundMessage.State.Sent }) {
                outbox.remove(id)
                return@flow
            }
            sent += Triple(text, id, staged)
            thumbnails += pictures
            // as the real port (BL-12): the pictures that are not up go up inside the send, right before its submit
            attached += staged.filter { it.held != null && !it.onServer }.map { it.attachment.name }
            // as the real port: the entry says Sent as the frame goes out, and leaves when Hermes says it has the message
            outbox.sent(id, text)
            if (sent.size > answersUntil) awaitCancellation()
            outbox.remove(id)
            emit(TypedChatUpdate.Admitted(id))
            emit(TypedChatUpdate.Complete)
        }
    }

    private fun kotlinx.coroutines.test.TestScope.controller(port: Port) =
        TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)

    private fun pictures(dir: File) = File(dir, FileMessageOutbox.PICTURES).listFiles().orEmpty().map { it.name }.toSet()

    /** The outbox as the next run of the app opens it: a new object over the same folder. */
    private fun runsAgain(dir: File) = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)

    private fun TypedChatController.picture(name: String, bytes: ByteArray) = addAttachment(name, "${bytes.size} B", KargaAttachKind.Image, "image/png", bytes)

    /** The run before, on [port]: a reply runs, and a message with a picture is typed behind it, so the picture stays on the phone. Its id. */
    private fun kotlinx.coroutines.test.TestScope.waitingWithPictures(port: Port, vararg messages: Triple<String, String, ByteArray>): List<String> {
        val first = controller(port)
        first.edit("look at the server")
        first.send()
        runCurrent()
        return messages.map { (text, name, bytes) ->
            first.picture(name, bytes)
            runCurrent()
            first.edit(text)
            first.send()
            runCurrent()
            first.state.value.waiting.last().also { assertEquals(text, it.text) }.id
        }
    }

    @Test
    fun `a waiting message with its pictures kept comes back to the line after a restart, and goes with them, in order`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Port(outbox).apply { answersUntil = 0 }
            val (firstId, secondId) = waitingWithPictures(before, Triple("first", "one.png", one), Triple("second", "two.png", two))
            assertEquals("nothing went up while the reply ran", emptyList<String>(), before.attached)
            assertEquals("the outbox keeps both pictures' bytes, one file each", setOf("$firstId-0", "$secondId-0"), pictures(dir))

            // the app runs again
            val current = runsAgain(dir)
            val after = Port(current)
            val controller = controller(after)
            controller.switchBot(null, "")
            runCurrent()

            assertEquals("each is put up inside its own message's send, once", listOf("one.png", "two.png"), after.attached)
            assertEquals("the message that ran when the app stopped goes again first, then the two that waited, in order", listOf("look at the server", "first", "second"), after.sent.map { it.first })
            assertEquals("under the ids they waited with", listOf(firstId, secondId), after.sent.drop(1).map { it.second })
            assertEquals("each is handed to the port inside its own send, with its bytes from its file, not up until the port puts it there", listOf(true, true), after.sent.drop(1).map { it.third.single().held != null })
            assertEquals(emptyList<String>(), after.sent.drop(1).mapNotNull { it.third.single().path })
            assertEquals(listOf("look at the server", "first", "second"), controller.state.value.turns.map { it.prompt })
            assertEquals("the line is empty", emptyList<WaitingMessage>(), controller.state.value.waiting)
            assertTrue("Hermes has both: nothing is kept of them", current.all().isEmpty() && pictures(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a waiting message whose picture file is gone comes back to the composer, its tile saying to attach it again`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Port(outbox).apply { answersUntil = 0 }
            val (id) = waitingWithPictures(before, Triple("see this", "one.png", one))
            File(File(dir, FileMessageOutbox.PICTURES), "$id-0").delete()

            val current = runsAgain(dir)
            val after = Port(current)
            val controller = controller(after)
            controller.switchBot(null, "")
            runCurrent()

            assertEquals("see this", controller.state.value.draft)
            val tile = controller.state.value.staged.single()
            assertEquals("one.png", tile.attachment.name)
            assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
            assertNull("nothing can be put up for it", tile.held)
            assertEquals("nothing is attached behind the person's back", emptyList<String>(), after.attached)
            assertEquals("and it is not sent: the message that ran when the app stopped goes again, alone", listOf("look at the server"), controller.state.value.turns.map { it.prompt })
            assertEquals("and it is a new message when it is sent again: its entry left", emptyList<OutboundMessage>(), current.all())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a sent one goes again under its id with the same list, has its bytes for a path that is gone, and its tile shows the picture`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Port(outbox).apply { answersUntil = 0 }
            val first = controller(before)
            first.picture("one.png", one)
            runCurrent()
            first.edit("see this")
            first.send()
            runCurrent()
            val id = first.state.value.turns.last().submission!!.id
            assertEquals("it went up, and the entry keeps its place and its bytes", "/home/user/cache/images/one.png", outbox.all().single().items.single().path)
            assertEquals("$id-0", outbox.all().single().items.single().file)

            // the app runs again before any answer was known
            val after = Port(runsAgain(dir))
            val controller = controller(after)
            controller.switchBot(null, "")
            runCurrent()

            val (text, under, staged) = after.sent.single()
            assertEquals("see this" to id, text to under)
            assertEquals(listOf("one.png"), staged.map { it.attachment.name })
            assertEquals(listOf("/home/user/cache/images/one.png"), staged.map { it.path })
            assertNotNull("its bytes, for a path the server no longer has", staged.single().held)
            assertArrayEquals(one, staged.single().held!!.bytes())
            assertEquals("nothing goes up again while the server has the path", emptyList<String>(), after.attached)
            val tile = controller.state.value.turns.last().attachments.single()
            assertEquals("one.png", tile.name)
            assertNotNull("the tile shows the picture, as before the restart", tile.preview)
            assertEquals("the thumbnail went with the send, for the row", "one.png", after.thumbnails.single().single().name)
            assertEquals("admitted, and over: its id stays on the turn, as for any turn that ran", id to TypedChatTurn.Status.Complete, controller.state.value.turns.last().sentAs to controller.state.value.turns.last().status)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a waiting picture shows its tile again while it waits`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Port(outbox).apply { answersUntil = 0 }
            waitingWithPictures(before, Triple("first", "one.png", one), Triple("second", "two.png", two))

            // the app runs again; the first goes, and its reply runs
            val after = Port(runsAgain(dir)).apply { answersUntil = 1 }
            val controller = controller(after)
            controller.switchBot(null, "")
            runCurrent()

            assertEquals("the one that ran when the app stopped goes again and ends; the first of the two goes and its reply runs; the second waits", listOf("second"), controller.state.value.waiting.map { it.text })
            val tile = controller.state.value.waiting.single().staged.single().attachment
            assertEquals("two.png", tile.name)
            assertEquals(KargaAttachState.Ready, tile.state)
            assertNotNull("its tile is the picture's, made from the file the outbox kept", tile.preview)
            assertNotNull("the one that went shows it too", controller.state.value.turns.last().attachments.single().preview)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `on the older wire a waiting one is uploaded when it goes, and a sent one stays as today`() = runTest {
        val dir = Files.createTempDirectory("karga-restored").toFile()
        try {
            val outbox = FileMessageOutbox.from(dir, io = Dispatchers.Unconfined)
            val before = Port(outbox, ids = false).apply { answersUntil = 0 }
            val (id) = waitingWithPictures(before, Triple("see this", "one.png", one))
            assertEquals(setOf("$id-0"), pictures(dir))

            val after = Port(runsAgain(dir), ids = false)
            val controller = controller(after)
            controller.switchBot(null, "")
            runCurrent()

            assertEquals("uploaded right before its message, once the app runs again", listOf("one.png"), after.attached)
            assertEquals("the message that ran when the app stopped is not sent again on its own there, as before; the waiting one goes, under the id it waited with", listOf("see this"), after.sent.map { it.first })
            assertEquals("see this" to id, after.sent.single().let { it.first to it.second })
            assertEquals("the bytes were let go at the upload, as on that wire, and the file with them", emptySet<String>(), pictures(dir))

            // a message that left on the older wire, before any answer: its picture was up already, with no bytes kept
            val sentOutbox = runsAgain(dir)
            val sent = Port(sentOutbox, ids = false).apply { answersUntil = 0 }
            val again = controller(sent)
            again.picture("two.png", two)
            runCurrent()
            again.edit("and this")
            again.send()
            runCurrent()
            assertEquals(OutboundMessage.State.Sent, sentOutbox.all().single().state)
            assertTrue("no bytes were kept for it", sentOutbox.all().single().items.single().file == null)

            val later = Port(runsAgain(dir), ids = false)
            val back = controller(later)
            back.switchBot(null, "")
            runCurrent()
            assertEquals("nothing is sent again on its own there, as before", emptyList<String>(), later.sent.map { it.first })
            assertEquals("and its tile says to attach it again", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), back.state.value.turns.last().attachments.single().state)
        } finally {
            dir.deleteRecursively()
        }
    }
}
