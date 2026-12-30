package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.BUSY_COMMAND
import com.karga.android.debug.BUSY_FOLLOW_UP
import com.karga.android.debug.BUSY_LOG
import com.karga.android.debug.BusyFlowScene
import com.karga.android.debug.BusyFrame
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 14 (F14.01–F14.06) on the 412 × 915 canvas: the frames, the mode sheet, the queued row, and the send rule. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class BusyFramesTest {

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
    fun `F14 01 typing while busy shows the follow-up with the Steer chip and a send`() {
        compose.setContent { BusyFlowScene(BusyFrame.Typing) }
        compose.onNodeWithText("Thinking").assertIsDisplayed()
        compose.onNodeWithText("Read log").assertIsDisplayed()
        compose.onNodeWithText(BUSY_LOG).assertIsDisplayed()
        compose.onNodeWithText("Running command").assertIsDisplayed()
        compose.onNodeWithText(BUSY_COMMAND).assertIsDisplayed()
        compose.onNodeWithText(BUSY_FOLLOW_UP).assertIsDisplayed()
        compose.onNodeWithText("Steer").assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaChatCopy.SEND).assertIsDisplayed()
        save("F14.01-typing-busy")
    }

    @Test
    fun `F14 02 the mode sheet lists the four ways to send and the queue default`() {
        compose.setContent { BusyFlowScene(BusyFrame.ModeSheet) }
        compose.onNodeWithText("While Hermes is working").assertIsDisplayed()
        compose.onNodeWithText("What happens to your message").assertIsDisplayed()
        compose.onNodeWithText("Add it after the next tool call, without stopping.").assertIsDisplayed()
        compose.onNodeWithText("Send it when this turn finishes.").assertIsDisplayed()
        compose.onNodeWithText("Stop this turn and send it now.").assertIsDisplayed()
        compose.onNodeWithText("/btw: a side question that doesn't change the task.").assertIsDisplayed()
        compose.onNodeWithText("Default").assertIsDisplayed()
        compose.onNodeWithText("Use Queue by default on studio").assertIsDisplayed()
        save("F14.02-busy-mode")
    }

    @Test
    fun `choosing a mode or toggling the default sends nothing, it only sets the mode`() {
        val chosen = mutableStateOf<KargaBusyMode?>(null)
        var requested: Boolean? = null
        var closed = 0
        compose.setContent {
            KargaBusyModeSheet(
                selected = KargaBusyMode.Steer,
                queueDefault = true,
                host = "studio",
                onSelect = { chosen.value = it },
                onRequestQueueDefault = { requested = it },
                onClose = { closed++ },
            )
        }
        compose.onNodeWithText("Interrupt").performClick()
        compose.onNodeWithText("Use Queue by default on studio").performClick()
        assertEquals(KargaBusyMode.Interrupt, chosen.value)
        // DG6 §21: the default toggle requests a change (off, since it is on); the host confirms it
        assertEquals(false, requested)
        assertEquals(0, closed)
    }

    @Test
    fun `F14 03 a queued message shows its text with Steer now and Remove`() {
        compose.setContent { BusyFlowScene(BusyFrame.Queued) }
        compose.onNodeWithText(BUSY_FOLLOW_UP).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaBusyCopy.STEER_NOW).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaBusyCopy.REMOVE).assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        save("F14.03-queued")
    }

    @Test
    fun `F14 04 a stopped turn says so and keeps the follow-up that came after`() {
        compose.setContent { BusyFlowScene(BusyFrame.Stopped) }
        compose.onNodeWithText("Thought for 6s").assertIsDisplayed()
        compose.onNodeWithText("Stopped").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Stop").assertCountEquals(0)
        compose.onNodeWithText(BUSY_COMMAND).assertIsDisplayed()
        compose.onNodeWithText(KargaBusyCopy.YOU_STOPPED).assertIsDisplayed()
        compose.onNodeWithText(BUSY_FOLLOW_UP).assertIsDisplayed()
        save("F14.04-stopped")
    }

    @Test
    fun `F14 05 the queue draft shows its chip and no typed text`() {
        compose.setContent { BusyFlowScene(BusyFrame.QueueDraft) }
        compose.onNodeWithText("Queue").assertIsDisplayed()
        compose.onAllNodesWithText(BUSY_FOLLOW_UP).assertCountEquals(0)
        save("F14.05-queue-draft")
    }

    @Test
    fun `F14 06 the interrupt draft shows its chip`() {
        compose.setContent { BusyFlowScene(BusyFrame.InterruptDraft) }
        compose.onNodeWithText("Interrupt").assertIsDisplayed()
        save("F14.06-interrupt-draft")
    }

    @Test
    fun `Send is live with typed text during a busy turn and inert while the draft is empty`() {
        val typed = mutableStateOf("")
        var sent = 0
        compose.setContent {
            KargaComposer(
                value = typed.value,
                onValueChange = { typed.value = it },
                dictationOn = true,
                onSend = { sent++ },
                onDictate = {},
                onAttach = {},
                busy = true,
                onStop = {},
                busyMode = KargaBusyMode.Steer,
                onBusyMode = {},
            )
        }
        compose.onNodeWithContentDescription(KargaChatCopy.SEND).assertIsNotEnabled()
        compose.onNodeWithContentDescription(KargaChatCopy.SEND).performClick()
        assertEquals(0, sent)
        typed.value = BUSY_FOLLOW_UP
        compose.waitForIdle()
        compose.onNodeWithContentDescription(KargaChatCopy.SEND).performClick()
        assertEquals(1, sent)
    }
}

/** DG6 §21 and §18 rules that need no Android view: the busy-mode fallback and the once-approval answer. */
class BusyModeRulesTest {
    @Test
    fun `an explicit choice wins, then the configured preference, then Queue`() {
        assertEquals(KargaBusyMode.Interrupt, resolveBusyMode(KargaBusyMode.Interrupt, KargaBusyMode.Steer))
        assertEquals(KargaBusyMode.Steer, resolveBusyMode(null, KargaBusyMode.Steer))
        assertEquals(KargaBusyMode.Queue, resolveBusyMode(null, null))
    }

    @Test
    fun `allowed once has no persistent answer line`() {
        assertNull(KargaApprovalState.Allowed(KargaApprovalScope.Once, "studio").resolvedLine())
        assertEquals("Allowed this session", KargaApprovalState.Allowed(KargaApprovalScope.Session, "studio").resolvedLine())
        assertEquals("Rejected", KargaApprovalState.Rejected.resolvedLine())
    }
}
