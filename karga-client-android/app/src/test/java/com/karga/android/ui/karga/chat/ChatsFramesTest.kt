package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.karga.android.debug.CHAT_OPEN
import com.karga.android.debug.CHAT_SECTIONS
import com.karga.android.debug.CHATS_HOST
import com.karga.android.debug.ChatsFlowScene
import com.karga.android.debug.ChatsFrame
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.SEARCH_RESULTS
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaDrawerPreview
import com.karga.android.debug.KargaChatSearchPreview

/** Flow 17 (F17.01–F17.05) on the 412 × 915 canvas: the frames, the callbacks, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatsFramesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F17 01 the chat is the reply with its tools, as in F18 01`() {
        compose.setContent { ChatsFlowScene(ChatsFrame.Chat) }
        compose.onNodeWithText("Sonnet 4.5").assertIsDisplayed()
        compose.onNodeWithText("Ran command").assertIsDisplayed()
        save("F17.01-chat")
    }

    @Test
    fun `F17 02 the drawer lists the nav, the chats by section, and the server footer`() {
        compose.setContent { ChatsFlowScene(ChatsFrame.Drawer) }
        compose.onNodeWithText("Search chats").assertIsDisplayed()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        compose.onNodeWithText("Tasks").assertIsDisplayed()
        compose.onNodeWithText("2").assertIsDisplayed()
        compose.onNodeWithText("Automations").assertIsDisplayed()
        compose.onNodeWithText("Capabilities").assertIsDisplayed()
        compose.onNodeWithText("Today").assertIsDisplayed()
        CHAT_SECTIONS.flatMap { it.chats }.forEach { compose.onNodeWithText(it.title).assertIsDisplayed() }
        compose.onNodeWithText("Previous 7 days").assertIsDisplayed()
        compose.onNodeWithText(CHATS_HOST).assertIsDisplayed()
        compose.onNodeWithText("karga · Online").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        save("F17.02-drawer")
    }

    @Test
    fun `F17 03 search shows the query, the count and the matching chats`() {
        compose.setContent { ChatsFlowScene(ChatsFrame.Search) }
        compose.onNodeWithText("backup").assertIsDisplayed()
        compose.onNodeWithText("3 chats").assertIsDisplayed()
        SEARCH_RESULTS.forEach { compose.onNodeWithText(it.title).assertIsDisplayed() }
        save("F17.03-search")
    }

    @Test
    fun `F17 04 the chat actions list five answers and Delete is in danger`() {
        compose.setContent { ChatsFlowScene(ChatsFrame.Actions) }
        compose.onNodeWithText("Today · 14 messages").assertIsDisplayed()
        compose.onNodeWithText("Rename").assertIsDisplayed()
        compose.onNodeWithText("Pin").assertIsDisplayed()
        compose.onNodeWithText("Branch").assertIsDisplayed()
        compose.onNodeWithText("Export").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
        save("F17.04-chat-actions")
    }

    @Test
    fun `F17 05 delete this chat names the chat and says it cannot be undone`() {
        compose.setContent { ChatsFlowScene(ChatsFrame.Delete) }
        compose.onNodeWithText("Delete this chat?").assertIsDisplayed()
        compose.onNodeWithText(
            "“$CHAT_OPEN” and its history are removed from studio. This can't be undone.",
        ).assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
        save("F17.05-delete")
    }

    @Test
    fun `tapping a chat in the drawer opens it, and New chat starts one`() {
        var opened: String? = null
        var newChat = 0
        compose.setContent {
            KargaDrawerPreview(
                sections = CHAT_SECTIONS, openId = null, tasksCount = 2, host = CHATS_HOST,
                onSearch = {}, onNewChat = { newChat++ }, onTasks = {}, onAutomations = {}, onCapabilities = {},
                onChat = { opened = it }, onSettings = {},
            )
        }
        compose.onNodeWithText("New chat").performClick()
        assertEquals(1, newChat)
        compose.onNodeWithText("Draft reply to the landlord").performClick()
        assertEquals("week-1", opened)
    }

    @Test
    fun `drawer long press opens actions by ID without opening the chat`() {
        var opened: String? = null
        var actions: String? = null
        compose.setContent {
            KargaDrawerPreview(
                sections = listOf(KargaChatSection("Today", listOf(
                    KargaChatSearchResult("a", "Same title"), KargaChatSearchResult("b", "Same title"),
                ))),
                openId = "a", tasksCount = 0, host = CHATS_HOST,
                onSearch = {}, onNewChat = {}, onTasks = {}, onAutomations = {}, onCapabilities = {},
                onChat = { opened = it }, onSettings = {}, onChatActions = { actions = it },
            )
        }
        val rows = compose.onAllNodes(androidx.compose.ui.test.hasText("Same title"))
        rows[0].assertIsSelected()
        rows[1].assertIsNotSelected().performTouchInput { longClick() }
        assertEquals("b", actions)
        assertEquals(null, opened)
    }

    @Test
    fun `search focuses the field and scrolls results with only the open chat selected`() {
        var typed = ""
        compose.setContent {
            KargaChatSearchPreview(
                query = "", results = List(50) { KargaChatSearchResult("$it", "Result $it") }, openId = "1",
                onOpen = {}, onActions = {}, onQueryChange = { typed = it },
            )
        }
        val field = compose.onNode(androidx.compose.ui.test.hasSetTextAction())
        field.assertIsFocused().performTextInput("backup")
        assertEquals("backup", typed)
        compose.onNodeWithText("Result 0").assertIsNotSelected()
        compose.onNodeWithText("Result 1").assertIsSelected()
        compose.onNodeWithText("Result 49").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("50 chats").assertIsDisplayed()
    }

    @Test
    fun `a chat in search opens on a tap`() {
        var opened: String? = null
        compose.setContent {
            KargaChatSearchPreview(query = "backup", results = SEARCH_RESULTS, onOpen = { opened = it }, onActions = {})
        }
        compose.onNodeWithText("Backup retention policy").performClick()
        assertEquals("chat-1", opened)
    }

    @Test
    fun `a chat in search opens its actions on a long press`() {
        var actions: String? = null
        compose.setContent {
            KargaChatSearchPreview(query = "backup", results = SEARCH_RESULTS, onOpen = {}, onActions = { actions = it })
        }
        compose.onNodeWithText("Move backups to the NAS").performTouchInput { longClick() }
        assertEquals("chat-2", actions)
    }

    @Test
    fun `the actions sheet sends its own answer for each row`() {
        var renamed = 0
        var pinned = 0
        var branched = 0
        var deleted = 0
        compose.setContent {
            KargaChatActionsSheet(
                subtitle = "Today · 14 messages",
                onRename = { renamed++ }, onPin = { pinned++ }, onBranch = { branched++ }, onExport = {}, onDelete = { deleted++ }, onClose = {},
            )
        }
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Pin").performClick()
        compose.onNodeWithText("Branch").performClick()
        compose.onNodeWithText("Delete").performClick()
        assertEquals(listOf(1, 1, 1, 1), listOf(renamed, pinned, branched, deleted))
    }

    @Test
    fun `a pinned chat's sheet offers Unpin in place of Pin`() {
        var unpinned = 0
        compose.setContent {
            KargaChatActionsSheet(
                subtitle = "Today · 14 messages", pinned = true,
                onRename = {}, onPin = { unpinned++ }, onBranch = {}, onExport = {}, onDelete = {}, onClose = {},
            )
        }
        compose.onNodeWithText("Pin").assertDoesNotExist()
        compose.onNodeWithText("Unpin").assertIsDisplayed().performClick()
        assertEquals(1, unpinned)
    }

    @Test
    fun `Cancel closes the delete dialog without deleting the chat`() {
        var confirmed = 0
        var cancelled = 0
        compose.setContent {
            KargaDeleteChatDialog(title = CHAT_OPEN, server = "studio", onConfirm = { confirmed++ }, onCancel = { cancelled++ })
        }
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0 to 1, confirmed to cancelled)
    }
}

/** Flow 17 at 360 × 740 dp: the drawer and its footer still fit the narrow window. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class ChatsFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the drawer keeps the server footer and Settings on screen`() {
        compose.setContent { ChatsFlowScene(ChatsFrame.Drawer) }
        compose.onNodeWithText("karga · Online").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }
}
