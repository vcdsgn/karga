package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatScreenPreview

/**
 * The agent is still working (V, 2026-11-26: the dots vanished after the first token or tool, and a quiet agent
 * looked finished). The working line stays at the end of a running turn through every quiet stretch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class WorkingLineTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun tool(running: Boolean) = ToolCall(kind = ToolCall.Kind.Terminal, title = "Ran command", target = "df -h", running = running)

    private fun shown(turn: TypedChatTurn): Int {
        compose.setContent {
            KargaChatScreenPreview(
                state = TypedChatState(turns = listOf(turn)), model = "glm-5.3", subtitle = "studio",
                dictationOn = false, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
            )
        }
        // past the quiet stretch after the last text, and past the fade
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        return compose.onAllNodesWithTag(KARGA_WORKING_TAG).fetchSemanticsNodes().size
    }

    @Test
    fun `before anything arrives the turn says the agent is working`() {
        assertEquals(1, shown(TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Sending)))
    }

    @Test
    fun `after a finished tool and a pause in the text, it is still said`() {
        val turn = TypedChatTurn("Check the backups", reply = "Looking at the disk first.", status = TypedChatTurn.Status.Sending, tools = listOf(tool(running = false)))
        assertEquals(1, shown(turn))
    }

    @Test
    fun `a running tool shows its own spinner, so the line steps aside`() {
        val turn = TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Sending, tools = listOf(tool(running = true)))
        assertEquals(0, shown(turn))
    }

    @Test
    fun `a finished turn says nothing more`() {
        assertEquals(0, shown(TypedChatTurn("Check the backups", reply = "Done.", status = TypedChatTurn.Status.Complete)))
    }
}

/** Capabilities › Tools (V, 2026-11-26): the rows read cleanly. */
class ToolsetRowTest {
    @Test
    fun `a plugin's description does not repeat its own name`() {
        assertEquals("Plugin", toolsetDescription(com.karga.android.ui.chat.ToolsetSummary("a2a", "Plugin toolset: a2a", 5, false)))
        assertEquals("Browser automation", toolsetDescription(com.karga.android.ui.chat.ToolsetSummary("browser", " Browser automation ", 4, true)))
    }

    @Test
    fun `Hermes' toolset labels lose their leading emoji`() {
        assertEquals("Web Search & Scraping", toolsetLabel("\uD83D\uDD0D Web Search & Scraping"))
        assertEquals("Vision / Image Analysis", toolsetLabel("\uD83D\uDC41\uFE0F  Vision / Image Analysis"))
        assertEquals("Code Execution", toolsetLabel("\u26A1 Code Execution"))
        assertEquals("a2a", toolsetLabel("a2a"))
    }
}
