package com.karga.android.ui.karga.chat

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TurnQuestion
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A clarify set (Hermes asks 1-5 questions in one request) takes the card one question at a time under one request
 * id. Found on the S9: the first answer stayed selected on the second question, and confirming a question with no
 * options crashed the app. The card now keeps its state per question and shows the question's place in the set.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ClarifySetScreenTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun question(position: Int, options: List<String>, text: String) =
        TurnQuestion(requestId = "srq_9", question = text, options = options, position = position, total = 2)

    private fun state(question: TurnQuestion) =
        TypedChatState(turns = listOf(TypedChatTurn(prompt = "ask", status = TypedChatTurn.Status.Sending, question = question)))

    private fun show(state: MutableState<TypedChatState>, answers: MutableList<String>) {
        compose.setContent {
            KargaChatScreen(
                state = state.value,
                model = "karga-stub",
                subtitle = "",
                suggestions = emptyList(),
                dictationOn = false,
                onDraftChange = {},
                onSend = {},
                onNewChat = {},
                onMenu = {},
                onModel = null,
                onSuggestion = {},
                onAttach = {},
                onDictate = {},
                onQuestionAnswer = { answers += it },
            )
        }
    }

    @Test
    fun `the second question starts unselected, counts its place, and takes free text`() {
        val answers = mutableListOf<String>()
        val state = mutableStateOf(state(question(1, listOf("Blue", "Green"), "Which colour")))
        show(state, answers)
        compose.onNodeWithText("1 of 2").assertIsDisplayed()
        compose.onNodeWithText("Pick one").assertIsDisplayed()

        compose.onNodeWithText("Blue").performClick()
        compose.onNodeWithText("Confirm and continue").performClick()
        assertEquals(listOf("Blue"), answers)

        // the next question takes the card's place: the same request id, and nothing to choose
        compose.runOnIdle { state.value = state(question(2, emptyList(), "Where to save it")) }
        compose.onNodeWithText("2 of 2").assertIsDisplayed()
        compose.onNodeWithText("Where to save it").assertIsDisplayed()
        compose.onNodeWithText("Pick one").assertDoesNotExist()
        compose.onNodeWithText("Confirm and continue").assertIsNotEnabled()

        // the field itself (focusing it selects "Other"); the placeholder row above it is a separate button
        compose.onNodeWithTag(OTHER_FIELD_TAG).performTextInput("Documents")
        compose.onNodeWithText("Confirm and continue").assertIsEnabled().performClick()
        assertEquals(listOf("Blue", "Documents"), answers)

        // the record of it keeps the question's place in the set
        compose.runOnIdle { state.value = state(question(2, emptyList(), "Where to save it").copy(answer = "Documents")) }
        compose.onNodeWithText("Answered").assertIsDisplayed()
        compose.onNodeWithText("2 of 2").assertIsDisplayed()
        compose.onNodeWithText("1 of 1").assertDoesNotExist()
    }

    @Test
    fun `two choices in a row are two different answers`() {
        val answers = mutableListOf<String>()
        val state = mutableStateOf(state(question(1, listOf("Blue", "Green"), "Which colour")))
        show(state, answers)
        compose.onNodeWithText("Green").performClick()
        compose.onNodeWithText("Confirm and continue").performClick()
        compose.runOnIdle { state.value = state(question(2, listOf("Large", "Small"), "What size")) }
        // nothing is carried over from the first question
        compose.onNodeWithText("Confirm and continue").assertIsNotEnabled()
        compose.onNodeWithText("Small").performClick()
        compose.onNodeWithText("Confirm and continue").performClick()
        assertEquals(listOf("Green", "Small"), answers)
    }
}
