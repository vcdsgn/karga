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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * karga-dev #24, #21: a message typed while a reply runs waits on the phone, in order, with what was staged with it,
 * and goes as the next turn when nothing runs. Hermes joins steers into one row, so nothing is steered any more: two
 * typed as two are two turns. A picture added during a reply stays on the phone until its own message goes, because
 * the server hands what it holds to whichever turn starts next.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatWaitingTest {

    /** A port that notes what leaves the phone. Every turn runs until [finish] is completed. */
    private class Port : TypedChatPort {
        val sent = mutableListOf<String>()
        val attached = mutableListOf<String>()
        val detached = mutableListOf<String>()
        var attachFails = false
        val finish = CompletableDeferred<Unit>()

        /** Whether the wire the client has repeats a send under its id (a session authority); by default it does. */
        var ids = true

        override fun repeatsUnderId(): Boolean? = ids

        /** What the port was handed with each message as it went (BL-12): its pictures with their bytes, to put up inside the send. */
        val handed = mutableListOf<List<StagedAttachment>>()

        /** The server would not take the message's picture as the send put it up: that send ends so, and nothing goes out. */
        var refuses = false

        override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> = flow {
            sent += text
            handed += staged
            if (refuses) {
                emit(TypedChatUpdate.PicturesRefused(staged.first { it.held != null }.attachment.name))
                return@flow
            }
            emit(TypedChatUpdate.Delta("Working"))
            finish.await()
            emit(TypedChatUpdate.Complete)
        }

        private fun running(text: String, pictures: Int): Flow<TypedChatUpdate> = flow {
            sent += text
            emit(TypedChatUpdate.Delta("Working"))
            finish.await()
            emit(TypedChatUpdate.Complete)
        }

        override fun send(text: String): Flow<TypedChatUpdate> = running(text, 0)

        override fun send(text: String, pictures: List<SentPicture>): Flow<TypedChatUpdate> = running(text, pictures.size)

        override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome {
            attached += name
            return if (attachFails) AttachOutcome.Refused else AttachOutcome.Up(null, path = "/home/user/karga/$name", mime = mime)
        }

        override suspend fun detach(path: String): Boolean {
            detached += path
            return true
        }

        /** What the outbox holds for the chat on screen, when the test says so. */
        var held: List<HeldMessage> = emptyList()
        override suspend fun held(): List<HeldMessage> = held
    }

    private fun kotlinx.coroutines.test.TestScope.controller(port: Port) =
        TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined).also { controller ->
            controller.edit("look at the server")
            controller.send()
            runCurrent()
            assertEquals(listOf("look at the server"), port.sent)
        }

    @Test
    fun `a message typed during a reply waits, and goes as the next turn when the reply ends`() = runTest {
        val port = Port()
        val controller = controller(port)

        controller.edit("and then the logs")
        controller.send()
        runCurrent()

        assertEquals("nothing more left the phone", listOf("look at the server"), port.sent)
        assertEquals(listOf("and then the logs"), controller.state.value.waiting.map { it.text })
        assertEquals("it left the composer", "", controller.state.value.draft)

        port.finish.complete(Unit)
        runCurrent()

        assertEquals(listOf("look at the server", "and then the logs"), port.sent)
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("and then the logs", controller.state.value.turns.last().prompt)
    }

    @Test
    fun `two messages typed behind a reply are two turns, in order`() = runTest {
        val port = Port()
        val controller = controller(port)

        controller.edit("second")
        controller.send()
        controller.edit("third")
        controller.send()
        runCurrent()
        assertEquals(listOf("second", "third"), controller.state.value.waiting.map { it.text })

        port.finish.complete(Unit)
        runCurrent()

        assertEquals(listOf("look at the server", "second", "third"), port.sent)
        assertEquals(listOf("look at the server", "second", "third"), controller.state.value.turns.map { it.prompt })
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
    }

    @Test
    fun `a picture added during a reply stays on the phone and travels with its message`() = runTest {
        val port = Port()
        val controller = controller(port)

        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        val tile = controller.state.value.staged.single()
        assertEquals(KargaAttachState.Ready, tile.attachment.state)
        assertNotNull("its bytes stay on the phone", tile.held)
        assertEquals("nothing went up while the reply runs", emptyList<String>(), port.attached)

        controller.edit("see the top bar")
        controller.send()
        runCurrent()
        val waiting = controller.state.value.waiting.single()
        assertEquals("see the top bar", waiting.text)
        assertEquals("the picture waits with its message", 1, waiting.staged.size)
        assertNotNull(waiting.staged.single().held)
        assertEquals("and left the composer", emptyList<Any>(), controller.state.value.staged)
        assertEquals(emptyList<String>(), port.attached)

        port.finish.complete(Unit)
        runCurrent()

        assertEquals("nothing goes up before its turn: the port is handed the picture inside the send, with its bytes", emptyList<String>(), port.attached)
        assertNotNull(port.handed.last().single().held)
        assertEquals(listOf("look at the server", "see the top bar"), port.sent)
        assertEquals("it is the sent message's own tile, as for any picture sent with a message", listOf("shot.png"), controller.state.value.turns.last().attachments.map { it.name })
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("see the top bar", controller.state.value.turns.last().prompt)
    }

    @Test
    fun `the cross on a waiting message takes it back to the composer`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertEquals(1, controller.state.value.waiting.size)

        controller.takeBack(0)

        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("see this", controller.state.value.draft)
        assertEquals("its picture comes back to the strip", 1, controller.state.value.staged.size)
        assertEquals(listOf("look at the server"), port.sent)
    }

    @Test
    fun `Stop gives every waiting message back, and nothing is sent`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("second")
        controller.send()
        controller.edit("third")
        controller.send()
        runCurrent()
        assertEquals(listOf("second", "third"), controller.state.value.waiting.map { it.text })

        controller.stop()
        runCurrent()

        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("second\n\nthird", controller.state.value.draft)
        assertEquals(listOf("look at the server"), port.sent)
    }

    @Test
    fun `on the older wire the cross on a chip removes the picture on the server too`() = runTest {
        // BL-12: on the wire of ids each message names its own pictures, and the cross forgets one here alone
        val port = Port()
        port.ids = false
        val controller = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        val tile = controller.state.value.staged.single()
        assertEquals(KargaAttachState.Ready, tile.attachment.state)
        assertNull("an idle chat stages the picture on the server at once", tile.held)
        assertEquals("/home/user/karga/shot.png", tile.path)

        controller.removeAttachment(tile.id)
        runCurrent()

        assertEquals(emptyList<Any>(), controller.state.value.staged)
        assertEquals(listOf("/home/user/karga/shot.png"), port.detached)
        assertEquals("and says so", KargaChatCopy.ATTACH_REMOVED, controller.state.value.composerNote)
    }

    @Test
    fun `a picture the server will not take as its message goes brings the message back`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.edit("see this")
        controller.send()
        runCurrent()
        // BL-12: the picture goes up inside its message's send, and the server says no there
        port.refuses = true

        port.finish.complete(Unit)
        runCurrent()

        assertEquals("the message was not sent without its picture", listOf("look at the server", "see this"), port.sent)
        assertEquals("its turn does not stay", listOf("look at the server"), controller.state.value.turns.map { it.prompt })
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("see this", controller.state.value.draft)
        val tile = controller.state.value.staged.single()
        assertTrue(tile.attachment.state is KargaAttachState.Failed)
        assertEquals(KargaChatCopy.ATTACH_FAILED_NOTE, controller.state.value.composerNote)
    }

    @Test
    fun `what waited in a chat comes back to the line, and goes when nothing runs`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        // as a chat comes on screen and reads its outbox
        port.held = listOf(HeldMessage(WaitingMessage("second", id = "a"), sent = false), HeldMessage(WaitingMessage("third", id = "b"), sent = false))

        controller.switchBot(null, "")
        runCurrent()

        assertEquals("the first goes now", listOf("second"), port.sent)
        assertEquals("the next waits for that turn to end", listOf("third"), controller.state.value.waiting.map { it.text })
    }

    @Test
    fun `a message that waited with a picture comes back to the composer, the picture marked`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        val kept = WaitingMessage("see this", staged = listOf(StagedAttachment(7, KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready), ref = null)))
        val marked = keptThroughOutbox(kept)
        // as a chat comes on screen and reads its outbox
        port.held = listOf(HeldMessage(marked, sent = false), HeldMessage(WaitingMessage("and this", id = "x"), sent = false))

        controller.switchBot(null, "")
        runCurrent()

        assertEquals(listOf("and this"), port.sent)
        assertEquals("see this", controller.state.value.draft)
        val tile = controller.state.value.staged.single()
        assertEquals("shot.png", tile.attachment.name)
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
        assertEquals("nothing is attached behind the person's back", emptyList<String>(), port.attached)
    }

    @Test
    fun `what is being typed when a waiting message goes stays in the composer`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("second")
        controller.send()
        runCurrent()
        controller.edit("I am still typing this")

        port.finish.complete(Unit)
        runCurrent()

        assertEquals(listOf("look at the server", "second"), port.sent)
        assertEquals("the person's own words are not sent and not lost", "I am still typing this", controller.state.value.draft)
    }

    @Test
    fun `the lines are the ones the issues ask for`() {
        assertEquals("Queued · sends after this reply", KargaChatCopy.QUEUED_LINE)
        assertEquals("Edit", KargaChatCopy.EDIT_QUEUED)
        assertEquals("Edit queued message", KargaChatCopy.EDIT_QUEUED_MESSAGE)
        assertEquals("Queue a message", KargaChatCopy.QUEUE_A_MESSAGE)
    }

    @Test
    fun `a line about the composer goes by itself after 4 s, and sooner with the next edit`() = runTest {
        // the line is the older wire's: there the cross tells the server (BL-12)
        val port = Port()
        port.ids = false
        val controller = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        fun note() = controller.state.value.composerNote

        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        assertEquals(KargaChatCopy.ATTACH_REMOVED, note())

        advanceTimeBy(3_999)
        assertEquals("still there just before 4 s", KargaChatCopy.ATTACH_REMOVED, note())
        advanceTimeBy(1)
        runCurrent()
        assertNull("gone at 4 s, as a toast is", note())

        // the same line again starts its 4 s again
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        advanceTimeBy(3_000)
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        advanceTimeBy(3_000)
        assertEquals("the second line is one second old: still there", KargaChatCopy.ATTACH_REMOVED, note())
        advanceTimeBy(1_000)
        runCurrent()
        assertNull("gone 4 s after it came", note())

        // the next edit takes it sooner, and nothing of the edit is undone later
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.removeAttachment(controller.state.value.staged.single().id)
        runCurrent()
        controller.edit("and this")
        assertNull("gone with the edit", note())
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("and this", controller.state.value.draft)
        assertEquals(emptyList<Any>(), controller.state.value.staged)
    }
}
