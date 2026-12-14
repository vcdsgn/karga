package com.karga.android.ui.karga.chat

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.theme.KargaTokenColors
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The quiet line a machine notice becomes (issue #5): one line closed, the rest on tap, and a notice that is only
 * one line shown whole without a tap.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class NoticeRowTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val line = "Background process proc_ca93b1a83862 completed normally (exit code 0)."
    private val text = "[IMPORTANT: $line\nCommand: karga-ci-watch\nOutput: run 8 finished green"

    private fun show(text: String) {
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaReviewNotice(text)
            }
        }
    }

    @Test
    fun `closed it is one quiet line without the bracket`() {
        show(text)
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.onNodeWithText("Command: karga-ci-watch", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a tap opens the rest and a second tap closes it`() {
        show(text)
        compose.onNodeWithText(line).performClick()
        compose.onNodeWithText("Command: karga-ci-watch\nOutput: run 8 finished green").assertIsDisplayed()
        compose.onNodeWithText(line).performClick()
        compose.onNodeWithText("Command: karga-ci-watch", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a notice that fits one line is shown whole and takes no tap`() {
        show("[System: Model switched.]")
        compose.onNodeWithText("Model switched.").assertIsDisplayed().assertHasNoClickAction()
    }

    @Test
    fun `a one-line notice too long for the row keeps its whole text for the tap`() {
        val line = "The active model for this chat has changed to glm-5.3 via provider zai."
        show("[System: $line]")
        compose.onNodeWithText(line).assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText(line).performClick()
        // the quiet line, then the whole text beside the rule
        compose.onAllNodesWithText(line).assertCountEquals(2)
    }

    @Test
    fun `a short review summary is shown whole and takes no tap`() {
        val summary = "\uD83D\uDCBE Self-improvement review: nothing to note."
        show(summary)
        compose.onNodeWithText(summary).assertIsDisplayed().assertHasNoClickAction()
    }
}
