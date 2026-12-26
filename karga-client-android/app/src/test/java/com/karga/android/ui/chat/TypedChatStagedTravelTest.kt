package com.karga.android.ui.chat

import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaBotRow
import com.karga.android.ui.karga.chat.KargaBotsPort
import com.karga.android.ui.karga.chat.KargaBotsUi
import com.karga.android.ui.karga.chat.KargaBotSwitcher
import com.karga.android.ui.karga.chat.KargaChatCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-63: what is staged in the composer goes with the text it stands beside: to the chat opened from the drawer, over
 * a running reply or not, and back to its own bot's composer after a switch of bots; nothing staged is gone without a
 * word. A picture travels with its bytes, and on the older wire comes off the session it was put on; a file goes up
 * again in the chat it travels to, since its reference belongs to the chat before. On both wires.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatStagedTravelTest {

    /**
     * A port that notes what leaves the phone. [ids] is the wire's word; a reply runs until the test ends it while
     * [running] is set; each upload is answered as [answer] says, unless its number is held in [gates]; each open as
     * [answerOpen] says.
     */
    private class Port(private val ids: Boolean = true) : TypedChatPort {
        val attached = mutableListOf<String>()
        val detached = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val handed = mutableListOf<List<StagedAttachment>>()
        val sent = mutableListOf<String>()
        val link = MutableStateFlow(ConnectionNote.Online)
        var outbox: List<HeldMessage> = emptyList()
        var running = false
        var answerOpen: suspend (String) -> ChatOpen = { ChatOpen.Opened(emptyList()) }

        /** A file's reference is a new one at each upload, as Hermes makes it for the chat it goes up in. */
        var answer: (name: String, mime: String, upload: Int) -> AttachOutcome = { name, mime, upload ->
            if (mime.startsWith("image/")) AttachOutcome.Up(null, path = "/home/user/cache/images/$name", mime = mime)
            else AttachOutcome.Up("[file:$name]" + if (upload > 1) "-$upload" else "")
        }

        /** The uploads held until the test lets them, by their number. */
        val gates = HashMap<Int, CompletableDeferred<Unit>>()

        override fun repeatsUnderId(): Boolean? = ids
        override fun connection(): Flow<ConnectionNote> = link
        override suspend fun held(): List<HeldMessage> = outbox

        override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome {
            attached += name
            gates[attached.size]?.await()
            return answer(name, mime, attached.count { it == name })
        }

        override suspend fun detach(path: String): Boolean {
            detached += path
            return true
        }

        override suspend fun openChat(id: String): ChatOpen {
            opened += id
            return answerOpen(id)
        }

        override fun send(text: String): Flow<TypedChatUpdate> =
            if (running) flow { emit(TypedChatUpdate.Delta("working")); awaitCancellation() } else flowOf(TypedChatUpdate.Complete)

        override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> {
            sent += text
            handed += staged
            return send(text)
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

    private fun TypedChatController.staged(name: String) = state.value.staged.single { it.attachment.name == name }

    @Test
    fun `a picture and a file staged go with the draft to the chat opened, and are sent there`() = runTest {
        val port = Port()
        val controller = controller(port)
        picture(controller)
        file(controller)
        controller.edit("see this")
        assertEquals("[file:report.pdf]", controller.staged("report.pdf").ref)

        assertTrue(controller.openChat("chat-2"))
        assertEquals("the draft stays", "see this", controller.state.value.draft)
        assertEquals(listOf("shot.png", "report.pdf"), controller.state.value.staged.map { it.attachment.name })
        assertEquals("the picture is Ready with its bytes, for its message's send to put up in that chat", KargaAttachState.Ready, controller.staged("shot.png").attachment.state)
        assertNotNull(controller.staged("shot.png").held)
        assertNull("its place in the chat before is not named there", controller.staged("shot.png").path)
        assertNull(controller.staged("shot.png").mime)
        assertEquals("the file is going up again", KargaAttachState.Uploading(null), controller.staged("report.pdf").attachment.state)
        assertNull("its reference belonged to the chat before", controller.staged("report.pdf").ref)
        assertEquals("nothing goes up while the chat loads", listOf("shot.png", "report.pdf"), port.attached)
        runCurrent()

        assertEquals(listOf("chat-2"), port.opened)
        assertEquals("the file goes up again once that chat is open", listOf("shot.png", "report.pdf", "report.pdf"), port.attached)
        assertEquals(KargaAttachState.Ready, controller.staged("report.pdf").attachment.state)
        assertEquals("with the reference made for that chat", "[file:report.pdf]-2", controller.staged("report.pdf").ref)
        assertEquals("and nothing comes off the server on the wire of ids", emptyList<String>(), port.detached)

        controller.send()
        runCurrent()
        assertEquals("the message goes there, with the file's new reference in its text", listOf("see this [file:report.pdf]-2"), port.sent)
        val handed = port.handed.single()
        assertEquals(listOf("shot.png", "report.pdf"), handed.map { it.attachment.name })
        assertNull("the picture goes up inside this send", handed[0].path)
        assertNotNull(handed[0].held)
        assertEquals("[file:report.pdf]-2", handed[1].ref)
        assertEquals(emptyList<StagedAttachment>(), controller.state.value.staged)
    }

    @Test
    fun `on the older wire the picture that is up comes off the chat before's session and says so, and the file goes up again`() = runTest {
        val port = Port(ids = false)
        val controller = controller(port)
        picture(controller)
        file(controller)
        controller.edit("see this")
        assertNull("as before: the older wire lets the bytes go at the upload", controller.staged("shot.png").held)

        controller.openChat("chat-2")
        runCurrent()
        assertEquals("the next prompt in the chat before must not take it", listOf("/home/user/cache/images/shot.png"), port.detached)
        val picture = controller.staged("shot.png")
        assertEquals("nothing is left to send it by: the tile says to attach it again, or remove it", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN_OR_REMOVE), picture.attachment.state)
        assertNull("no longer the server's", picture.path)
        assertEquals(KargaAttachState.Ready, controller.staged("report.pdf").attachment.state)
        assertEquals("[file:report.pdf]-2", controller.staged("report.pdf").ref)
        assertEquals("see this", controller.state.value.draft)

        // the cross is how a person sends without it
        controller.removeAttachment(picture.id)
        controller.send()
        runCurrent()
        assertEquals(listOf("see this [file:report.pdf]-2"), port.sent)
        assertEquals(listOf("report.pdf"), port.handed.single().map { it.attachment.name })
    }

    @Test
    fun `on the older wire a picture that stayed on the phone travels Ready with its bytes, and nothing is detached`() = runTest {
        val port = Port(ids = false).apply { answer = { name, mime, _ -> if (mime.startsWith("image/")) AttachOutcome.Lost else AttachOutcome.Up("[file:$name]") } }
        val controller = controller(port)
        picture(controller)
        controller.edit("see this")
        assertNotNull("added with no connection: Ready with its bytes", controller.staged("shot.png").held)

        controller.openChat("chat-2")
        runCurrent()
        val picture = controller.staged("shot.png")
        assertEquals(KargaAttachState.Ready, picture.attachment.state)
        assertNotNull("it goes up inside its message's send there", picture.held)
        assertEquals("nothing was ever up", emptyList<String>(), port.detached)
        assertEquals("and nothing goes up before its message", listOf("shot.png"), port.attached)
        controller.edit("see this")
        controller.send()
        runCurrent()
        assertNull("it goes up inside its message's send there", port.handed.single().single().path)
        assertNotNull(port.handed.single().single().held)
    }

    @Test
    fun `what is staged goes along over a running reply, to the chat opened and to the new chat when it cannot be opened`() = runTest {
        val port = Port().apply { running = true }
        val controller = controller(port, running = true)
        picture(controller)
        file(controller)
        controller.edit("see this")

        controller.openChat("chat-2")
        runCurrent()
        assertEquals("the chat before is left: nothing of it is on screen", emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertEquals("see this", controller.state.value.draft)
        assertEquals(KargaAttachState.Ready, controller.staged("shot.png").attachment.state)
        assertNotNull(controller.staged("shot.png").held)
        assertEquals("the file that waited behind the reply goes up in the chat opened, once it is open", listOf("report.pdf"), port.attached)
        assertEquals("[file:report.pdf]", controller.staged("report.pdf").ref)
        controller.send()
        runCurrent()
        assertEquals(listOf("look at the server", "see this [file:report.pdf]"), port.sent)

        // over a running reply, a chat that cannot be opened leaves a new chat: what is staged is there, once
        controller.newChat()
        runCurrent()
        controller.edit("run again")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.busy)
        picture(controller, "two.png")
        controller.edit("and this")
        port.answerOpen = { ChatOpen.Failed("not_found") }
        controller.openChat("missing")
        controller.addAttachment("three.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        val state = controller.state.value
        assertTrue("the line says the chat did not open", state.openFailed)
        assertNull(state.openId)
        assertEquals("the chat that ran is left: a new chat, never that one half followed", emptyList<TypedChatTurn>(), state.turns)
        assertEquals("and this", state.draft)
        assertEquals("each tile once, the one staged before and the one staged while it loaded", listOf("two.png", "three.png"), state.staged.map { it.attachment.name })
        assertTrue(state.staged.all { it.attachment.state == KargaAttachState.Ready && it.held != null })
        port.running = false
    }

    @Test
    fun `a chat that cannot be opened leaves what was staged in the composer while it loads, and the chat before gets it back once`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.openChat("chat-1")
        runCurrent()
        picture(controller)
        file(controller)
        controller.edit("see this")
        val pictureId = controller.staged("shot.png").id

        port.answerOpen = { ChatOpen.Failed("not_found") }
        controller.openChat("missing")
        assertEquals("not gone while the chat loads", listOf("shot.png", "report.pdf"), controller.state.value.staged.map { it.attachment.name })
        assertEquals("see this", controller.state.value.draft)
        runCurrent()

        val state = controller.state.value
        assertEquals("chat-1", state.openId)
        assertTrue(state.openFailed)
        assertEquals("the chat before's tiles are back, each once", listOf("shot.png", "report.pdf"), state.staged.map { it.attachment.name })
        assertEquals("the picture keeps its bytes", pictureId, state.staged[0].id)
        assertNotNull(state.staged[0].held)
        assertEquals("the file went up again, in the chat that stayed", "[file:report.pdf]-2", state.staged[1].ref)
        assertEquals("see this", state.draft)
    }

    @Test
    fun `an upload under way as the chat changes has its answer dropped, and the tile starts again in the new chat`() = runTest {
        val port = Port()
        port.gates[1] = CompletableDeferred()
        val opening = CompletableDeferred<ChatOpen>()
        port.answerOpen = { opening.await() }
        val controller = controller(port)
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        val first = controller.state.value.staged.single()
        assertEquals(KargaAttachState.Uploading(null), first.attachment.state)

        controller.openChat("chat-2")
        val travelled = controller.state.value.staged.single()
        assertTrue("the tile travels, under an id of its own", travelled.id != first.id)
        assertEquals(KargaAttachState.Uploading(null), travelled.attachment.state)
        assertEquals("shot.png", travelled.attachment.name)
        assertEquals("nothing more goes up while the chat loads", listOf("shot.png"), port.attached)

        // the first upload's answer comes before the open lands
        port.gates.getValue(1).complete(Unit)
        runCurrent()
        assertEquals("it lands on nothing: the tile is still going up", KargaAttachState.Uploading(null), controller.state.value.staged.single().attachment.state)
        assertEquals(travelled.id, controller.state.value.staged.single().id)
        assertEquals("and nothing more goes up before the chat is open", listOf("shot.png"), port.attached)
        assertEquals("and nothing comes off the server on the wire of ids", emptyList<String>(), port.detached)

        // the chat is open: the tile starts again there
        opening.complete(ChatOpen.Opened(emptyList()))
        runCurrent()
        assertEquals(listOf("shot.png", "shot.png"), port.attached)
        val again = controller.state.value.staged.single()
        assertEquals("no tile stays uploading", KargaAttachState.Ready, again.attachment.state)
        assertEquals(travelled.id, again.id)
        assertEquals("/home/user/cache/images/shot.png", again.path)
        assertNotNull(again.held)
    }

    @Test
    fun `on the older wire the answer of an upload left behind comes off the session it went up on`() = runTest {
        val port = Port(ids = false)
        port.gates[1] = CompletableDeferred()
        val controller = controller(port)
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(8))
        runCurrent()
        controller.openChat("chat-2")
        runCurrent()
        assertEquals("the new chat is open: the tile started again there", listOf("shot.png", "shot.png"), port.attached)
        assertEquals(KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)

        // the upload the chat before started ends after the switch: its picture would go with the next prompt there
        port.gates.getValue(1).complete(Unit)
        runCurrent()
        assertEquals(listOf("/home/user/cache/images/shot.png"), port.detached)
        assertEquals("and nothing lands on the tile", KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)
    }

    @Test
    fun `a tile that failed stays as it is`() = runTest {
        val port = Port().apply { answer = { _, _, _ -> AttachOutcome.Refused } }
        val controller = controller(port)
        picture(controller, "big.png")
        file(controller, "huge.zip")
        val before = controller.state.value.staged
        assertEquals(KargaAttachState.Failed(ATTACH_FAILED_REASON), before[0].attachment.state)

        controller.openChat("chat-2")
        runCurrent()
        assertEquals(before, controller.state.value.staged)
        assertEquals("nothing goes up again", listOf("big.png", "huge.zip"), port.attached)
        assertEquals(emptyList<String>(), port.detached)
    }

    @Test
    fun `a file and a picture the phone has no bytes of are marked to be attached again, and the picture keeps its place on the wire of ids`() = runTest {
        val port = Port()
        // a message that waited, as the outbox brings it: a file by its reference, a picture by its place, no bytes kept
        port.outbox = listOf(HeldMessage(WaitingMessage("see this", staged = listOf(
            StagedAttachment(7, KargaAttachment("report.pdf", "12 KB", KargaAttachKind.File, KargaAttachState.Ready), ref = "[file:report.pdf]"),
            StagedAttachment(8, KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready), ref = null, path = "/home/user/cache/images/upload-1.png", mime = "image/png"),
        ), id = "s1"), sent = false))
        val controller = controller(port)
        // the message comes back on the line of a chat whose reply runs, and Stop gives it to the composer
        port.answerOpen = { ChatOpen.Opened(listOf(TypedChatTurn(prompt = "from the Mac", reply = "so far", status = TypedChatTurn.Status.Sending, turnId = "joined"))) }
        controller.openChat("chat-1")
        runCurrent()
        assertEquals(1, controller.state.value.waiting.size)
        controller.stop()
        runCurrent()
        assertEquals(2, controller.state.value.staged.size)
        assertEquals(KargaAttachState.Ready, controller.staged("report.pdf").attachment.state)
        port.answerOpen = { ChatOpen.Opened(emptyList()) }

        controller.openChat("chat-2")
        runCurrent()
        val file = controller.staged("report.pdf")
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN_OR_REMOVE), file.attachment.state)
        assertNull("its reference was the chat before's", file.ref)
        val picture = controller.staged("shot.png")
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN_OR_REMOVE), picture.attachment.state)
        assertEquals("kept: the server keeps it for the message that names it, and nothing does", "/home/user/cache/images/upload-1.png", picture.path)
        assertEquals("nothing goes up", emptyList<String>(), port.attached)
    }

    @Test
    fun `a file whose second upload fails is marked, and Send keeps the message in the composer with the line`() = runTest {
        val port = Port().apply { answer = { name, mime, upload -> if (mime.startsWith("image/")) AttachOutcome.Up(null, "/home/user/cache/images/$name", mime) else if (upload == 1) AttachOutcome.Up("[file:$name]") else AttachOutcome.Refused } }
        val controller = controller(port)
        picture(controller)
        file(controller)
        controller.edit("see this")

        controller.openChat("chat-2")
        runCurrent()
        assertEquals(listOf("shot.png", "report.pdf", "report.pdf"), port.attached)
        assertEquals(KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN_OR_REMOVE), controller.staged("report.pdf").attachment.state)
        assertEquals("the picture is still the phone's", KargaAttachState.Ready, controller.staged("shot.png").attachment.state)

        controller.send()
        runCurrent()
        assertEquals("nothing goes out", emptyList<String>(), port.sent)
        assertEquals("see this", controller.state.value.draft)
        assertEquals(KargaChatCopy.ATTACH_FAILED_NOTE, controller.state.value.composerNote)
    }

    @Test
    fun `a file goes up again in the new chat once that chat is open and online`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        controller.edit("see this")
        port.link.value = ConnectionNote.Unreachable

        controller.openChat("chat-2")
        runCurrent()
        assertEquals("the chat is open, the connection is not: the tile waits, going up", KargaAttachState.Uploading(null), controller.staged("report.pdf").attachment.state)
        assertEquals("nothing is asked", listOf("report.pdf"), port.attached)
        controller.send()
        runCurrent()
        assertEquals("a tile still going up holds the message, silently, as on an idle chat", emptyList<String>(), port.sent)
        assertEquals("see this", controller.state.value.draft)

        port.link.value = ConnectionNote.Online
        runCurrent()
        assertEquals(listOf("report.pdf", "report.pdf"), port.attached)
        assertEquals(KargaAttachState.Ready, controller.staged("report.pdf").attachment.state)
        controller.send()
        runCurrent()
        assertEquals(listOf("see this [file:report.pdf]-2"), port.sent)
    }

    @Test
    fun `a file that travels into a chat where a reply runs goes up when that reply has ended, and never as a picture`() = runTest {
        val port = Port()
        val controller = controller(port)
        file(controller)
        port.answerOpen = { ChatOpen.Opened(listOf(com.karga.android.ui.chat.TypedChatTurn("a question", "work", turnId = "t1"))) }
        controller.openChat("chat-2")
        runCurrent()
        assertTrue("a reply runs there", controller.state.value.busy)
        assertEquals("it waits, going up", KargaAttachState.Uploading(null), controller.staged("report.pdf").attachment.state)
        assertEquals("nothing is asked yet", listOf("report.pdf"), port.attached)

        controller.stop()
        runCurrent()
        assertEquals("the reply is over: it goes up", listOf("report.pdf", "report.pdf"), port.attached)
        assertEquals(KargaAttachState.Ready, controller.staged("report.pdf").attachment.state)
        assertEquals("no bytes that a send would put up as a picture", null, controller.staged("report.pdf").held)
    }

    @Test
    fun `a switch of bots keeps text and staged per bot, and a file goes up again in its own bot's chat on the way back`() = runTest {
        val port = Port()
        val controller = controller(port)
        val rows = listOf(KargaBotRow("karga", isDefault = true), KargaBotRow("ops"))
        val lastOpen = HashMap<String, String>()
        val bots = object : KargaBotsPort by KargaBotsPort.None {
            override val ui = MutableStateFlow<KargaBotsUi?>(KargaBotsUi(server = "192.0.2.10", active = "ops", rail = rows, all = rows))
            override fun switchTo(name: String, leavingChat: String?): String? {
                ui.value?.active?.let { leavingChat?.let { chat -> lastOpen[it] = chat } }
                ui.value = ui.value?.copy(active = name)
                return lastOpen[name]
            }
        }
        val switcher = KargaBotSwitcher(bots, controller)
        controller.openChat("ops-chat")
        runCurrent()
        file(controller, "ops.pdf")
        controller.edit("for ops")
        assertEquals("[file:ops.pdf]", controller.staged("ops.pdf").ref)

        switcher.switchTo("karga")
        runCurrent()
        assertEquals("a new chat in karga, empty", "", controller.state.value.draft)
        assertEquals(emptyList<StagedAttachment>(), controller.state.value.staged)
        file(controller, "karga.pdf")
        controller.edit("for karga")

        switcher.switchTo("ops")
        runCurrent()
        assertEquals("that bot's chat, read again", listOf("ops-chat", "ops-chat"), port.opened)
        assertEquals("for ops", controller.state.value.draft)
        val ops = controller.staged("ops.pdf")
        assertEquals("the file of that bot is back, with the reference made for its chat", KargaAttachState.Ready, ops.attachment.state)
        assertEquals("[file:ops.pdf]-2", ops.ref)
        assertEquals(listOf("ops.pdf", "karga.pdf", "ops.pdf"), port.attached)

        switcher.switchTo("karga")
        runCurrent()
        assertEquals("karga's chat was a new one: a new one again, with what was typed there", "for karga", controller.state.value.draft)
        assertEquals("[file:karga.pdf]-2", controller.staged("karga.pdf").ref)
        assertEquals(listOf("ops.pdf", "karga.pdf", "ops.pdf", "karga.pdf"), port.attached)
    }

    @Test
    fun `a new chat clears text and files both`() = runTest {
        val port = Port()
        val controller = controller(port)
        picture(controller)
        file(controller)
        controller.edit("see this")
        controller.newChat()
        runCurrent()
        assertEquals("", controller.state.value.draft)
        assertEquals(emptyList<StagedAttachment>(), controller.state.value.staged)
    }
}
