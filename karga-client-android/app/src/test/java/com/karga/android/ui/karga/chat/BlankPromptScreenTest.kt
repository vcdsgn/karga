package com.karga.android.ui.karga.chat

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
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
 * BL-04: a turn whose prompt the phone does not know (a chat that runs with no turn named, a turn the bot started on
 * its own before any message, another device's turn before the server says whose it is) drew an empty prompt bubble.
 * The working line and Stop are there; the bubble waits for the prompt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class BlankPromptScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    /** A prompt bubble that says nothing: a text node whose text is empty, and no field the user types in. */
    private val emptyBubble = SemanticsMatcher("an empty text") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "" &&
            !node.config.contains(SemanticsProperties.EditableText)
    }

    private fun show(turn: TypedChatTurn) {
        compose.setContent {
            KargaChatScreenPreview(
                state = TypedChatState(turns = listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete), turn), runningTurnId = turn.turnId),
                model = "glm-5.3", subtitle = "studio",
                dictationOn = false, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
            )
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    @Test
    fun `a turn with no prompt draws no empty bubble, and still says the agent is working`() {
        show(TypedChatTurn("", "", TypedChatTurn.Status.Sending, turnId = "joined"))
        compose.onAllNodes(emptyBubble).assertCountEquals(0)
        compose.onAllNodesWithTag(KARGA_WORKING_TAG).assertCountEquals(1)
    }

    @Test
    fun `a turn with a prompt draws its bubble`() {
        show(TypedChatTurn("Check the backups", "Looking.", TypedChatTurn.Status.Sending, turnId = "joined"))
        compose.onAllNodes(emptyBubble).assertCountEquals(0)
        compose.onNodeWithText("Check the backups").assertExists()
    }
}
