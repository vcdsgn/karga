package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.karga.kit.KARGA_LOADING
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * BL-25, through the real route over a port the test holds: a chat list that could not be read never looks like an
 * empty one. What was read before stays with one line and Retry, each bot keeps its own list, the line comes without
 * waiting for the read, a delete that did not happen says why, and every line of the drawer and the search goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatListRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
        compose.mainClock.autoAdvance = true
    }

    private val chats = listOf(ChatSummary("a", "Chat A", 1.0), ChatSummary("b", "Chat B", 2.0))
    private val opsChats = listOf(ChatSummary("x", "Chat X", 1.0))
    private val rail = listOf(KargaBotRow("karga", isDefault = true), KargaBotRow("ops"))

    /** The server as the drawer sees it: what each read of the chats answers, the connection, and the chat actions. */
    private class Port : TypedChatPort {
        val connection = MutableStateFlow<ConnectionNote>(ConnectionNote.Online)
        override fun connection(): Flow<ConnectionNote> = connection

        /** The bot on screen, as the port binds its reads to it. */
        var bot = "karga"

        /** What a read answers, by its number: the first read is 1. */
        var answer: suspend (Int) -> ChatListRead = { ChatListRead.Failed }
        var reads = 0

        /**
         * Set: the next read waits here between its pages. A read cancelled meanwhile comes back all the same, as one
         * mid-request may, and is noted by its bot: the holder is what must drop its answer.
         */
        var nextReadWaitsAt: CompletableDeferred<Unit>? = null
        val cancelledReads = mutableListOf<String>()

        override suspend fun chats(): ChatListRead {
            // the read's number and bot are taken as it begins: an answer held is the one made then
            val n = ++reads
            val askedFor = bot
            nextReadWaitsAt?.let { wait ->
                nextReadWaitsAt = null
                try {
                    wait.await()
                } catch (_: CancellationException) {
                    cancelledReads += askedFor
                }
            }
            return answer(n)
        }

        var branchAnswer: () -> ChatBranchResult = { ChatBranchResult.Unsupported }
        override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = branchAnswer()

        var deleteAnswer: ChatDeleteResult = ChatDeleteResult.Deleted
        val deletes = mutableListOf<String>()
        override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult {
            deletes += id
            return deleteAnswer
        }

        val pins = mutableListOf<String>()
        var pinAnswer: suspend () -> ChatPinResult = { ChatPinResult.Confirmed(ChatPinState(pinned = true, revision = 1L, endpoint = "192.0.2.1")) }
        override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult {
            pins += chat.id
            return pinAnswer()
        }

        override suspend fun openChat(id: String): ChatOpen = ChatOpen.Opened(emptyList())

        override fun send(text: String): Flow<TypedChatUpdate> = emptyFlow()
    }

    /** The bots as the screens see them: two on the rail, and the switch tells the port. */
    private class Bots(private val switched: (String) -> Unit) : KargaBotsPort by KargaBotsPort.None {
        override val ui = MutableStateFlow<KargaBotsUi?>(null)
        override fun switchTo(name: String, leavingChat: String?): String? {
            ui.value = ui.value?.copy(active = name)
            switched(name)
            return null
        }
    }

    private fun voice() = SttController(object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }, StubEngine(), scope, hasMicrophonePermission = { false })

    private fun show(port: Port, bots: KargaBotsPort = KargaBotsPort.None) {
        val live = KargaLiveChat(scope, voice(), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio", bots = bots) }
        compose.waitForIdle()
    }

    private fun openDrawer() {
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
    }

    private fun closeDrawer() {
        compose.activity.onBackPressedDispatcher.onBackPressed()
        closed("New chat")
    }

    private fun closed(vararg texts: String) = compose.waitUntil(5_000) { texts.all { compose.onAllNodesWithText(it).fetchSemanticsNodes().isEmpty() } }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun waitLine(line: String) = compose.waitUntil(5_000) { shown(line) }

    /** Opens the actions of a chat from its row in the drawer. */
    private fun actionsOf(title: String) = compose.onNodeWithText(title).performTouchInput { longClick() }

    @Test
    fun `a list that could not be read keeps the chats read before, with the line and its Retry`() {
        val port = Port().apply { answer = { n -> if (n == 1) ChatListRead.Rows(chats) else ChatListRead.Failed } }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        closeDrawer()
        openDrawer()
        waitLine(KargaChatsCopy.LIST_STALE)
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.onNodeWithText(KargaChatsCopy.LIST_STALE).assertIsDisplayed()
        compose.onNodeWithText(KargaChatsCopy.RETRY).assertIsDisplayed()
        compose.onNodeWithText(KargaChatsCopy.LIST_FAILED).assertDoesNotExist()
    }

    @Test
    fun `several chats are chosen in the drawer and deleted after one question`() {
        val port = Port().apply { answer = { n -> ChatListRead.Rows(if (n == 1) chats else emptyList()) } }
        show(port)
        openDrawer()
        compose.onNodeWithText(KargaSelectCopy.SELECT).performClick()
        closed("New chat")
        compose.onNodeWithText("Chat A").performClick()
        compose.onNodeWithText(KargaSelectCopy.count(1)).assertIsDisplayed()
        compose.onNodeWithText(KargaSelectCopy.SELECT_ALL).performClick()
        compose.onNodeWithText(KargaSelectCopy.count(2)).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaChatsCopy.DELETE).performClick()
        compose.onNodeWithText(KargaSelectCopy.deleteTitle(2)).assertIsDisplayed()
        compose.runOnIdle { assertEquals("nothing goes before the answer", emptyList<String>(), port.deletes) }
        // the question's own Delete, over the bar's
        compose.onAllNodesWithText(KargaChatsCopy.DELETE).onLast().performClick()
        waitLine("2 chats deleted")
        compose.runOnIdle { assertEquals(listOf("a", "b"), port.deletes) }
        closed("Chat A", "Chat B")
    }

    @Test
    fun `Back leaves choosing first, then the drawer`() {
        show(Port().apply { answer = { ChatListRead.Rows(chats) } })
        openDrawer()
        actionsOf("Chat B")
        compose.onNodeWithText(KargaChatsCopy.SELECT_SEVERAL).performClick()
        waitLine(KargaSelectCopy.count(1))
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        closeDrawer()
    }

    @Test
    fun `the top bar has the open chat's own actions, and none on a new chat`() {
        val port = Port().apply { answer = { ChatListRead.Rows(chats) } }
        show(port)
        compose.onNodeWithContentDescription(KargaChatCopy.CHAT_OPTIONS).assertDoesNotExist()
        openDrawer()
        compose.onNodeWithText("Chat A").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(KargaChatCopy.CHAT_OPTIONS).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(KargaChatCopy.CHAT_OPTIONS).performClick()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText(KargaChatsCopy.SELECT_SEVERAL).assertDoesNotExist()
        compose.onNodeWithText(KargaChatsCopy.PIN).performClick()
        waitLine(KargaChatsCopy.PIN_PINNED)
        compose.runOnIdle { assertEquals(listOf("a"), port.pins) }
    }

    @Test
    fun `a first read that fails shows the line in place of the placeholders, and Retry reads again`() {
        val port = Port().apply { answer = { n -> if (n == 1) ChatListRead.Failed else ChatListRead.Rows(chats) } }
        show(port)
        openDrawer()
        waitLine(KargaChatsCopy.LIST_FAILED)
        compose.onNodeWithText(KargaChatsCopy.LIST_FAILED).assertIsDisplayed()
        compose.onNodeWithContentDescription(KARGA_LOADING).assertDoesNotExist()
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        compose.onNodeWithText(KargaChatsCopy.RETRY).performClick()
        compose.waitUntil(5_000) { shown("Chat A") }
        closed(KargaChatsCopy.LIST_FAILED)
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.runOnIdle { assertEquals("the first read and the retry", 2, port.reads) }
    }

    @Test
    fun `a list a page is missing from keeps the chats read before, and has no line`() {
        val port = Port().apply {
            answer = { n -> if (n == 1) ChatListRead.Rows(chats) else ChatListRead.Rows(listOf(ChatSummary("c", "Chat C", 3.0)), whole = false) }
        }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        closeDrawer()
        openDrawer()
        compose.waitUntil(5_000) { shown("Chat C") }
        compose.onNodeWithText("Chat C").assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.onNodeWithText(KargaChatsCopy.LIST_STALE).assertDoesNotExist()
        compose.onNodeWithText(KargaChatsCopy.RETRY).assertDoesNotExist()
    }

    @Test
    fun `Retry tapped twice while it reads is one read, and the line stays meanwhile`() {
        val gate = CompletableDeferred<Unit>()
        val port = Port().apply { answer = { n -> if (n == 1) ChatListRead.Failed else { gate.await(); ChatListRead.Failed } } }
        show(port)
        openDrawer()
        waitLine(KargaChatsCopy.LIST_FAILED)
        compose.onNodeWithText(KargaChatsCopy.RETRY).performClick()
        compose.onNodeWithText(KargaChatsCopy.RETRY).performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("the first read and one retry", 2, port.reads) }
        compose.onNodeWithText(KargaChatsCopy.LIST_FAILED).assertIsDisplayed()
        compose.runOnIdle { gate.complete(Unit) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("still one retry", 2, port.reads) }
        compose.onNodeWithText(KargaChatsCopy.LIST_FAILED).assertIsDisplayed()
    }

    @Test
    fun `each bot keeps its own list, and the read of the bot left is cancelled, never left to land`() {
        val gate = CompletableDeferred<Unit>()
        // the first bot's first read waits and would bring the other bot's chats: a switch cancels it, and it lands nowhere
        val port = Port().apply {
            answer = { n ->
                when {
                    bot == "ops" -> ChatListRead.Rows(opsChats)
                    n == 1 -> {
                        gate.await()
                        ChatListRead.Rows(opsChats)
                    }
                    else -> ChatListRead.Rows(chats)
                }
            }
        }
        val bots = Bots { port.bot = it }.apply { ui.value = KargaBotsUi(server = "studio", active = "karga", rail = rail, all = rail, rosterKnown = true) }
        show(port, bots)
        openDrawer()
        compose.waitUntil(5_000) { port.reads == 1 }

        // ops: its list is read and shown while the first bot's read still waits
        compose.onNodeWithContentDescription("Switch to ops").performClick()
        compose.waitUntil(5_000) { shown("Chat X") }
        compose.onNodeWithText("Chat X").assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertDoesNotExist()

        // back: nothing is kept for the first bot yet, and its first read went with the switch: it is read again
        compose.onNodeWithContentDescription("Switch to karga").performClick()
        compose.waitUntil(5_000) { port.reads == 3 }
        compose.waitUntil(5_000) { shown("Chat A") }
        compose.runOnIdle { gate.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.onNodeWithText("Chat X").assertDoesNotExist()
        compose.runOnIdle { assertEquals("a read for each list shown, the cancelled one aside", 3, port.reads) }
        // ops again: its chats are there at once, and the other bot's are not
        compose.onNodeWithContentDescription("Switch to ops").performClick()
        compose.onNodeWithText("Chat X").assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertDoesNotExist()
    }

    @Test
    fun `two seconds without a connection show the line, without waiting for the read`() {
        val port = Port().apply { answer = { ChatListRead.Rows(chats) } }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        port.connection.value = ConnectionNote.Reconnecting
        compose.mainClock.advanceTimeBy(1_800)
        compose.waitForIdle()
        assertFalse("a flicker shows no line", shown(KargaChatsCopy.LIST_STALE))
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText(KargaChatsCopy.LIST_STALE).assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.runOnIdle { assertEquals("no read was asked that could not be answered", 1, port.reads) }
    }

    @Test
    fun `back online with the drawer open, the list is read again by itself and the line goes`() {
        val port = Port().apply { answer = { n -> if (n == 1) ChatListRead.Failed else ChatListRead.Rows(chats) } }
        port.connection.value = ConnectionNote.Reconnecting
        show(port)
        openDrawer()
        waitLine(KargaChatsCopy.LIST_FAILED)
        port.connection.value = ConnectionNote.Online
        compose.waitUntil(5_000) { shown("Chat A") }
        closed(KargaChatsCopy.LIST_FAILED)
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, port.reads) }
    }

    @Test
    fun `a delete that did not happen says why, each line replacing the one before, and the chat stays`() {
        val port = Port().apply { answer = { ChatListRead.Rows(chats) } }
        show(port)
        openDrawer()
        var before: String? = null
        for ((answer, line) in listOf(
            ChatDeleteResult.Busy to KargaChatsCopy.DELETE_BUSY,
            ChatDeleteResult.Rejected to KargaChatsCopy.DELETE_REJECTED,
            ChatDeleteResult.Unconfirmed to KargaChatsCopy.DELETE_UNCONFIRMED,
        )) {
            port.deleteAnswer = answer
            actionsOf("Chat A")
            compose.onNodeWithText("Delete").performClick()
            compose.onNodeWithText("Delete this chat?").assertIsDisplayed()
            compose.onNodeWithText("Delete").performClick()
            closed("Delete this chat?")
            waitLine(line)
            compose.onNodeWithText(line).assertIsDisplayed()
            if (before != null) closed(before)
            before = line
            compose.onNodeWithText("Chat A").assertIsDisplayed()
            compose.onNodeWithText("Chat B").assertIsDisplayed()
        }
        compose.runOnIdle { assertEquals(listOf("a", "a", "a"), port.deletes) }
    }

    @Test
    fun `a confirmed delete says so, and the chat leaves the list before the list is read again`() {
        val gate = CompletableDeferred<Unit>()
        val port = Port().apply { answer = { n -> if (n >= 2) { gate.await(); ChatListRead.Rows(chats.filterNot { it.id == "a" }) } else ChatListRead.Rows(chats) } }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        actionsOf("Chat A")
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        closed("Delete this chat?")
        compose.onNodeWithText(KargaChatsCopy.DELETE_DELETED).assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.runOnIdle { gate.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.runOnIdle { assertEquals("the list is read again after the delete", 2, port.reads) }
    }

    @Test
    fun `two lines in a row show the newest alone`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(chats) }
            deleteAnswer = ChatDeleteResult.Rejected
        }
        show(port)
        openDrawer()
        actionsOf("Chat A")
        compose.onNodeWithText("Pin").performClick()
        waitLine(KargaChatsCopy.PIN_PINNED)
        compose.onNodeWithText(KargaChatsCopy.PIN_PINNED).assertIsDisplayed()
        actionsOf("Chat B")
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        closed("Delete this chat?")
        waitLine(KargaChatsCopy.DELETE_REJECTED)
        closed(KargaChatsCopy.PIN_PINNED)
        compose.onNodeWithText(KargaChatsCopy.DELETE_REJECTED).assertIsDisplayed()
    }

    @Test
    fun `a line of the drawer goes after four seconds`() {
        val port = Port().apply { answer = { ChatListRead.Rows(chats) } }
        show(port)
        openDrawer()
        actionsOf("Chat A")
        compose.onNodeWithText("Pin").performClick()
        waitLine(KargaChatsCopy.PIN_PINNED)
        compose.waitForIdle()
        // the clock stops where the line is on screen; its four seconds count from there at most
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        compose.onNodeWithText(KargaChatsCopy.PIN_PINNED).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_500)
        compose.waitForIdle()
        closed(KargaChatsCopy.PIN_PINNED)
        compose.onNodeWithText("Chat A").assertIsDisplayed()
    }

    @Test
    fun `a result that comes with the drawer closed goes over the chat`() {
        val gate = CompletableDeferred<ChatPinResult>()
        val port = Port().apply {
            answer = { ChatListRead.Rows(chats) }
            pinAnswer = { gate.await() }
        }
        show(port)
        openDrawer()
        actionsOf("Chat A")
        compose.onNodeWithText("Pin").performClick()
        waitLine(KargaChatsCopy.PIN_PENDING)
        closeDrawer()
        closed(KargaChatsCopy.PIN_PENDING)
        compose.runOnIdle { gate.complete(ChatPinResult.Confirmed(ChatPinState(pinned = true, revision = 1L, endpoint = "192.0.2.1"))) }
        waitLine(KargaChatsCopy.PIN_PINNED)
        compose.onNodeWithText(KargaChatsCopy.PIN_PINNED).assertIsDisplayed()
        compose.onNodeWithText("New chat").assertDoesNotExist()
    }

    @Test
    fun `the footer names the connection as the top bar does`() {
        val port = Port().apply { answer = { ChatListRead.Rows(chats) } }
        show(port)
        openDrawer()
        compose.onNodeWithText("karga · Online").assertIsDisplayed()
        port.connection.value = ConnectionNote.Unreachable
        compose.waitUntil(5_000) { shown("karga · Unreachable") }
        compose.onNodeWithText("karga · Unreachable").assertIsDisplayed()
        compose.onNodeWithText("karga · Online").assertDoesNotExist()
    }

    @Test
    fun `the search shows the chats kept and the line, and its Retry reads again`() {
        val port = Port().apply { answer = { n -> if (n == 1) ChatListRead.Rows(chats) else ChatListRead.Failed } }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        closeDrawer()
        openDrawer()
        waitLine(KargaChatsCopy.LIST_STALE)
        compose.onNodeWithText("Search chats").performClick()
        compose.onNodeWithText(KargaChatsCopy.LIST_STALE).assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        port.answer = { ChatListRead.Rows(chats) }
        compose.onNodeWithText(KargaChatsCopy.RETRY).performClick()
        closed(KargaChatsCopy.LIST_STALE)
        compose.onNodeWithText("2 chats").assertIsDisplayed()
    }

    @Test
    fun `a switch of bots cancels the read of the bot left, the drawer open or closed, and its answer never lands`() {
        val port = Port().apply { answer = { if (bot == "ops") ChatListRead.Rows(opsChats) else ChatListRead.Rows(chats) } }
        val bots = Bots { port.bot = it }.apply { ui.value = KargaBotsUi(server = "studio", active = "karga", rail = rail, all = rail, rosterKnown = true) }
        show(port, bots)

        // karga: a read waits between its pages; the drawer closes and the bot switches meanwhile
        val page = CompletableDeferred<Unit>()
        port.nextReadWaitsAt = page
        openDrawer()
        compose.waitUntil(5_000) { port.reads == 1 }
        closeDrawer()
        compose.runOnIdle { bots.switchTo("ops", null) }
        compose.waitForIdle()
        compose.runOnIdle { page.complete(Unit) }
        compose.waitForIdle()

        // ops: its own read waits in turn; karga's answer, come back after its cancellation, is in no list
        val back = CompletableDeferred<Unit>()
        port.nextReadWaitsAt = back
        openDrawer()
        compose.waitUntil(5_000) { port.reads == 2 }
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        closeDrawer()
        compose.runOnIdle { bots.switchTo("karga", null) }
        compose.waitForIdle()
        compose.runOnIdle { back.complete(Unit) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("each read of the bot left came back after its cancellation", listOf("karga", "ops"), port.cancelledReads) }

        // karga: read afresh; the rail, the drawer open: ops is read afresh too, and each list is its bot's
        openDrawer()
        compose.waitUntil(5_000) { shown("Chat A") }
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText("Chat X").assertDoesNotExist()
        compose.onNodeWithContentDescription("Switch to ops").performClick()
        compose.waitUntil(5_000) { shown("Chat X") }
        compose.onNodeWithText("Chat X").assertIsDisplayed()
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        compose.runOnIdle { assertEquals("one read for each list shown", 4, port.reads) }
    }

    @Test
    fun `a delete drops the answer of a read begun before it, and reads once more`() {
        val held = CompletableDeferred<Unit>()
        val port = Port().apply { answer = { n -> if (n <= 2) ChatListRead.Rows(chats) else ChatListRead.Rows(chats.filterNot { it.id == "a" }) } }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        closeDrawer()
        // a read is under way, its answer the list as it was; the delete comes meanwhile
        port.nextReadWaitsAt = held
        openDrawer()
        compose.waitUntil(5_000) { port.reads == 2 }
        actionsOf("Chat A")
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        closed("Delete this chat?")
        compose.onNodeWithText(KargaChatsCopy.DELETE_DELETED).assertIsDisplayed()
        compose.waitUntil(5_000) { port.reads == 3 }
        compose.runOnIdle { held.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.runOnIdle { assertEquals("the read under way was cancelled, not left to land", listOf("karga"), port.cancelledReads) }
    }

    @Test
    fun `a branch reads the list again past a read begun before it`() {
        val held = CompletableDeferred<Unit>()
        val child = ChatSummary("child", "New branch", 3.0)
        val port = Port().apply {
            answer = { n -> if (n <= 2) ChatListRead.Rows(chats) else ChatListRead.Rows(chats + child) }
            branchAnswer = { ChatBranchResult.Created("child") }
        }
        show(port)
        openDrawer()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        closeDrawer()
        port.nextReadWaitsAt = held
        openDrawer()
        compose.waitUntil(5_000) { port.reads == 2 }
        actionsOf("Chat B")
        compose.onNodeWithText("Branch").performClick()
        waitLine(KargaChatsCopy.BRANCH_CREATED)
        compose.waitUntil(5_000) { shown("New branch") }
        compose.runOnIdle { held.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText("New branch").assertIsDisplayed()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
        compose.runOnIdle { assertEquals("through the same road as every read: the one under way dropped, one asked after the write", 3, port.reads) }
    }
}
