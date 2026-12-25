package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-21: Retry acts on the turn it is given, old or new. Its own prompt goes, with its files by their reference and its
 * pictures as the turn holds them; while a reply runs, a message waits or a chat loads, it waits as the next message;
 * a picture of a turn read from rows, which the phone cannot send again, sends nothing and gives the message back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatRetryTurnTest {

    /**
     * The port as the screen sees it. A send waits for [end] while [running] is set, as a reply does; a message that
     * waits for the connection ([unsent]) waits for it too, and is admitted then. A picture is kept at a path with its
     * type, a file by a reference, as Hermes answers.
     */
    private class Port(private val ids: Boolean = true) : TypedChatPort {
        /** Each send's text with the id it went out under. */
        val sent = mutableListOf<Pair<String, String>>()
        val handed = mutableListOf<List<StagedAttachment>>()
        val pictures = mutableListOf<List<SentPicture>>()
        val kept = mutableListOf<WaitingMessage>()
        var history: ChatOpen = ChatOpen.None
        var running = false
        var unsent = false
        /** What a send that runs waits for; a test replaces it for a turn of its own. */
        var end = CompletableDeferred<Unit>()

        override fun repeatsUnderId(): Boolean? = ids
        override suspend fun history(): ChatOpen = history
        override suspend fun keep(message: WaitingMessage) {
            kept += message
        }

        private fun going(text: String, id: String, staged: List<StagedAttachment>, pictures: List<SentPicture>): Flow<TypedChatUpdate> {
            sent += text to id
            handed += staged
            this.pictures += pictures
            return flow {
                if (unsent) emit(TypedChatUpdate.Unsent)
                if (running || unsent) end.await()
                emit(TypedChatUpdate.Admitted(id))
                emit(TypedChatUpdate.Complete)
            }
        }

        override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>) = going(text, id, staged, pictures)
        override fun send(text: String, pictures: List<SentPicture>, id: String) = going(text, id, emptyList(), pictures)
        override fun send(text: String) = send(text, emptyList())

        override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome =
            if (mime.startsWith("image/")) AttachOutcome.Up(null, path = "/home/user/cache/images/$name", mime = mime) else AttachOutcome.Up("[file:$name]")
    }

    private fun TestScope.controller(port: Port) = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)

    private fun TestScope.file(controller: TypedChatController, name: String = "report.pdf") {
        controller.addAttachment(name, "12 KB", KargaAttachKind.File, "application/pdf", ByteArray(8))
        runCurrent()
    }

    private fun TestScope.picture(controller: TypedChatController, name: String = "shot.png") {
        controller.addAttachment(name, "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
    }

    /** A message goes and its reply ends. */
    private fun TestScope.say(controller: TypedChatController, text: String) {
        controller.edit(text)
        controller.send()
        runCurrent()
    }

    private fun state(controller: TypedChatController) = controller.state.value

    @Test
    fun `retry of an older turn sends that turn's prompt with its file's reference, and the last turn stays`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        say(controller, "see the report")
        say(controller, "and now summarize")
        assertEquals(listOf("see the report [file:report.pdf]", "and now summarize"), port.sent.map { it.first })
        val older = state(controller).turns[0]

        controller.retry(older)
        runCurrent()

        assertEquals("the older turn's text, with its file's reference", "see the report [file:report.pdf]", port.sent.last().first)
        val own = port.handed.last().single()
        assertEquals("report.pdf", own.attachment.name)
        assertEquals("[file:report.pdf]", own.ref)
        assertEquals("the new turn stands under the last one, which stays", listOf("see the report", "and now summarize", "see the report"), state(controller).turns.map { it.prompt })
        controller.newChat()
    }

    @Test
    fun `retry of an older turn with a picture on the server names it again`() = runTest {
        val port = Port()
        val controller = controller(port)
        picture(controller)
        say(controller, "see this")
        say(controller, "next")
        val older = state(controller).turns[0]

        controller.retry(older)
        runCurrent()

        val (text, again) = port.sent.last()
        assertEquals("a new message, a new id", "see this", text)
        assertNotEquals("an admitted turn's Retry is a new message", older.sentAs, again)
        // the picture is the server's, by the place it gave: the message names it, and no bytes go up again (a thumbnail
        // is cut on a phone's graphics, which this test has none of: none is sent here)
        val own = port.handed.last().single()
        assertEquals("shot.png", own.attachment.name)
        assertEquals("/home/user/cache/images/shot.png", own.path)
        assertEquals("image/png", own.mime)
        assertNull(own.held)
        assertEquals(emptyList<SentPicture>(), port.pictures.last())
        assertEquals("the tile is drawn under the new turn", KargaAttachState.Ready, state(controller).turns.last().attachments.single().state)
        controller.newChat()
    }

    @Test
    fun `retry of an older turn read from rows, with a picture, gives the message back to the composer and sends nothing`() = runTest {
        val port = Port().apply {
            history = ChatOpen.Opened(
                listOf(
                    TypedChatTurn("see this", "ok", status = TypedChatTurn.Status.Complete, attachments = listOf(KargaAttachment("shot.png", "2 KB", KargaAttachKind.Image, KargaAttachState.Ready))),
                    TypedChatTurn("and this", "fine too", status = TypedChatTurn.Status.Complete),
                ),
            )
        }
        val controller = controller(port)
        controller.loadHistory()
        runCurrent()
        assertEquals(2, state(controller).turns.size)
        controller.edit("typed meanwhile")
        val rows = state(controller).turns[0]

        controller.retry(rows)
        runCurrent()

        assertEquals("nothing is sent: the picture's bytes are gone", emptyList<Pair<String, String>>(), port.sent)
        assertEquals("its text before what is typed now", "see this\n\ntyped meanwhile", state(controller).draft)
        val tile = state(controller).staged.single()
        assertEquals("shot.png", tile.attachment.name)
        assertEquals("it was sent: the tile says to attach it again or remove it, not that it was not sent", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN_OR_REMOVE), tile.attachment.state)
        assertNull("nothing names it on the server", tile.path)
        assertEquals("the line that says why", KargaChatCopy.PICTURE_NOT_ON_PHONE_NOTE, state(controller).composerNote)
        controller.newChat()
    }

    @Test
    fun `retry of a turn with a lost picture gives all it holds back - that one to attach again, a good picture and a file Ready`() = runTest {
        // BL-12, BL-21: nothing the turn holds is dropped without a word
        val lostTile = KargaAttachment("lost.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN))
        val goodTile = KargaAttachment("kept.png", "2 KB", KargaAttachKind.Image, KargaAttachState.Ready)
        val fileTile = KargaAttachment("report.pdf", "12 KB", KargaAttachKind.File, KargaAttachState.Ready)
        val turn = TypedChatTurn(
            "see all three", "no reply", status = TypedChatTurn.Status.Failed,
            attachments = listOf(lostTile, goodTile, fileTile),
            staged = listOf(
                StagedAttachment(11, lostTile, ref = null),
                StagedAttachment(12, goodTile, ref = null, path = "/home/user/cache/images/kept.png", mime = "image/png"),
                StagedAttachment(13, fileTile, ref = "[file:report.pdf]"),
            ),
        )
        val port = Port().apply { history = ChatOpen.Opened(listOf(turn)) }
        val controller = controller(port)
        controller.loadHistory()
        runCurrent()
        assertEquals("the turn as it was given, what it staged with it", 3, state(controller).turns.single().staged.size)
        controller.edit("typed meanwhile")

        controller.retry(turn)
        runCurrent()

        assertEquals("nothing is sent", emptyList<Pair<String, String>>(), port.sent)
        assertEquals("see all three\n\ntyped meanwhile", state(controller).draft)
        val back = state(controller).staged
        assertEquals("the turn's, in its order", listOf("lost.png", "kept.png", "report.pdf"), back.map { it.attachment.name })
        assertEquals("the lost one as it was marked", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), back[0].attachment.state)
        assertEquals("the good one Ready, where the server keeps it", KargaAttachState.Ready, back[1].attachment.state)
        assertEquals("/home/user/cache/images/kept.png", back[1].path)
        assertEquals("image/png", back[1].mime)
        assertEquals("the file Ready by its reference", KargaAttachState.Ready, back[2].attachment.state)
        assertEquals("[file:report.pdf]", back[2].ref)
        assertEquals("the line that says why", KargaChatCopy.ATTACH_FAILED_NOTE, state(controller).composerNote)
        controller.newChat()
    }

    @Test
    fun `retry of a turn without pictures, read from rows, sends its text alone`() = runTest {
        val port = Port().apply { history = ChatOpen.Opened(listOf(TypedChatTurn("see this", "ok", status = TypedChatTurn.Status.Complete, attachments = listOf(KargaAttachment("report.pdf", "12 KB", KargaAttachKind.File, KargaAttachState.Ready))))) }
        val controller = controller(port)
        controller.loadHistory()
        runCurrent()

        controller.retry(state(controller).turns.single())
        runCurrent()

        assertEquals(listOf("see this"), port.sent.map { it.first })
        assertEquals("nothing staged: the file's reference is in the row's text", emptyList<StagedAttachment>(), port.handed.single())
        controller.newChat()
    }

    @Test
    fun `retry while a reply runs waits as the next message, and goes when the reply has ended`() = runTest {
        val port = Port()
        val controller = controller(port)
        say(controller, "first")
        say(controller, "second")
        val older = state(controller).turns[0]
        port.running = true
        say(controller, "third")
        assertTrue("a reply runs", state(controller).busy)

        controller.retry(older)
        runCurrent()

        assertEquals("nothing goes while the reply runs", listOf("first", "second", "third"), port.sent.map { it.first })
        assertEquals("it waits, as a message typed now would", listOf("first"), state(controller).waiting.map { it.text })
        assertEquals("and is the outbox's, as every message is", "first", port.kept.last().text)
        port.running = false
        port.end.complete(Unit)
        runCurrent()

        assertEquals(listOf("first", "second", "third", "first"), port.sent.map { it.first })
        assertEquals(emptyList<WaitingMessage>(), state(controller).waiting)
        controller.newChat()
    }

    @Test
    fun `retry behind a message that waits for the connection queues behind it`() = runTest {
        val port = Port()
        val controller = controller(port)
        say(controller, "first")
        val older = state(controller).turns[0]
        port.unsent = true
        say(controller, "waiting for the connection")
        assertTrue("not sent yet, and busy all the same", state(controller).unsent)
        port.unsent = false

        controller.retry(older)
        runCurrent()

        assertEquals("nothing goes behind it", listOf("first", "waiting for the connection"), port.sent.map { it.first })
        assertEquals(listOf("first"), state(controller).waiting.map { it.text })
        port.end.complete(Unit)
        runCurrent()

        assertEquals("it goes once Hermes has the message before it and its reply ended", listOf("first", "waiting for the connection", "first"), port.sent.map { it.first })
        controller.newChat()
    }

    @Test
    fun `a reference already in the prompt's text is not added a second time`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        port.running = true
        controller.edit("see the report")
        controller.send()
        runCurrent()
        val own = state(controller).turns.single()
        val id = own.sentAs!!
        // the rows, read while the turn runs here, hold the message with the reference in their text and end the turn;
        // the turn takes the row's text and keeps what was staged with it
        val row = TypedChatTurn("see the report [file:report.pdf]", "done", status = TypedChatTurn.Status.Complete, sentAs = id)
        val ids = Gateway.ResumeIds(emptyList(), listOf(listOf(id)))
        controller.resync(ChatResync(turns = listOf(row), running = false, askedAt = System.nanoTime(), ids = ids, turnIds = listOf(listOf(id))))
        runCurrent()
        port.running = false
        port.end.complete(Unit)
        runCurrent()
        val merged = state(controller).turns.single()
        assertEquals("see the report [file:report.pdf]", merged.prompt)
        assertEquals("[file:report.pdf]", merged.staged.single().ref)

        controller.retry(merged)
        runCurrent()

        assertEquals("the reference once", "see the report [file:report.pdf]", port.sent.last().first)
        controller.newChat()
    }

    @Test
    fun `a reference already in the prompt's text is not added a second time when the Retry waits for a reply`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        port.running = true
        controller.edit("see the report")
        controller.send()
        runCurrent()
        val own = state(controller).turns.single()
        val id = own.sentAs!!
        val row = TypedChatTurn("see the report [file:report.pdf]", "done", status = TypedChatTurn.Status.Complete, sentAs = id)
        val ids = Gateway.ResumeIds(emptyList(), listOf(listOf(id)))
        controller.resync(ChatResync(turns = listOf(row), running = false, askedAt = System.nanoTime(), ids = ids, turnIds = listOf(listOf(id))))
        runCurrent()
        port.running = false
        port.end.complete(Unit)
        runCurrent()
        val merged = state(controller).turns.single()
        assertEquals("see the report [file:report.pdf]", merged.prompt)
        assertEquals("[file:report.pdf]", merged.staged.single().ref)
        // a reply runs when Retry is tapped: the message waits behind it, and is composed when it goes
        port.running = true
        port.end = CompletableDeferred()
        say(controller, "meanwhile")
        assertTrue("a reply runs", state(controller).busy)

        controller.retry(merged)
        runCurrent()
        assertEquals(listOf("see the report [file:report.pdf]", "meanwhile"), port.sent.map { it.first })
        assertEquals(listOf("see the report [file:report.pdf]"), state(controller).waiting.map { it.text })
        port.running = false
        port.end.complete(Unit)
        runCurrent()

        assertEquals("the reference once, as it went the first time", "see the report [file:report.pdf]", port.sent.last().first)
        assertEquals(emptyList<WaitingMessage>(), state(controller).waiting)
        controller.newChat()
    }

    @Test
    fun `retry of an older turn Hermes is not known to have goes again under its id, with the text that went out`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        port.running = true
        controller.edit("see the report")
        controller.send()
        runCurrent()
        val lost = state(controller).turns.single()
        controller.stop()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, state(controller).turns.single().status)
        port.running = false
        say(controller, "second")

        controller.retry(lost)
        runCurrent()

        val (text, id) = port.sent.last()
        assertEquals("under its own id, which is safe", lost.sentAs, id)
        assertEquals("with the text that went out under it", "see the report [file:report.pdf]", text)
        assertEquals("[file:report.pdf]", port.handed.last().single().ref)
        controller.newChat()
    }
}
