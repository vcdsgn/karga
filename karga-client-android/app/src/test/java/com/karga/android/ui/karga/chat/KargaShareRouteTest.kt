package com.karga.android.ui.karga.chat

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.notify.NoticeOpen
import com.karga.android.net.SentPicture
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.attach.ShareFiles
import com.karga.android.ui.attach.ShareIntake
import com.karga.android.ui.attach.ShareIntent
import com.karga.android.ui.attach.Shared
import com.karga.android.ui.chat.ATTACH_FAILED_REASON
import com.karga.android.ui.chat.AttachOutcome
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.StagedAttachment
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.karga.demo.KargaDemoCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * A share from another app stands in the composer (BL-20), through the real route over a fake port: text, pictures,
 * files and what could not be taken, taken once the chat can hold them, with the drawer and the pages closed over
 * it, and nothing ever sent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaShareRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val files = ShareFiles()

    @Before
    fun install() {
        ShareIntake.clear()
        files.install(app)
    }

    @After
    fun reset() {
        scope.cancel()
        ShareIntake.clear()
    }

    /** The server as the chat sees it: the connection is the test's to change, a reply runs while [running] is set. */
    private open class Port : TypedChatPort {
        val link = MutableStateFlow(ConnectionNote.Online)
        override fun connection(): Flow<ConnectionNote> = link

        val sent = mutableListOf<String>()
        val attached = mutableListOf<String>()
        var running = false

        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            return if (running) flow { emit(TypedChatUpdate.Reply("working")); awaitCancellation() } else flow { emit(TypedChatUpdate.Complete) }
        }

        open override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> = send(text)

        open override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome {
            attached += name
            return AttachOutcome.Up("@file:$name")
        }

        /** The chat a launch restores: held until the test answers it; none when null. */
        var restoring: (suspend () -> ChatOpen)? = null
        override suspend fun history(): ChatOpen = restoring?.invoke() ?: ChatOpen.None

        val opened = mutableListOf<String>()

        /** A chat tapped in the drawer: held until the test answers it; open at once when null. */
        var openingChat: CompletableDeferred<ChatOpen>? = null
        override suspend fun openChat(id: String): ChatOpen {
            opened += id
            openingChat?.let { return it.await() }
            return ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete)))
        }

        override suspend fun chats(): ChatListRead = ChatListRead.Rows(listOf(ChatSummary(id = "stored-9", title = "A chat", startedAt = 1.0)))
    }

    /** The bots as the screens see them: the roster is the test's to give, late on a cold start. */
    private class Bots : KargaBotsPort by KargaBotsPort.None {
        override val ui = MutableStateFlow<KargaBotsUi?>(null)
        override fun switchTo(name: String, leavingChat: String?): String? {
            ui.value = ui.value?.copy(active = name)
            return null
        }
    }

    private fun roster(active: String, vararg bots: String): KargaBotsUi {
        val rows = bots.map { KargaBotRow(name = it, isDefault = it == bots.first()) }
        return KargaBotsUi(server = "studio", active = active, rail = rows, all = rows, rosterKnown = true)
    }

    private fun voice() = SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false })

    private fun mic() = object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }

    /** The request as the runtime keeps it, and what the runtime is told: null when it was taken or dropped. */
    private val open = MutableStateFlow<NoticeOpen?>(null)

    private lateinit var live: KargaLiveChat
    private lateinit var demo: DemoChat

    private fun show(port: Port, bots: KargaBotsPort = KargaBotsPort.None, withNotice: Boolean = false) {
        live = KargaLiveChat(scope, voice(), { SttSettings() }, port)
        compose.setContent {
            KargaChatRoutePreview(
                live,
                dictationOn = false,
                serverHost = "studio",
                bots = bots,
                noticeOpen = if (withNotice) open else null,
                onNoticeOpened = { taken -> open.compareAndSet(taken, null) },
            )
        }
        compose.waitForIdle()
    }

    /** The demo's route first (the ready-made conversation); the paired server's once [inDemo] is false. */
    private var inDemo by mutableStateOf(true)

    private fun showDemoThenPair(port: Port) {
        demo = DemoChat(scope, voice(), temp.root)
        live = KargaLiveChat(scope, voice(), { SttSettings() }, port)
        compose.setContent {
            if (inDemo) {
                KargaChatRoutePreview(demo.live, dictationOn = true, serverHost = KargaDemoCopy.STATUS, media = demo.media, demo = demo, bots = demo.bots, onQuitDemo = { inDemo = false })
            } else {
                KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio")
            }
        }
        compose.waitForIdle()
    }

    private fun intent(vararg uris: Uri, type: String? = "image/jpeg", text: String? = null): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type?.let { setType(it) }
            text?.let { putExtra(Intent.EXTRA_TEXT, it) }
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))
        }

    /** Another app shares [intent] into Karga, as the activity reads it. */
    private fun share(intent: Intent) {
        runBlocking { ShareIntent.read(app, intent) }
        compose.waitForIdle()
    }

    private fun state() = live.chat.state.value

    /** What the server answers for a stored chat. */
    private val aConversation = ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete)))
    private val WHEN_CONNECTED = KargaShareCopy.WHEN_CONNECTED

    /**
     * The tiles are ready. A picture's small copy is made off the main thread and comes back as a message to it, which
     * `waitUntil` alone never runs: a copy that took longer than the share's own wait was waited for in vain.
     */
    private fun ready() = compose.waitUntil(10_000) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        state().staged.all { it.attachment.state == KargaAttachState.Ready }
    }

    private fun runReply() {
        port.running = true
        compose.runOnIdle { live.chat.edit("go"); live.chat.send() }
        compose.waitForIdle()
        assertTrue("a reply runs", state().busy)
    }

    private fun endReply() {
        port.running = false
        compose.runOnIdle { live.chat.stop() }
        compose.waitForIdle()
    }

    private lateinit var port: Port

    @Test
    fun `text shared stands in the draft after what is typed, and nothing is sent`() {
        port = Port()
        show(port)
        compose.runOnIdle { live.chat.edit("hello") }
        share(intent(text = "https://example.com/a", type = "text/plain"))
        assertEquals("hello\nhttps://example.com/a", state().draft)
        assertTrue("nothing is sent", port.sent.isEmpty())
        assertEquals("taken once", emptyList<Shared>(), ShareIntake.pending.value)
    }

    @Test
    fun `text shared into an empty draft is the draft`() {
        port = Port()
        show(port)
        share(intent(text = "a link", type = "text/plain"))
        assertEquals("a link", state().draft)
    }

    @Test
    fun `a transcript that arrives later joins after the shared text`() {
        port = Port()
        show(port)
        share(intent(text = "https://example.com/a", type = "text/plain"))
        compose.runOnIdle { live.chat.acceptDictation("and what does it say") }
        compose.waitForIdle()
        assertEquals("https://example.com/a and what does it say", state().draft)
    }

    @Test
    fun `a picture is staged with its bytes, and the text shared with it joins the draft`() {
        port = Port()
        show(port)
        val uri = files.add("page.jpg", byteArrayOf(1, 2), name = "page.jpg")
        share(intent(uri, text = "see this"))
        val staged = state().staged.single()
        assertEquals("page.jpg", staged.attachment.name)
        assertEquals("2 B", staged.attachment.size)
        assertEquals(KargaAttachKind.Image, staged.attachment.kind)
        assertEquals("see this", state().draft)
        ready()
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun `several pictures are staged in the order shared`() {
        port = Port()
        show(port)
        val uris = listOf(files.add("a.jpg", byteArrayOf(1), name = "a.jpg"), files.add("b.jpg", byteArrayOf(2), name = "b.jpg"), files.add("c.jpg", byteArrayOf(3), name = "c.jpg"))
        share(intent(*uris.toTypedArray()))
        assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), state().staged.map { it.attachment.name })
    }

    @Test
    fun `eleven files shared - ten are staged and the line says so`() {
        port = Port()
        show(port)
        val uris = (1..11).map { files.add("p$it.jpg", byteArrayOf(1), name = "p$it.jpg") }
        share(intent(*uris.toTypedArray()))
        assertEquals((1..10).map { "p$it.jpg" }, state().staged.map { it.attachment.name })
        assertEquals("Only the first 10 files made it in.", state().composerNote)
    }

    @Test
    fun `a file over the limit is a refused tile that says why, and so is one that cannot be read`() {
        port = Port()
        show(port)
        val big = files.add("big.jpg", byteArrayOf(1), name = "big.jpg", size = ATTACH_LIMIT_BYTES + 1024)
        val gone = files.unopenable("gone.jpg", name = "gone.jpg")
        share(intent(big, gone))
        val staged = state().staged
        assertEquals(listOf("big.jpg", "gone.jpg"), staged.map { it.attachment.name })
        assertEquals(listOf("Too big · 10.0 MB, the limit is 10.0 MB", ATTACH_FAILED_REASON), staged.map { (it.attachment.state as KargaAttachState.Failed).reason })
        assertTrue("nothing is put up", port.attached.isEmpty())
    }

    @Test
    fun `a file goes up at once when the server is online and nothing runs`() {
        port = Port()
        show(port)
        val uri = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        share(intent(uri, type = "text/plain"))
        assertEquals(listOf("notes.txt"), port.attached)
        ready()
        assertEquals(KargaAttachKind.File, state().staged.single().attachment.kind)
        assertNull("nothing was said", state().composerNote)
    }

    @Test
    fun `a file while offline is kept with the line, and added when the connection is back`() {
        port = Port().apply { link.value = ConnectionNote.Unreachable }
        show(port)
        val uri = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        share(intent(uri, type = "text/plain"))
        assertTrue("kept back", state().staged.isEmpty())
        assertTrue("still in the intake", ShareIntake.pending.value.single() is Shared.Attachment)
        compose.waitUntil(10_000) { state().composerNote == WHEN_CONNECTED }
        compose.runOnIdle { port.link.value = ConnectionNote.Online }
        compose.waitForIdle()
        assertEquals(listOf("notes.txt"), port.attached)
        ready()
        assertEquals("taken", emptyList<Shared>(), ShareIntake.pending.value)
    }

    @Test
    fun `a file while a reply runs is kept with the line, and added when the reply has ended`() {
        port = Port()
        show(port)
        runReply()
        val uri = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        share(intent(uri, type = "text/plain"))
        assertTrue("kept back", state().staged.isEmpty())
        assertEquals("The file you shared gets added when this reply ends.", state().composerNote)
        endReply()
        assertEquals(listOf("notes.txt"), port.attached)
        ready()
        assertEquals("one tile, not failed", KargaAttachState.Ready, state().staged.single().attachment.state)
    }

    @Test
    fun `a picture is taken at once while offline and while a reply runs, and the file with it waits`() {
        port = Port().apply { link.value = ConnectionNote.Unreachable }
        show(port)
        runReply()
        val picture = files.add("p.jpg", byteArrayOf(1), name = "p.jpg")
        val file = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        // every line said, as it comes: it goes by itself, and a slow decode of the picture can outlast it
        val said = mutableListOf<String>()
        scope.launch { live.chat.state.collect { state -> state.composerNote?.let(said::add) } }
        share(intent(picture, file, type = "*/*"))
        assertEquals(listOf("p.jpg"), state().staged.map { it.attachment.name })
        ready()
        assertTrue("the file still waits", ShareIntake.pending.value.single() is Shared.Attachment)
        compose.waitUntil(10_000) { WHEN_CONNECTED in said }
    }

    @Test
    fun `a cold start with a file while online says nothing, and the tile comes once the chat is open`() {
        port = Port()
        val opening = CompletableDeferred<ChatOpen>()
        port.restoring = { opening.await() }
        show(port)
        assertTrue(state().loadingChat)
        val uri = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        share(intent(uri, type = "text/plain"))
        assertTrue("kept while the chat loads", state().staged.isEmpty())
        assertTrue("nothing goes up while a chat loads", port.attached.isEmpty())
        assertNull("no reply runs and the connection is up: nothing is said", state().composerNote)
        compose.runOnIdle { opening.complete(aConversation) }
        compose.waitUntil(10_000) { state().staged.isNotEmpty() }
        assertEquals(listOf("notes.txt"), port.attached)
        ready()
        assertNull("still nothing", state().composerNote)
    }

    @Test
    fun `an offline cold start with a picture - the line comes after two seconds, on screen over the loading chat`() {
        port = Port().apply { link.value = ConnectionNote.Reconnecting }
        port.restoring = { if (port.link.value == ConnectionNote.Online) aConversation else ChatOpen.NotConnected }
        show(port)
        assertTrue("the chat waits for the connection", state().loadingChat)
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        share(intent(uri, text = "see this"))
        assertTrue("kept: the chat loads with no connection", state().staged.isEmpty())
        assertEquals("", state().draft)
        compose.waitForIdle()
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("not at once", compose.onAllNodesWithText(WHEN_CONNECTED).fetchSemanticsNodes().isEmpty())
        compose.waitUntil(10_000) { compose.onAllNodesWithText(WHEN_CONNECTED).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(WHEN_CONNECTED).assertIsDisplayed()
        // the connection is back: the chat opens, and what was shared is taken into it
        compose.runOnIdle { port.link.value = ConnectionNote.Online }
        compose.waitUntil(10_000) { state().staged.isNotEmpty() }
        assertEquals("page.jpg", state().staged.single().attachment.name)
        assertEquals("see this", state().draft)
        assertEquals(emptyList<Shared>(), ShareIntake.pending.value)
    }

    @Test
    fun `a connection back within two seconds - the line is never said`() {
        port = Port().apply { link.value = ConnectionNote.Reconnecting }
        show(port)
        val uri = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        share(intent(uri, type = "text/plain"))
        assertTrue("kept for the moment", state().staged.isEmpty())
        compose.runOnIdle { port.link.value = ConnectionNote.Online }
        compose.waitForIdle()
        assertEquals(listOf("notes.txt"), port.attached)
        ready()
        Thread.sleep(2_500)
        compose.waitForIdle()
        assertNull("no line ever: the wait was a moment", state().composerNote)
        assertTrue(compose.onAllNodesWithText(WHEN_CONNECTED).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `a share offered just before a chat is tapped in the drawer waits for that chat`() {
        port = Port()
        val opening = CompletableDeferred<ChatOpen>()
        port.openingChat = opening
        show(port)
        val uri = files.add("notes.txt", byteArrayOf(1), name = "notes.txt", mime = "text/plain")
        // one turn of the main thread: the file is shared, and a chat is tapped before anything ran
        compose.runOnIdle {
            runBlocking { ShareIntent.read(app, intent(uri, type = "text/plain")) }
            live.chat.openChat("stored-9")
        }
        compose.waitForIdle()
        assertTrue("the chat is on its way", state().loadingChat)
        assertTrue("nothing goes up while a chat loads", port.attached.isEmpty())
        compose.runOnIdle { opening.complete(aConversation) }
        compose.waitUntil(10_000) { state().staged.isNotEmpty() }
        assertEquals(listOf("notes.txt"), port.attached)
        ready()
    }

    @Test
    fun `a cold start whose stored chat still loads - taken when it is open, and still there afterwards`() {
        port = Port()
        val opening = CompletableDeferred<ChatOpen>()
        port.restoring = { opening.await() }
        show(port)
        assertTrue("the chat is loading", state().loadingChat)
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        share(intent(uri, text = "see this"))
        assertTrue("not taken into a chat that is not there yet", state().staged.isEmpty())
        assertEquals("", state().draft)
        compose.runOnIdle { opening.complete(ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete)))) }
        compose.waitForIdle()
        assertEquals("page.jpg", state().staged.single().attachment.name)
        assertEquals("see this", state().draft)
        assertEquals(listOf("Hi"), state().turns.map { it.prompt })
        ready()
        assertEquals("still there once the chat has settled", "page.jpg", state().staged.single().attachment.name)
    }

    @Test
    fun `a share into a chat being opened from the drawer waits for it`() {
        port = Port()
        val opening = CompletableDeferred<ChatOpen>()
        port.openingChat = opening
        show(port)
        compose.runOnIdle { live.chat.edit("typed"); live.chat.openChat("stored-9") }
        compose.waitForIdle()
        assertTrue("the chat is on its way", state().loadingChat)
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        share(intent(uri, text = "see this"))
        assertTrue("not taken into a chat that is not there yet", state().staged.isEmpty())
        compose.runOnIdle { opening.complete(ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete)))) }
        compose.waitUntil(10_000) { !state().loadingChat }
        assertEquals("page.jpg", state().staged.single().attachment.name)
        assertEquals("typed\nsee this", state().draft)
    }

    @Test
    fun `the drawer closes over a share`() {
        port = Port()
        show(port)
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        share(intent(text = "https://example.com/a", type = "text/plain"))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("New chat").fetchSemanticsNodes().isEmpty() }
        assertEquals("https://example.com/a", state().draft)
    }

    @Test
    fun `Settings closes over a share`() {
        port = Port()
        show(port)
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Approvals").fetchSemanticsNodes().isNotEmpty() }
        share(intent(text = "https://example.com/a", type = "text/plain"))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Approvals").fetchSemanticsNodes().isEmpty() }
        assertEquals("https://example.com/a", state().draft)
    }

    @Test
    fun `a share is not taken in the demo, and the paired route takes it later`() {
        port = Port()
        showDemoThenPair(port)
        share(intent(text = "https://example.com/a", type = "text/plain"))
        assertEquals("the demo's composer stays as it is", "", demo.live.chat.state.value.draft)
        assertEquals(1, ShareIntake.pending.value.size)
        // Quit demo: the route is composed again, over the paired server
        compose.runOnIdle { inDemo = false }
        compose.waitForIdle()
        assertEquals("https://example.com/a", state().draft)
        assertEquals("taken", emptyList<Shared>(), ShareIntake.pending.value)
    }

    @Test
    fun `a tapped notice that waits holds the share until its chat is open`() {
        port = Port()
        val bots = Bots()
        show(port, bots, withNotice = true)
        // the notice named karga's chat; the server has not named its bots yet
        compose.runOnIdle { open.value = NoticeOpen(bot = "karga", storedId = "stored-9") }
        compose.waitForIdle()
        assertEquals("the request waits for the roster", emptyList<String>(), port.opened)
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        share(intent(uri, text = "see this"))
        assertTrue("held: the notice's chat, once open, is a state of its own", state().staged.isEmpty())
        compose.runOnIdle { bots.ui.value = roster("karga", "karga") }
        compose.waitUntil(10_000) { !state().loadingChat && state().staged.isNotEmpty() }
        assertEquals(listOf("stored-9"), port.opened)
        assertEquals("page.jpg", state().staged.single().attachment.name)
        assertEquals("see this", state().draft)
    }

    /** BL-63: what is shared stands in the composer of the chat on screen, and goes with its text to the chat tapped in the drawer. */
    @Test
    fun `a picture shared, then a chat tapped in the drawer, is sent there with its text`() {
        val handed = mutableListOf<List<StagedAttachment>>()
        port = object : Port() {
            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome =
                if (mime.startsWith("image/")) AttachOutcome.Up(null, "/home/user/cache/images/$name", mime) else AttachOutcome.Up("@file:$name")
            override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> {
                handed += staged
                return super.send(text, pictures, id, staged)
            }
        }
        show(port)
        val uri = files.add("page.jpg", byteArrayOf(1, 2), name = "page.jpg")
        share(intent(uri, text = "see this"))
        ready()
        assertEquals("the picture is up, where the server keeps it for its message", "/home/user/cache/images/page.jpg", state().staged.single().path)

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("A chat").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("New chat").fetchSemanticsNodes().isEmpty() }
        compose.waitUntil(10_000) { !state().loadingChat }
        assertEquals(listOf("stored-9"), port.opened)
        compose.runOnIdle {
            assertEquals("the chat is on screen", listOf("Hi"), state().turns.map { it.prompt })
            assertEquals("with the draft", "see this", state().draft)
            val tile = state().staged.single()
            assertEquals("and the picture, Ready with its bytes for its message's send there", "page.jpg", tile.attachment.name)
            assertEquals(KargaAttachState.Ready, tile.attachment.state)
            assertNotNull(tile.held)
            assertNull("its place was the chat before's", tile.path)
        }

        compose.runOnIdle { live.chat.send() }
        compose.waitForIdle()
        assertEquals("the message is sent there", listOf("see this"), port.sent)
        assertEquals("and has the picture", listOf("page.jpg"), handed.single().map { it.attachment.name })
        assertNotNull("with its bytes, for the port to put up right before it", handed.single().single().held)
        assertEquals(emptyList<StagedAttachment>(), state().staged)
    }

    @Test
    fun `the picker with a provider that throws gives a failed tile, and no crash`() {
        port = Port()
        show(port)
        val uri = files.refusing("locked.pdf", name = "locked.pdf")
        files.throwsOnQuery = true
        compose.onNodeWithContentDescription("Attach").performClick()
        compose.onNodeWithText("Files").performClick()
        val picked = shadowOf(compose.activity).getNextStartedActivityForResult()
        compose.runOnIdle { shadowOf(compose.activity).receiveResult(picked.intent, Activity.RESULT_OK, Intent().setData(uri)) }
        compose.waitUntil(10_000) { state().staged.isNotEmpty() }
        val tile = state().staged.single().attachment
        assertEquals("locked.pdf", tile.name)
        assertEquals(KargaAttachState.Failed(ATTACH_FAILED_REASON), tile.state)
        assertEquals(KargaAttachKind.File, tile.kind)
    }
}
