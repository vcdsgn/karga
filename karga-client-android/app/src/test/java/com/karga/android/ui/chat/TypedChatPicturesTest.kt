package com.karga.android.ui.chat

import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaChatCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-12: a picture belongs to its message, as the controller keeps it. On the wire of ids ([TypedChatPort.repeatsUnderId])
 * a picture that is up stays with its bytes until Hermes has the message, the cross on its chip forgets it on the phone
 * alone, and the chip refuses the eleventh picture as the server refuses it where it queues pictures. On the older wire
 * the bytes are let go at the upload and the cross tells the server, as before.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatPicturesTest {

    /**
     * A port that notes what leaves the phone. [ids] is the wire's word; a turn waits for the connection when [unsent]
     * is set, and is admitted at once unless [admit] is cleared; the turn ends with [fail] when that is set, and else
     * runs until [finish] is completed. A picture is kept at a path with its type, a file by a reference, as Hermes answers.
     */
    private class Port(private val ids: Boolean = true) : TypedChatPort {
        val attached = mutableListOf<String>()
        val detached = mutableListOf<String>()
        val handed = mutableListOf<List<StagedAttachment>>()
        /** Each send's text with the id it went under. */
        val sent = mutableListOf<Pair<String, String>>()
        val finish = CompletableDeferred<Unit>()
        var unsent = false

        /** Whether Hermes is heard to have the message as it goes out. */
        var admit = true

        /** A failure the turn ends with once [finish] is completed. */
        var fail: String? = null

        /** Whether that failure says the message's pictures are gone (BL-12, `TypedChatUpdate.Failed`). */
        var picturesGone = false

        /** What the outbox holds for the chat on screen, when the test says so. */
        var outbox: List<HeldMessage> = emptyList()
        override suspend fun held(): List<HeldMessage> = outbox

        override fun repeatsUnderId(): Boolean? = ids

        private fun running(): Flow<TypedChatUpdate> = flow {
            if (unsent) emit(TypedChatUpdate.Unsent) else if (admit) emit(TypedChatUpdate.Admitted("id-1"))
            finish.await()
            fail?.let { emit(TypedChatUpdate.Failed(it, picturesGone)); return@flow }
            emit(TypedChatUpdate.Complete)
        }

        override fun send(text: String): Flow<TypedChatUpdate> = running()

        override fun send(text: String, pictures: List<SentPicture>, id: String): Flow<TypedChatUpdate> = running()

        override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> {
            sent += text to id
            handed += staged
            return running()
        }

        override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachedRef {
            attached += name
            return if (mime.startsWith("image/")) AttachedRef(null, path = "/home/user/cache/images/$name", mime = mime) else AttachedRef("[file:$name]")
        }

        override suspend fun detach(path: String): Boolean {
            detached += path
            return true
        }
    }

    private fun kotlinx.coroutines.test.TestScope.controller(port: Port, running: Boolean = false) =
        TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined).also { controller ->
            if (running) {
                controller.edit("look at the server")
                controller.send()
                runCurrent()
            }
        }

    private fun kotlinx.coroutines.test.TestScope.picture(controller: TypedChatController, name: String = "shot.png") {
        controller.addAttachment(name, "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
    }

    private fun kotlinx.coroutines.test.TestScope.file(controller: TypedChatController, name: String = "report.pdf") {
        controller.addAttachment(name, "12 KB", KargaAttachKind.File, "application/pdf", ByteArray(8))
        runCurrent()
    }

    /** The text and the pictures the composer holds. */
    private data class Composer(val draft: String, val staged: List<StagedAttachment>)

    private fun TypedChatController.composer() = Composer(state.value.draft, state.value.staged)

    @Test
    fun `on the wire of ids the cross forgets the picture on the phone alone`() = runTest {
        val port = Port()
        val controller = controller(port)
        picture(controller)
        val tile = controller.state.value.staged.single()
        assertEquals("/home/user/cache/images/shot.png", tile.path)
        assertEquals("image/png", tile.mime)

        controller.removeAttachment(tile.id)
        runCurrent()

        assertEquals(emptyList<Any>(), controller.state.value.staged)
        assertEquals("the server is not told: it keeps nothing that goes with the next message", emptyList<String>(), port.detached)
        assertNull("and no line is shown", controller.state.value.composerNote)
    }

    @Test
    fun `on the wire of ids a picture that is up keeps its bytes until Hermes has the message`() = runTest {
        val port = Port()
        val controller = controller(port)
        picture(controller)
        assertNotNull("the bytes stay with the picture that is up", controller.state.value.staged.single().held)

        controller.edit("see this")
        controller.send()
        runCurrent()
        val staged = port.handed.single().single()
        assertEquals("/home/user/cache/images/shot.png", staged.path)
        assertEquals("image/png", staged.mime)
        assertNotNull("the port gets the picture with its bytes, to put it up again if the path is gone", staged.held)
        assertEquals(Submission("id-1", admitted = true), controller.state.value.turns.last().submission)
        assertNull("admitted: the turn lets the bytes go", controller.state.value.turns.last().staged.single().held)
        assertEquals("the tile is the picture's still", "shot.png", controller.state.value.turns.last().attachments.single().name)
        controller.newChat()
    }

    @Test
    fun `on the wire of ids a picture that waited keeps its bytes once it is up, and goes up once`() = runTest {
        val port = Port()
        val controller = controller(port, running = true)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertEquals(emptyList<String>(), port.attached)

        port.finish.complete(Unit)
        runCurrent()
        assertEquals("put up right before its own message, once", listOf("shot.png"), port.attached)
        val staged = port.handed.last().single()
        assertEquals("/home/user/cache/images/shot.png", staged.path)
        assertNotNull(staged.held)
        controller.newChat()
    }

    @Test
    fun `on the wire of ids a turn that ends before Hermes has its message keeps its bytes for Retry`() = runTest {
        val port = Port().apply { admit = false }
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        controller.stop()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)
        assertNotNull("not admitted: a Retry may need them", controller.state.value.turns.last().staged.single().held)
        controller.newChat()
    }

    @Test
    fun `a turn that failed before Hermes had its message keeps its bytes for Retry`() = runTest {
        val port = Port().apply { unsent = true }
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.unsent)

        port.fail = "rate limited"
        port.finish.complete(Unit)
        runCurrent()
        val failed = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Failed, failed.status)
        assertEquals("and its tile is as it was", KargaAttachState.Ready, failed.attachments.single().state)
        assertNotNull("not admitted: a Retry may need them", failed.staged.single().held)

        // a failed turn is not owed its id (BL-11): the Retry is a new message, with the picture and its bytes
        controller.retry()
        runCurrent()
        assertEquals("see this", port.sent.last().first)
        assertNotNull(port.handed.last().single().held)
    }

    @Test
    fun `a failure that says the pictures are gone marks the turn's tile, and keeps its text`() = runTest {
        val port = Port().apply { admit = false }
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertNotNull(controller.state.value.turns.single().staged.single().held)

        port.fail = "invalid_params"
        port.picturesGone = true
        port.finish.complete(Unit)
        runCurrent()
        val failed = controller.state.value.turns.single()
        assertEquals(TypedChatTurn.Status.Failed, failed.status)
        assertEquals("the tile says to attach it again", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), failed.attachments.single().state)
        assertEquals("and what the turn holds with it says so too, for a Retry to see", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), failed.staged.single().attachment.state)
        assertEquals("see this", failed.prompt)
        assertEquals("invalid_params", failed.failure)
        controller.newChat()
    }

    @Test
    fun `Retry sends the turn's own pictures and files with its text under its id, and leaves the composer alone`() = runTest {
        val port = Port().apply { admit = false }
        val controller = controller(port)
        file(controller)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = controller.state.value.turns.single().submission!!.id
        controller.stop()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.single().status)
        assertNotNull("not admitted: its bytes stay for the Retry", controller.state.value.turns.single().staged[1].held)

        // for the next message meanwhile: a picture of its own, and text
        picture(controller, "later.png")
        controller.edit("next")
        val composer = controller.composer()

        controller.retry()
        runCurrent()

        assertEquals("under the same id, with the text that went out", "see this [file:report.pdf]" to id, port.sent.last())
        val own = port.handed.last()
        assertEquals(listOf("report.pdf", "shot.png"), own.map { it.attachment.name })
        assertEquals("[file:report.pdf]", own[0].ref)
        assertEquals("/home/user/cache/images/shot.png", own[1].path)
        assertNotNull("with its bytes, for a path the server may no longer have", own[1].held)
        assertEquals("the composer's text and picture are the next message's", composer, controller.composer())
        assertEquals(listOf("see this", "see this"), controller.state.value.turns.map { it.prompt })
        controller.newChat()
    }

    @Test
    fun `Retry of a turn Hermes is known to have is a new message with the same pictures and file references`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        val id = controller.state.value.turns.single().submission!!.id
        port.fail = "boom"
        port.finish.complete(Unit)
        runCurrent()
        assertEquals(TypedChatTurn.Status.Failed, controller.state.value.turns.single().status)
        assertNull("admitted: the bytes are gone, its place on the server stays", controller.state.value.turns.single().staged[1].held)
        assertEquals("/home/user/cache/images/shot.png", controller.state.value.turns.single().staged[1].path)

        picture(controller, "later.png")
        controller.edit("next")
        val composer = controller.composer()

        controller.retry()
        runCurrent()

        val (text, again) = port.sent.last()
        assertNotEquals("a new message, a new id", id, again)
        assertEquals("the file's reference in its text, composed as it was", "see this [file:report.pdf]", text)
        val own = port.handed.last()
        assertEquals(listOf("report.pdf", "shot.png"), own.map { it.attachment.name })
        assertEquals("[file:report.pdf]", own[0].ref)
        assertEquals("/home/user/cache/images/shot.png", own[1].path)
        assertNull(own[1].held)
        assertEquals("the composer's text and picture are the next message's", composer, controller.composer())
        controller.newChat()
    }

    @Test
    fun `Retry of a turn whose picture is marked gives the message back to the composer, and sends nothing`() = runTest {
        val port = Port()
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        port.fail = "invalid_params"
        port.picturesGone = true
        port.finish.complete(Unit)
        runCurrent()

        controller.retry()
        runCurrent()

        assertEquals("nothing goes out for it as it is", 1, port.sent.size)
        assertEquals("see this", controller.state.value.draft)
        val tile = controller.state.value.staged.single()
        assertEquals("shot.png", tile.attachment.name)
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
        assertNull(tile.held)
        assertEquals("the line that says why", KargaChatCopy.ATTACH_FAILED_NOTE, controller.state.value.composerNote)
    }

    @Test
    fun `Edit on a message not sent yet brings a picture with its bytes back Ready with them, and the server is not told`() = runTest {
        val port = Port().apply { unsent = true }
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.unsent)

        controller.takeBackUnsent()
        runCurrent()

        val tile = controller.state.value.staged.single()
        assertEquals(KargaAttachState.Ready, tile.attachment.state)
        assertNotNull("its bytes, still on the phone", tile.held)
        assertEquals("and on the wire of ids its place on the server too", "/home/user/cache/images/shot.png", tile.path)
        assertEquals("image/png", tile.mime)
        assertEquals("the server holds nothing that goes with the next message", emptyList<String>(), port.detached)
        assertEquals("see this", controller.state.value.draft)
    }

    @Test
    fun `Edit on a message not sent yet marks a picture without bytes, keeping its place on the server`() = runTest {
        val port = Port().apply { unsent = true }
        // a message back from the outbox: its picture is on the server, and its bytes never were kept
        port.outbox = listOf(HeldMessage(WaitingMessage("see this", staged = listOf(StagedAttachment(7, KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready), ref = null, path = "/home/user/cache/images/upload-1.png", mime = "image/png")), id = "s1", wire = "see this"), sent = true))
        val controller = controller(port)
        controller.switchBot(null, "")
        runCurrent()
        assertTrue(controller.state.value.unsent)

        controller.takeBackUnsent()
        runCurrent()

        val tile = controller.state.value.staged.single()
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
        assertNull(tile.held)
        assertEquals("kept, on the wire of ids", "/home/user/cache/images/upload-1.png", tile.path)
        assertEquals(emptyList<String>(), port.detached)
    }

    @Test
    fun `on the older wire Edit on a message not sent yet takes the picture off the server, and it comes back marked, as before`() = runTest {
        // there the bytes were let go at the upload, and the picture comes off the server: nothing is left to send
        val port = Port(ids = false).apply { unsent = true }
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        controller.send()
        runCurrent()

        controller.takeBackUnsent()
        runCurrent()

        assertEquals(listOf("/home/user/cache/images/shot.png"), port.detached)
        val tile = controller.state.value.staged.single()
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
        assertNull(tile.held)
        assertNull("no longer the server's", tile.path)
    }

    @Test
    fun `on the wire of ids the chip refuses the eleventh picture, as the server refuses it where it queues`() = runTest {
        val port = Port()
        val controller = controller(port)
        repeat(10) { picture(controller, "shot-$it.png") }
        assertEquals(10, port.attached.size)
        assertTrue(controller.state.value.staged.all { it.attachment.state == KargaAttachState.Ready })

        picture(controller, "shot-10.png")
        assertEquals("the eleventh does not go up", 10, port.attached.size)
        val eleventh = controller.state.value.staged.last()
        assertEquals("shot-10.png", eleventh.attachment.name)
        assertEquals(KargaAttachState.Failed(ATTACH_FAILED_REASON), eleventh.attachment.state)
        controller.newChat()
    }

    @Test
    fun `on the older wire the chip sends the eleventh picture, and the server decides`() = runTest {
        val port = Port(ids = false)
        val controller = controller(port)
        repeat(11) { picture(controller, "shot-$it.png") }
        assertEquals(11, port.attached.size)
        controller.newChat()
    }

    @Test
    fun `on the older wire the bytes are let go at the upload`() = runTest {
        val port = Port(ids = false)
        val controller = controller(port)
        picture(controller)
        assertNull("as before: the server holds the picture, the phone keeps nothing", controller.state.value.staged.single().held)
        assertEquals("/home/user/cache/images/shot.png", controller.state.value.staged.single().path)
        controller.newChat()
    }
}
