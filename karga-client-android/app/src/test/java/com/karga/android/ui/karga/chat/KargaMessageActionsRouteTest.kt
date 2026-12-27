package com.karga.android.ui.karga.chat

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.notify.NoticeOpen
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.KargaChatStateCopy
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * The actions under a reply act on the reply they stand under, old or new (BL-21, F10.04), through the real route over a
 * fake port: Copy, Select text, Retry and Branch from here from the icons and from the message sheet, which closes on
 * every one of them; Back on the sheet and on the Select text page closes that alone; no Branch where the server cannot
 * branch at a row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaMessageActionsRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    private fun complete(prompt: String, reply: String, row: Long? = null) = TypedChatTurn(prompt, reply, status = TypedChatTurn.Status.Complete, replyRow = row)

    private val conversation = listOf(complete("first question", "first answer", row = 11), complete("second question", "second answer", row = 12))

    /** The server as the chat sees it: a stored conversation, sends, branches at rows, and the chats it opens. */
    private class Port : TypedChatPort {
        val sent = mutableListOf<String>()
        val branched = mutableListOf<Pair<Long, String>>()
        val opened = mutableListOf<String>()

        /** What the server answers a branch: a new chat under the row's name, unless the test says otherwise. */
        var branchAnswer: suspend (Long, String) -> ChatBranchResult = { row, _ -> ChatBranchResult.Created("child-$row") }

        /** Whether the wire is one that branches at rows. */
        var branchable = true
        var rows: List<TypedChatTurn> = emptyList()

        override fun repeatsUnderId(): Boolean = true
        override fun branchesAtRows(): Boolean = branchable

        override suspend fun branchAt(row: Long, requestKey: String): ChatBranchResult {
            branched += row to requestKey
            return branchAnswer(row, requestKey)
        }

        override suspend fun history(): ChatOpen = ChatOpen.Opened(rows)

        override suspend fun openChat(id: String): ChatOpen {
            opened += id
            return ChatOpen.Opened(listOf(TypedChatTurn("in $id", "the child's reply", status = TypedChatTurn.Status.Complete, replyRow = 99)))
        }

        override suspend fun chats(): ChatListRead = ChatListRead.Rows(listOf(ChatSummary(id = "another chat", title = "Another chat", startedAt = 1.0)))

        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            return flowOf(TypedChatUpdate.Complete)
        }
    }

    /** The bots as the screens see them, for a tapped notice: the roster is the test's to give. */
    private class Bots : KargaBotsPort by KargaBotsPort.None {
        override val ui = MutableStateFlow<KargaBotsUi?>(null)
        override fun switchTo(name: String, leavingChat: String?): String? {
            ui.value = ui.value?.copy(active = name)
            return null
        }
    }

    private fun mic() = object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private val open = MutableStateFlow<NoticeOpen?>(null)
    private lateinit var live: KargaLiveChat

    private fun show(port: Port, bots: KargaBotsPort = KargaBotsPort.None, withNotice: Boolean = false) {
        live = KargaLiveChat(scope, SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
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
        compose.waitUntil(10_000) { live.chat.state.value.turns.isNotEmpty() }
        compose.waitForIdle()
    }

    /** An icon under a reply: the older turn's (higher on screen) or the last one's. */
    private fun icon(label: String, older: Boolean): SemanticsNodeInteraction {
        val nodes = compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes()
        val index = nodes.indices.sortedBy { nodes[it].boundsInRoot.top }.let { if (older) it.first() else it.last() }
        return compose.onAllNodesWithContentDescription(label)[index]
    }

    /** Opens the message sheet of a reply from its More icon. */
    private fun sheetOf(older: Boolean) {
        icon("More", older).performClick()
        compose.onNodeWithText(KargaAgentCopy.MESSAGE_TITLE).assertIsDisplayed()
    }

    private fun sheetShown() = compose.onAllNodesWithText(KargaAgentCopy.MESSAGE_TITLE).fetchSemanticsNodes().isNotEmpty()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun clipboard(): String? =
        (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip?.getItemAt(0)?.coerceToText(compose.activity)?.toString()

    private fun back() = compose.activity.onBackPressedDispatcher.onBackPressed()

    private fun prompts() = live.chat.state.value.turns.map { it.prompt }

    @Test
    fun `Copy from the sheet copies that reply, old or new, and the sheet closes`() {
        val port = Port().apply { rows = conversation }
        show(port)
        for (older in listOf(true, false)) {
            sheetOf(older)
            compose.onNodeWithText(KargaAgentCopy.COPY).performClick()
            compose.waitForIdle()
            assertEquals("the reply the sheet stood under", if (older) "first answer" else "second answer", clipboard())
            assertFalse("closed on the action", sheetShown())
            compose.onNodeWithText(KargaRouteCopy.COPIED).assertIsDisplayed()
        }
        compose.runOnIdle { assertEquals("nothing is sent", emptyList<String>(), port.sent) }
    }

    @Test
    fun `Copy from the icon copies that reply as it reads`() {
        val port = Port().apply {
            rows = listOf(complete("first question", "The report is attached.\n\nMEDIA:/home/user/backup-report.pdf", row = 11), complete("second question", "second answer", row = 12))
        }
        show(port)
        icon("Copy", older = true).performClick()
        compose.waitForIdle()
        assertEquals("the prose as it reads, without the file's tag", "The report is attached.", clipboard())
        icon("Copy", older = false).performClick()
        compose.waitForIdle()
        assertEquals("second answer", clipboard())
    }

    @Test
    fun `Select text opens that reply in a page of its own, and Back closes that page alone`() {
        val port = Port().apply { rows = conversation }
        show(port)
        for ((older, text) in listOf(true to "first answer", false to "second answer")) {
            sheetOf(older)
            compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).assertIsDisplayed()
            // the chat is still composed under the page, its reply among the rest: the page's text is the last of them
            compose.onAllNodesWithText(text).onLast().assertIsDisplayed()
            assertFalse("the sheet closed on the action", sheetShown())
            assertEquals("the chat is still under it", listOf("first question", "second question"), prompts())
            back()
            compose.waitForIdle()
            assertFalse("the page is gone", shown(KargaAgentCopy.SELECT_TEXT))
            compose.onNodeWithText("first question").assertIsDisplayed()
            assertEquals("and nothing else closed", listOf("first question", "second question"), prompts())
        }
    }

    @Test
    fun `Back on the sheet closes the sheet alone`() {
        val port = Port().apply { rows = conversation }
        show(port)
        sheetOf(older = true)
        back()
        compose.waitForIdle()
        assertFalse(sheetShown())
        compose.onNodeWithText("first answer").assertIsDisplayed()
        compose.onNodeWithText("first question").assertIsDisplayed()
    }

    @Test
    fun `Retry from the sheet and from the icon sends that turn's prompt, old or new`() {
        val port = Port().apply { rows = conversation }
        show(port)
        sheetOf(older = true)
        compose.onNodeWithText(KargaChatCopy.RETRY).performClick()
        compose.waitForIdle()
        assertEquals(listOf("first question"), port.sent)
        assertFalse("closed on the action", sheetShown())
        sheetOf(older = false)
        compose.onNodeWithText(KargaChatCopy.RETRY).performClick()
        compose.waitForIdle()
        icon("Retry", older = true).performClick()
        compose.waitForIdle()
        icon("Retry", older = false).performClick()
        compose.waitForIdle()
        assertEquals(listOf("first question", "second question", "first question", "second question"), port.sent)
        assertEquals("each as a turn of its own under the turns", listOf("first question", "second question", "first question", "second question", "first question", "second question"), prompts())
    }

    @Test
    fun `Retry from the banner of an older interrupted turn sends that turn's prompt`() {
        val port = Port().apply {
            rows = listOf(TypedChatTurn("first question", "part of an answer", status = TypedChatTurn.Status.Interrupted), complete("second question", "second answer", row = 12))
        }
        show(port)
        compose.onNodeWithText(KargaChatStateCopy.INTERRUPTED).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.RETRY).performClick()
        compose.waitForIdle()
        assertEquals(listOf("first question"), port.sent)
    }

    @Test
    fun `Branch from the sheet and from the icon branches at that reply's row, and the new chat opens over this one`() {
        val port = Port().apply { rows = conversation }
        show(port)
        sheetOf(older = true)
        compose.onNodeWithText(KargaAgentCopy.BRANCH_FROM_HERE).performClick()
        compose.waitForIdle()
        compose.waitUntil(10_000) { port.opened.isNotEmpty() }
        assertEquals(11L, port.branched.single().first)
        assertTrue("the key names the attempt", port.branched.single().second.isNotBlank())
        assertEquals(listOf("child-11"), port.opened)
        compose.onNodeWithText(KargaAgentCopy.BRANCHED).assertIsDisplayed()
        compose.waitUntil(10_000) { prompts() == listOf("in child-11") }
        compose.onNodeWithText("the child's reply").assertIsDisplayed()
        assertFalse("closed on the action", sheetShown())
        // from the icon, under the new chat's reply
        icon("Branch", older = false).performClick()
        compose.waitForIdle()
        compose.waitUntil(10_000) { port.opened.size == 2 }
        assertEquals(99L, port.branched.last().first)
        assertEquals(listOf("child-11", "child-99"), port.opened)
    }

    @Test
    fun `no Branch for a turn without a row, in the sheet or under the reply`() {
        val port = Port().apply { rows = listOf(complete("first question", "first answer"), complete("second question", "second answer")) }
        show(port)
        assertTrue("no icon", compose.onAllNodesWithContentDescription(KargaChatCopy.BRANCH).fetchSemanticsNodes().isEmpty())
        sheetOf(older = true)
        assertFalse("no row", shown(KargaAgentCopy.BRANCH_FROM_HERE))
        compose.onNodeWithText(KargaAgentCopy.COPY).assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).assertIsDisplayed()
    }

    @Test
    fun `a turn the bot began by itself is on screen with its reply, and offers no Retry`() {
        val port = Port().apply { rows = listOf(complete("", "The job ran: JOB-42.")) }
        show(port)
        compose.onNodeWithText("The job ran: JOB-42.").assertIsDisplayed()
        assertTrue("no icon", compose.onAllNodesWithContentDescription(KargaChatCopy.RETRY).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithContentDescription(KargaChatCopy.MORE).performClick()
        assertTrue(shown(KargaAgentCopy.SELECT_TEXT))
        assertFalse("no row", shown(KargaChatCopy.RETRY))
    }

    @Test
    fun `and none on a wire that does not branch at rows, rows or no rows`() {
        val port = Port().apply { rows = conversation; branchable = false }
        show(port)
        assertTrue("no icon", compose.onAllNodesWithContentDescription(KargaChatCopy.BRANCH).fetchSemanticsNodes().isEmpty())
        sheetOf(older = false)
        assertFalse("no row", shown(KargaAgentCopy.BRANCH_FROM_HERE))
    }

    @Test
    fun `two taps on Branch while one is under way are one`() {
        val answer = CompletableDeferred<ChatBranchResult>()
        val port = Port().apply { rows = conversation; branchAnswer = { _, _ -> answer.await() } }
        show(port)
        icon("Branch", older = true).performClick()
        icon("Branch", older = true).performClick()
        compose.waitForIdle()
        assertEquals("one write", 1, port.branched.size)
        compose.onNodeWithText(KargaChatsCopy.BRANCH_PENDING).assertIsDisplayed()
        compose.runOnIdle { answer.complete(ChatBranchResult.Created("child-11")) }
        compose.waitUntil(10_000) { port.opened == listOf("child-11") }
        assertEquals("still one", 1, port.branched.size)
    }

    @Test
    fun `a branch the server cannot make says the drawer's line and opens nothing, and only a lost answer is replayed under its key`() {
        val port = Port().apply { rows = conversation }
        show(port)
        for ((answer, line) in listOf(
            ChatBranchResult.Unsupported to KargaChatsCopy.BRANCH_UNSUPPORTED,
            ChatBranchResult.Rejected to KargaChatsCopy.BRANCH_REJECTED,
            ChatBranchResult.Unconfirmed to KargaChatsCopy.BRANCH_UNCONFIRMED,
        )) {
            compose.runOnIdle { port.branchAnswer = { _, _ -> answer } }
            icon("Branch", older = false).performClick()
            compose.waitForIdle()
            compose.waitUntil(10_000) { shown(line) }
            compose.runOnIdle { assertEquals("nothing is opened", emptyList<String>(), port.opened) }
        }
        val keys = port.branched.map { it.second }
        assertEquals("three attempts, three keys", 3, keys.distinct().size)
        // the answer to the third was lost: the next tap on the same reply is the same write
        compose.runOnIdle { port.branchAnswer = { row, _ -> ChatBranchResult.Created("child-$row") } }
        icon("Branch", older = false).performClick()
        compose.waitForIdle()
        compose.waitUntil(10_000) { port.opened == listOf("child-12") }
        assertEquals("replayed under the key of the attempt that was not answered", keys[2], port.branched.last().second)
        assertEquals(4, port.branched.size)
    }

    @Test
    fun `a chat opened meanwhile is not overtaken by the branch's new chat`() {
        val answer = CompletableDeferred<ChatBranchResult>()
        val port = Port().apply { rows = conversation; branchAnswer = { _, _ -> answer.await() } }
        show(port)
        icon("Branch", older = true).performClick()
        compose.waitForIdle()
        compose.runOnIdle { live.chat.openChat("another chat") }
        compose.waitUntil(10_000) { prompts() == listOf("in another chat") }
        compose.runOnIdle { answer.complete(ChatBranchResult.Created("child-11")) }
        compose.waitForIdle()
        compose.waitUntil(10_000) { shown(KargaChatCopy.BRANCHED_ELSEWHERE) }
        compose.runOnIdle { assertEquals("the child is in the drawer, not over the chat the person opened", listOf("another chat"), port.opened) }
        compose.runOnIdle { assertEquals(listOf("in another chat"), prompts()) }
    }

    @Test
    fun `a tapped notice closes the Select text page`() {
        val port = Port().apply { rows = conversation }
        val karga = listOf(KargaBotRow("karga", isDefault = true))
        val bots = Bots().apply { ui.value = KargaBotsUi(server = "studio", active = "karga", rail = karga, all = karga, rosterKnown = true) }
        show(port, bots, withNotice = true)
        sheetOf(older = true)
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).assertIsDisplayed()
        compose.runOnIdle { open.value = NoticeOpen(bot = "karga", storedId = "another chat") }
        compose.waitUntil(10_000) { prompts() == listOf("in another chat") }
        assertFalse("the page is gone", shown(KargaAgentCopy.SELECT_TEXT))
    }
}
