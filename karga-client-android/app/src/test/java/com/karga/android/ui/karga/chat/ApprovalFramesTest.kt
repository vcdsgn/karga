package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.ApprovalFlowScene
import com.karga.android.debug.ApprovalOverlay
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

private const val COMMAND = "find /var/backups -mtime +30 -delete"
private const val REASON = "Delete 14 snapshots older than 30 days in /var/backups."
private const val REPLY = "Done. Deleted 14 snapshots and freed 41 GB. /var/backups is now at 76%. " +
    "Tonight's backup should have room; I'll check it tomorrow morning if you want."

/** Flow 11 (F11.01–F11.05) on the 412 × 915 canvas: copy against the frames, callbacks, and renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ApprovalFramesTest {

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
    fun `the approval copy and the resolved line match the frames`() {
        assertEquals(
            "This adds the “$COMMAND” pattern to your permanent allowlist on studio. " +
                "Hermes won't ask again for commands like this — in this chat or any future one.",
            KargaApprovalCopy.alwaysBody(COMMAND, "studio"),
        )
        assertEquals("Always allowed · saved on studio", KargaApprovalState.Allowed(KargaApprovalScope.Always, "studio").resolvedLine())
        assertNull(KargaApprovalState.Pending.resolvedLine())
    }

    @Test
    fun `F11 01 approval needed shows the reason, the command and the three answers`() {
        var ran = 0
        var rejected = 0
        var more = 0
        compose.setContent {
            ApprovalFlowScene(
                state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true,
                onRun = { ran++ }, onReject = { rejected++ }, onMore = { more++ },
            )
        }
        compose.onNodeWithText("Approval needed").assertIsDisplayed()
        compose.onNodeWithText(REASON).assertIsDisplayed()
        compose.onNodeWithText("Waiting for approval").assertIsDisplayed()
        compose.onNodeWithText("Run").performClick()
        compose.onNodeWithText("Reject").performClick()
        compose.onNodeWithText("More approval options").performClick()
        assertEquals(listOf(1, 1, 1), listOf(ran, rejected, more))
        save("F11.01-approval")
    }

    /** F16.02 is the approval that a notification opens: the same frame as F11.01, so it reuses that scene. */
    @Test
    fun `F16 02 the approval a notification opens is the F11 01 frame`() {
        compose.setContent {
            ApprovalFlowScene(state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true)
        }
        compose.onNodeWithText("Approval needed").assertIsDisplayed()
        compose.onNodeWithText("Run").assertIsDisplayed()
        save("F16.02-opens-approval")
    }

    @Test
    fun `F11 02 more approval options lists the answers with their rules, and hides reject with a reason`() {
        var session = 0
        var always = 0
        var reject = 0
        compose.setContent {
            ApprovalFlowScene(
                state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true,
                overlay = ApprovalOverlay.Options,
                onAllowSession = { session++ }, onAlwaysAllow = { always++ }, onRejectWithReason = { reject++ },
            )
        }
        compose.onNodeWithText("Don't ask again for this command until the chat ends.").assertIsDisplayed()
        compose.onNodeWithText("Adds a permanent pattern to the allowlist on studio.").assertIsDisplayed()
        // DG6 §18: no supported reason route, so the option is hidden and ordinary Reject stays on the card
        compose.onAllNodesWithText("Reject with a reason").assertCountEquals(0)
        compose.onNodeWithText("Allow this session").performClick()
        compose.onNodeWithText("Always allow…").performClick()
        assertEquals(listOf(1, 1, 0), listOf(session, always, reject))
        save("F11.02-more-options")
    }

    @Test
    fun `F11 03 always allow asks before it saves the pattern, and cancel saves nothing`() {
        var confirmed = 0
        var dismissed = 0
        compose.setContent {
            ApprovalFlowScene(
                state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true,
                overlay = ApprovalOverlay.AlwaysDialog,
                onConfirmAlways = { confirmed++ }, onDismiss = { dismissed++ },
            )
        }
        compose.onNodeWithText("Always allow this command?").assertIsDisplayed()
        compose.onNodeWithText(KargaApprovalCopy.alwaysBody(COMMAND, "studio")).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0 to 1, confirmed to dismissed)
        save("F11.03-always-allow")
    }

    @Test
    fun `F11 04 an always-allowed command shows the saved rule, the running tool and no answer buttons`() {
        compose.setContent {
            ApprovalFlowScene(
                state = KargaApprovalState.Allowed(KargaApprovalScope.Always, "studio"),
                tool = KargaToolStatus.Running, cardFirst = true, busy = true,
            )
        }
        compose.onNodeWithText("Always allowed · saved on studio").assertIsDisplayed()
        compose.onNodeWithText("Running command").assertIsDisplayed()
        compose.onAllNodesWithText("Run").assertCountEquals(0)
        compose.onAllNodesWithText("Reject").assertCountEquals(0)
        save("F11.04-running")
    }

    @Test
    fun `F11 05 a finished command reads as done, and the reply follows it`() {
        compose.setContent {
            ApprovalFlowScene(
                state = KargaApprovalState.Allowed(KargaApprovalScope.Always, "studio"),
                tool = KargaToolStatus.Done, cardFirst = true, busy = false, replyDone = true,
            )
        }
        compose.onNodeWithText("Ran command").assertIsDisplayed()
        compose.onNodeWithText("Always allowed · saved on studio").assertIsDisplayed()
        compose.onNodeWithText(REPLY).assertIsDisplayed()
        save("F11.05-done")
    }
}

/** F11.01 at the narrow 360 × 740 dp size: the three answers stay on screen (the frames are 412 wide). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class ApprovalFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the approval card keeps Run, Reject and More on screen`() {
        compose.setContent {
            ApprovalFlowScene(state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true)
        }
        compose.onNodeWithText("Run").assertIsDisplayed()
        compose.onNodeWithText("Reject").assertIsDisplayed()
        compose.onNodeWithText("More approval options").assertIsDisplayed()
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "F11.01-approval-360.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
