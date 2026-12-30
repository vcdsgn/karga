package com.karga.android.ui.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.karga.chat.KARGA_WAITING_TAG
import com.karga.android.ui.karga.chat.KARGA_WORKING_TAG
import com.karga.android.ui.karga.chat.KargaMessageAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatScreenPreview

/**
 * A turn that failed is not the user's Stop (karga-dev #13). Hermes ends it with `status: "error"` and its own
 * account of what went wrong; the screen shows that account in the danger tone with Retry, and keeps "Reply
 * interrupted" for a Stop. While Hermes waits on its provider, its wait line stands in for "Thinking".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FailedTurnStateTest {
    private val turn = TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Sending)

    @Test
    fun `a failed turn ends as Failed with Hermes' account, and the composer is free`() {
        val state = TypedChatState(turns = listOf(turn))
            .apply(TypedChatUpdate.Failed("The model provider is rate-limiting requests (openai). Your message was not answered.\nDetails: 429 Too Many Requests"))
        val last = state.turns.single()
        assertEquals(TypedChatTurn.Status.Failed, last.status)
        assertEquals("The model provider is rate-limiting requests (openai). Your message was not answered.\nDetails: 429 Too Many Requests", last.failure)
        assertEquals("", last.reply)
        assertFalse("the composer must reopen: the message is kept for Retry", state.busy)
        assertNull(state.runningTurnId)
    }

    @Test
    fun `a failure Hermes wrote no reason for is Failed with no account`() {
        val last = TypedChatState(turns = listOf(turn)).apply(TypedChatUpdate.Failed(null)).turns.single()
        assertEquals(TypedChatTurn.Status.Failed, last.status)
        assertNull(last.failure)
    }

    @Test
    fun `a failed turn leaves its cards and stops its running tools like any ended turn`() {
        val running = ToolCall(kind = ToolCall.Kind.Terminal, title = "Ran command", target = "df -h", running = true, id = "c1")
        val asked = TurnApproval(requestId = "srq-1", command = "rm -rf /tmp/x", reason = "clean up", allowSession = false, allowAlways = false)
        val last = TypedChatState(turns = listOf(turn.copy(tools = listOf(running), approval = asked)))
            .apply(TypedChatUpdate.Failed("x")).turns.single()
        assertTrue(last.tools.single().stopped)
        assertFalse(last.tools.single().running)
        assertNull("an unanswered approval cannot be answered once its turn failed", last.approval)
    }

    @Test
    fun `the wait line stands on the turn while Hermes waits and leaves when text streams`() {
        var state = TypedChatState(turns = listOf(turn))
        state = state.apply(TypedChatUpdate.Waiting("⏳ rate limited — retrying in 30s (attempt 2/5)"))
        assertEquals("⏳ rate limited — retrying in 30s (attempt 2/5)", state.turns.single().waiting)
        assertEquals(TypedChatTurn.Status.Sending, state.turns.single().status)

        state = state.apply(TypedChatUpdate.Waiting("⏳ rate limited — retrying in 60s (attempt 3/5)"))
        assertEquals("one line, rewritten: the latest wait", "⏳ rate limited — retrying in 60s (attempt 3/5)", state.turns.single().waiting)

        // the provider answers: text arrives and the wait line goes
        state = state.apply(TypedChatUpdate.Delta("Looking at the disk"))
        assertNull(state.turns.single().waiting)
        assertEquals("Looking at the disk", state.turns.single().reply)

        // and Hermes clearing the line itself clears it too
        state = state.apply(TypedChatUpdate.Waiting("⏳ waiting")).apply(TypedChatUpdate.Waiting(""))
        assertNull(state.turns.single().waiting)
    }

    @Test
    fun `the wait line leaves when the turn ends, either way`() {
        val waiting = TypedChatState(turns = listOf(turn)).apply(TypedChatUpdate.Waiting("⏳ retrying"))
        assertNull(waiting.apply(TypedChatUpdate.Complete).turns.single().waiting)
        assertNull(waiting.apply(TypedChatUpdate.Failed("gave up")).turns.single().waiting)
    }

    @Test
    fun `Retry sends the failed prompt again as a new turn and keeps the failed one above`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(TypedChatPort { text ->
            sent += text
            flowOf(TypedChatUpdate.Failed("The model provider is overloaded."))
        }, this)
        controller.edit("Check the backups")
        controller.send()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Failed, controller.state.value.turns.single().status)
        controller.edit("typed meanwhile")

        controller.retry()
        runCurrent()
        assertEquals(listOf("Check the backups", "Check the backups"), sent)
        assertEquals("the failed turn stays above", 2, controller.state.value.turns.size)
        assertEquals(TypedChatTurn.Status.Failed, controller.state.value.turns[0].status)
        assertEquals("typed meanwhile", controller.state.value.draft)
    }

    @Test
    fun `the banner says what Hermes said, without its terminal-only next step`() {
        val hermes = "The model provider is rate-limiting requests (openai). Your message was not answered.\n" +
            "Details: 429 Too Many Requests\n" +
            "Wait a moment, then /retry."
        assertEquals(
            "The model provider is rate-limiting requests (openai). Your message was not answered.\nDetails: 429 Too Many Requests",
            KargaChatStateCopy.failed(hermes),
        )
        assertEquals("That reply didn’t make it. Your message is still here.", KargaChatStateCopy.failed(null))
        assertEquals("That reply didn’t make it. Your message is still here.", KargaChatStateCopy.failed("  "))
        // a reason that is only a terminal hint still gets the plain account, never an empty banner
        assertEquals("That reply didn’t make it. Your message is still here.", KargaChatStateCopy.failed("Send /retry, or switch with /model."))
    }
}

/** The screen: a failed turn's banner is the danger tone, and the wait line takes "Thinking"'s place. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class FailedTurnScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun show(turn: TypedChatTurn, onRetry: () -> Unit = {}) {
        compose.setContent {
            KargaChatScreenPreview(
                state = TypedChatState(turns = listOf(turn)), model = "glm-5.3", subtitle = "studio",
                dictationOn = false, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                onMessageAction = { action, _ -> if (action == KargaMessageAction.Retry) onRetry() },
            )
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    @Test
    fun `a failed turn shows Hermes' account with Retry, and not the interrupted banner`() {
        var retried = 0
        val reason = "The model provider is rate-limiting requests (openai). Your message was not answered.\nDetails: 429 Too Many Requests"
        show(TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Failed, failure = reason)) { retried++ }
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNodeWithText("That reply got cut off. Your message is still here.").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun `a failed turn without an account gets the plain one`() {
        show(TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Failed))
        compose.onNodeWithText("That reply didn’t make it. Your message is still here.").assertIsDisplayed()
    }

    @Test
    fun `while Hermes waits its line takes the place of Thinking`() {
        val waiting = "⏳ rate limited — retrying in 30s (attempt 2/5)"
        show(TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Sending, waiting = waiting))
        compose.onNodeWithTag(KARGA_WAITING_TAG).assertIsDisplayed()
        assertEquals("Thinking steps aside", 0, compose.onAllNodesWithTag(KARGA_WORKING_TAG).fetchSemanticsNodes().size)
    }

    @Test
    fun `with no wait line, Thinking is back`() {
        show(TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Sending))
        assertEquals(1, compose.onAllNodesWithTag(KARGA_WORKING_TAG).fetchSemanticsNodes().size)
        compose.onAllNodesWithTag(KARGA_WAITING_TAG).assertCountEquals(0)
    }

    @Test
    fun `the wait line is gone once the turn is over`() {
        show(TypedChatTurn("Check the backups", status = TypedChatTurn.Status.Failed, failure = "x", waiting = "⏳ retrying"))
        compose.onAllNodesWithTag(KARGA_WAITING_TAG).assertCountEquals(0)
    }
}
