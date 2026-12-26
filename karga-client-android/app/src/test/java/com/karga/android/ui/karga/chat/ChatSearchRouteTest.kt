package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * BL-26, through the real route over a port the test holds: the search filters the chats loaded at once, asks the
 * server after a pause in typing and shows its matches below, each chat once; an answer to an older query lands
 * nowhere; and every action of a chat works on one only the server gave.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatSearchRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
        compose.mainClock.autoAdvance = true
    }

    private val loaded = listOf(ChatSummary("a", "Nightly backup failure", 1.0), ChatSummary("b", "Plan the home lab", 2.0))
    private val an94 = ChatSummary("an", "AN-94", 3.0)
    private val fromServer = ChatSummary("c", "Backup plan", 4.0)

    /** The server as the search sees it: what each read and each search answers, and the chat actions. */
    private class Port : TypedChatPort {
        var answer: suspend (Int) -> ChatListRead = { ChatListRead.Failed }
        var reads = 0
        override suspend fun chats(): ChatListRead = answer(++reads)

        /** What a search answers, by its query; the gate the next search waits at. */
        var searchAnswer: suspend (String) -> ChatListRead = { ChatListRead.Failed }
        var nextSearchWaitsAt: CompletableDeferred<Unit>? = null
        val searches = mutableListOf<String>()

        /** A search cancelled while it waited comes back all the same, as a port mid-request may: the holder must drop it. */
        val cancelledSearches = mutableListOf<String>()

        override suspend fun searchChats(query: String): ChatListRead {
            searches += query
            nextSearchWaitsAt?.let { wait ->
                nextSearchWaitsAt = null
                try {
                    wait.await()
                } catch (_: CancellationException) {
                    cancelledSearches += query
                }
            }
            return searchAnswer(query)
        }

        val opened = mutableListOf<String>()
        override suspend fun openChat(id: String): ChatOpen {
            opened += id
            return ChatOpen.Opened(emptyList())
        }

        val renames = mutableListOf<Pair<String, String>>()
        override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult {
            renames += id to title
            return ChatRenameResult.Renamed(title)
        }

        val pins = mutableListOf<String>()
        override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult {
            pins += chat.id
            return ChatPinResult.Confirmed(ChatPinState(pinned, 1L, "192.0.2.1"))
        }

        val exports = mutableListOf<String>()
        override suspend fun exportChat(chat: ChatSummary): ChatExportResult {
            exports += chat.id
            return ChatExportResult.Unavailable
        }

        var branchAnswer: suspend (String) -> ChatBranchResult = { ChatBranchResult.Unsupported }
        val branches = mutableListOf<String>()
        override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult {
            branches += parentId
            return branchAnswer(parentId)
        }

        val deletes = mutableListOf<String>()
        override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult {
            deletes += id
            return ChatDeleteResult.Deleted
        }

        override fun send(text: String): Flow<TypedChatUpdate> = emptyFlow()
    }

    private fun voice() = SttController(object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }, StubEngine(), scope, hasMicrophonePermission = { false })

    private fun show(port: Port) {
        val live = KargaLiveChat(scope, voice(), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.waitForIdle()
    }

    /** Opens the search from the drawer, which has read the list; the clock runs, so the page is in when this returns. */
    private fun openSearch() {
        compose.mainClock.autoAdvance = true
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        compose.onNodeWithText("Search chats").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("chats", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The clock is held from here on, so the pause after a keystroke is the test's to give. */
    private fun holdClock() {
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    /** The clock runs again: what waits on it, a page's or a sheet's motion, goes on. */
    private fun releaseClock() {
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    /** Types [text] into the search field, replacing what is there, and lets the screen take it. */
    private fun type(text: String) {
        compose.onAllNodes(hasSetTextAction() and isFocused()).onLast().performTextReplacement(text)
        compose.mainClock.advanceTimeBy(16)
        compose.waitForIdle()
    }

    /** Lets the pause after the last keystroke pass: more than its 300 ms of the clock. */
    private fun pastPause() {
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
    }

    /** The search opened anew, [query] typed and answered, and the clock running again. */
    private fun searched(query: String) {
        openSearch()
        holdClock()
        type(query)
        pastPause()
        releaseClock()
    }

    private fun closed(vararg texts: String) = compose.waitUntil(5_000) { texts.all { compose.onAllNodesWithText(it).fetchSemanticsNodes().isEmpty() } }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun waitLine(line: String) = compose.waitUntil(5_000) { shown(line) }

    private fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    /** Opens the actions of a chat from its row in the search. */
    private fun actionsOf(title: String) = compose.onNodeWithText(title).performTouchInput { longClick() }

    @Test
    fun `typing filters the loaded chats at once, and the server's matches join below after the pause`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded) }
            searchAnswer = { ChatListRead.Rows(listOf(loaded[0], fromServer)) }
        }
        show(port)
        openSearch()
        compose.onNodeWithText("2 chats").assertIsDisplayed()
        holdClock()
        type("backup")
        compose.onNodeWithText("Nightly backup failure").assertIsDisplayed()
        compose.onNodeWithText("Plan the home lab").assertDoesNotExist()
        compose.onNodeWithText("Backup plan").assertDoesNotExist()
        compose.onNodeWithText("1 chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals("nothing is asked at the keystroke", emptyList<String>(), port.searches) }
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("nor before the pause is over", emptyList<String>(), port.searches) }
        compose.onNodeWithText("Backup plan").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        compose.onNodeWithText("Backup plan").assertIsDisplayed()
        compose.onNodeWithText("2 chats").assertIsDisplayed()
        assertTrue("the loaded match first, the server's below", top("Nightly backup failure") < top("Backup plan"))
        compose.runOnIdle { assertEquals(listOf("backup"), port.searches) }
    }

    @Test
    fun `a chat both loaded and found by the server is shown once`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded) }
            searchAnswer = { ChatListRead.Rows(listOf(loaded[0], loaded[0])) }
        }
        show(port)
        openSearch()
        holdClock()
        type("backup")
        pastPause()
        compose.onAllNodesWithText("Nightly backup failure").assertCountEquals(1)
        compose.onNodeWithText("Plan the home lab").assertDoesNotExist()
        compose.onNodeWithText("1 chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("backup"), port.searches) }
    }

    @Test
    fun `fast typing asks once, for the last query`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded) }
            searchAnswer = { ChatListRead.Rows(listOf(fromServer)) }
        }
        show(port)
        openSearch()
        holdClock()
        for (query in listOf("b", "ba", "bac")) {
            type(query)
            compose.mainClock.advanceTimeBy(100)
            compose.waitForIdle()
        }
        compose.runOnIdle { assertEquals("the pause follows the last keystroke", emptyList<String>(), port.searches) }
        pastPause()
        compose.onNodeWithText("Backup plan").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("bac"), port.searches) }
    }

    @Test
    fun `a late answer to an older query changes nothing`() {
        val gate = CompletableDeferred<Unit>()
        val older = ChatSummary("old", "Backups of the NAS", 5.0)
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded) }
            searchAnswer = { q -> if (q == "back") ChatListRead.Rows(listOf(older)) else ChatListRead.Rows(listOf(fromServer)) }
            nextSearchWaitsAt = gate
        }
        show(port)
        openSearch()
        holdClock()
        type("back")
        pastPause()
        compose.runOnIdle { assertEquals(listOf("back"), port.searches) }
        type("backup")
        pastPause()
        compose.onNodeWithText("Backup plan").assertIsDisplayed()
        compose.onNodeWithText("Backups of the NAS").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("back", "backup"), port.searches) }
        // the older query's answer comes back after its cancellation, and lands nowhere
        compose.runOnIdle { gate.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText("Backups of the NAS").assertDoesNotExist()
        compose.onNodeWithText("Backup plan").assertIsDisplayed()
        compose.onNodeWithText("2 chats").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("back"), port.cancelledSearches) }
    }

    @Test
    fun `a refusal leaves the loaded matches, and says nothing`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded) }
            searchAnswer = { ChatListRead.Failed }
        }
        show(port)
        openSearch()
        holdClock()
        type("backup")
        pastPause()
        compose.onNodeWithText("Nightly backup failure").assertIsDisplayed()
        compose.onNodeWithText("1 chat").assertIsDisplayed()
        compose.onNodeWithText(KargaChatsCopy.LIST_STALE).assertDoesNotExist()
        compose.onNodeWithText(KargaChatsCopy.LIST_FAILED).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("backup"), port.searches) }
    }

    @Test
    fun `a blank query asks nothing`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded) }
            searchAnswer = { ChatListRead.Rows(listOf(fromServer)) }
        }
        show(port)
        openSearch()
        holdClock()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(emptyList<String>(), port.searches) }
        compose.onNodeWithText("2 chats").assertIsDisplayed()
        type("x")
        pastPause()
        compose.runOnIdle { assertEquals(listOf("x"), port.searches) }
        type("")
        pastPause()
        compose.runOnIdle { assertEquals("blank again: nothing is asked", listOf("x"), port.searches) }
        compose.onNodeWithText("2 chats").assertIsDisplayed()
        compose.onNodeWithText("Backup plan").assertDoesNotExist()
    }

    @Test
    fun `an94 keeps AN-94`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(loaded + an94) }
            searchAnswer = { ChatListRead.Rows(listOf(an94)) }
        }
        show(port)
        openSearch()
        holdClock()
        type("an94")
        compose.onNodeWithText("AN-94").assertDoesNotExist()
        compose.onNodeWithText("0 chats").assertIsDisplayed()
        pastPause()
        compose.onNodeWithText("AN-94").assertIsDisplayed()
        compose.onNodeWithText("1 chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("an94"), port.searches) }
    }

    @Test
    fun `a chat only the server gave opens, has the actions sheet, is renamed in the results, and is pinned where offered`() {
        val port = Port().apply {
            answer = { ChatListRead.Rows(listOf(loaded[1])) }
            searchAnswer = { ChatListRead.Rows(listOf(fromServer)) }
        }
        show(port)
        searched("backup")
        compose.onNodeWithText("Backup plan").assertIsDisplayed()
        compose.onNodeWithText("1 chat").assertIsDisplayed()

        // open
        compose.onNodeWithText("Backup plan").performClick()
        closed("Backup plan")
        compose.runOnIdle { assertEquals(listOf("c"), port.opened) }

        // the actions sheet, and a rename: the title changes in the results
        searched("backup")
        actionsOf("Backup plan")
        compose.onNodeWithText("Rename").assertIsDisplayed()
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithContentDescription("Chat title").performTextReplacement("Restore plan")
        compose.onNodeWithText("Save").performClick()
        closed("Rename chat")
        compose.onNodeWithText("Restore plan").assertIsDisplayed()
        compose.onNodeWithText("Backup plan").assertDoesNotExist()
        compose.onNodeWithText("1 chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("c" to "Restore plan"), port.renames) }

        // a pin, confirmed: the chat is the server's row, and it is unpinned next time
        actionsOf("Restore plan")
        compose.onNodeWithText("Pin").performClick()
        waitLine(KargaChatsCopy.PIN_PINNED)
        compose.runOnIdle { assertEquals(listOf("c"), port.pins) }
        actionsOf("Restore plan")
        compose.onNodeWithText("Unpin").assertIsDisplayed()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        closed("Unpin")
    }

    @Test
    fun `a chat only the server gave is branched, exported and deleted`() {
        val child = ChatSummary("child", "Backup of the branch", 5.0)
        val port = Port().apply {
            answer = { n -> if (n == 1) ChatListRead.Rows(listOf(loaded[1])) else ChatListRead.Rows(listOf(loaded[1], child)) }
            searchAnswer = { ChatListRead.Rows(listOf(fromServer)) }
            branchAnswer = { ChatBranchResult.Created("child") }
        }
        show(port)
        searched("backup")

        // a branch: the list is read again, and the new chat is among the loaded matches
        actionsOf("Backup plan")
        compose.onNodeWithText("Branch").performClick()
        waitLine(KargaChatsCopy.BRANCH_CREATED)
        compose.waitUntil(5_000) { shown("Backup of the branch") }
        compose.onNodeWithText("Backup plan").assertIsDisplayed()
        compose.onNodeWithText("2 chats").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("c"), port.branches) }

        // an export: the server's chat is the one asked
        actionsOf("Backup plan")
        compose.onNodeWithText("Export").performClick()
        waitLine(KargaChatsCopy.EXPORT_UNSUPPORTED)
        compose.runOnIdle { assertEquals(listOf("c"), port.exports) }

        // a delete: it leaves the results
        actionsOf("Backup plan")
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this chat?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        closed("Delete this chat?")
        waitLine(KargaChatsCopy.DELETE_DELETED)
        compose.onNodeWithText("Backup plan").assertDoesNotExist()
        compose.onNodeWithText("Backup of the branch").assertIsDisplayed()
        compose.onNodeWithText("1 chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("c"), port.deletes) }
    }
}
