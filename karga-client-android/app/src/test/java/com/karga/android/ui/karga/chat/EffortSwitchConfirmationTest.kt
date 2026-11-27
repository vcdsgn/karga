package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.KargaChatScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The reasoning-effort switch (V's bug): picking a level used to leave the sheet open with no clue
 * that anything changed. Telegram's shape is the spec: the sheet closes at once and the transcript
 * carries a line ("🧠 ✓ Reasoning effort set to medium"), which a later refusal retracts.
 */
class EffortSwitchConfirmationTest {

    @Test
    fun picking_a_level_keeps_the_sheet_open_and_records_the_line() {
        // V, 2026-11-26: the sheet stays open after a pick; the segment moving is the confirmation
        val pick = KargaModelCopy.effortPicked("medium")
        assertEquals(true, pick.sheetOpen)
        assertEquals("🧠 ✓ Reasoning effort set to medium", pick.line)
    }

    @Test
    fun the_line_names_the_level_in_lower_case_whatever_the_wire_says() {
        assertEquals("🧠 ✓ Reasoning effort set to high", KargaModelCopy.effortSetLine("HIGH"))
        assertEquals("🧠 ✓ Reasoning effort set to minimal", KargaModelCopy.effortSetLine("Minimal"))
    }

    @Test
    fun a_refused_switch_retracts_the_line_so_the_transcript_never_lies() {
        val refused = KargaModelCopy.effortRefused()
        assertNull(refused.line)
        assertEquals(true, refused.sheetOpen)
    }
}

/** The line must actually render, after the newest turn, with its dim "takes effect" detail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class EffortSwitchConfirmationRenderTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun the_confirmation_line_is_shown_in_the_transcript_under_the_last_turn() {
        val state = TypedChatState(turns = listOf(TypedChatTurn(prompt = "Hello", reply = "Hi", source = PromptSource.Typed)))
        compose.setContent {
            KargaChatScreen(
                state = state, model = "glm-5.3", subtitle = "Online", suggestions = emptyList(), dictationOn = false,
                onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = null, onSuggestion = {}, onAttach = {}, onDictate = {},
                localNotice = KargaModelCopy.effortSetLine("medium"),
                localNoticeDetail = KargaModelCopy.EFFORT_TAKES_EFFECT,
            )
        }
        compose.onNodeWithText("🧠 ✓ Reasoning effort set to medium").assertIsDisplayed()
        compose.onNodeWithText("Takes effect on your next message.").assertIsDisplayed()
    }

    @Test
    fun without_a_change_no_line_is_drawn() {
        val state = TypedChatState(turns = listOf(TypedChatTurn(prompt = "Hello", reply = "Hi", source = PromptSource.Typed)))
        compose.setContent {
            KargaChatScreen(
                state = state, model = "glm-5.3", subtitle = "Online", suggestions = emptyList(), dictationOn = false,
                onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = null, onSuggestion = {}, onAttach = {}, onDictate = {},
            )
        }
        compose.onNodeWithText("🧠 ✓ Reasoning effort set to medium").assertDoesNotExist()
    }
}
