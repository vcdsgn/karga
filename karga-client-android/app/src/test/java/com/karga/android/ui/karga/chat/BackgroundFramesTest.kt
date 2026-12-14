package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.BG_PROMPT
import com.karga.android.debug.BG_RESULT
import com.karga.android.debug.BG_SECTIONS
import com.karga.android.debug.BG_TASK
import com.karga.android.debug.BackgroundFlowScene
import com.karga.android.debug.BackgroundFrame
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 15 (F15.01, F15.02, F15.03, F15.05) on the 412 × 915 canvas: the frames, the callbacks, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class BackgroundFramesTest {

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
    fun `F15 01 the started task leaves a banner that says the chat keeps going`() {
        compose.setContent { BackgroundFlowScene(BackgroundFrame.Start) }
        compose.onNodeWithText(BG_PROMPT).assertIsDisplayed()
        compose.onNodeWithText("Running in the background. You can keep chatting.").assertIsDisplayed()
        compose.onNodeWithText("View task").assertIsDisplayed()
        save("F15.01-started")
    }

    @Test
    fun `View task opens the task and leaves the chat as it was`() {
        var viewed = 0
        compose.setContent { KargaBackgroundBanner(onView = { viewed++ }) }
        compose.onNodeWithText("View task").performClick()
        assertEquals(1, viewed)
    }

    @Test
    fun `F15 02 the tasks list groups the tasks by what they need`() {
        compose.setContent { BackgroundFlowScene(BackgroundFrame.Tasks) }
        compose.onNodeWithText("Tasks").assertIsDisplayed()
        compose.onNodeWithText("Needs you").assertIsDisplayed()
        compose.onNodeWithText("Rotate the Grafana API key").assertIsDisplayed()
        compose.onNodeWithText("Waiting for approval").assertIsDisplayed()
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText(BG_TASK).assertIsDisplayed()
        compose.onNodeWithText("Background · 2m 14s").assertIsDisplayed()
        compose.onNodeWithText("Finished today").assertIsDisplayed()
        compose.onNodeWithText("Stopped · disk full on studio").assertIsDisplayed()
        save("F15.02-tasks")
    }

    @Test
    fun `tapping a task opens that task`() {
        var opened: KargaTaskItem? = null
        compose.setContent {
            KargaTasksScreen(sections = BG_SECTIONS, onBack = {}, onOpen = { opened = it })
        }
        compose.onNodeWithText(BG_TASK).performClick()
        assertEquals(BG_TASK, opened?.title)
    }

    @Test
    fun `F15 03 a task shows its summary, its latest activity, and Steer and Stop`() {
        compose.setContent { BackgroundFlowScene(BackgroundFrame.Detail) }
        compose.onNodeWithText(BG_TASK).assertIsDisplayed()
        compose.onNodeWithText("Background task").assertIsDisplayed()
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("09:32 · 2m 14s").assertIsDisplayed()
        compose.onNodeWithText("Sonnet 4.5").assertIsDisplayed()
        compose.onNodeWithText("Nightly backup failure").assertIsDisplayed()
        compose.onNodeWithText("Latest activity").assertIsDisplayed()
        compose.onNodeWithText("restic snapshots --host pi").assertIsDisplayed()
        save("F15.03-task-detail")
    }

    @Test
    fun `Steer and Stop each send their own answer`() {
        var steered = 0
        var stopped = 0
        compose.setContent {
            KargaTaskDetail(
                title = BG_TASK,
                rows = emptyList(),
                activity = emptyList(),
                onBack = {},
                onSteer = { steered++ },
                onStop = { stopped++ },
            )
        }
        compose.onNodeWithText("Steer").performClick()
        compose.onNodeWithText("Stop").performClick()
        assertEquals(1 to 1, steered to stopped)
    }

    @Test
    fun `F15 05 the finished task reads as a result in its own chat, with the reply`() {
        compose.setContent { BackgroundFlowScene(BackgroundFrame.Result) }
        compose.onNodeWithText("Background task · server").assertIsDisplayed()
        compose.onNodeWithText("Thought for 18s").assertIsDisplayed()
        compose.onNodeWithText("Ran 6 tools").assertIsDisplayed()
        compose.onNodeWithText("restic, du, cat").assertIsDisplayed()
        compose.onNodeWithText(BG_RESULT).assertIsDisplayed()
        save("F15.05-result")
    }
}

/** Flow 15 task detail at 360 × 740 dp: the two actions stay on screen side by side. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class BackgroundFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the task detail keeps Steer and Stop on screen`() {
        compose.setContent { BackgroundFlowScene(BackgroundFrame.Detail) }
        compose.onNodeWithText("Steer").assertIsDisplayed()
        compose.onNodeWithText("Stop").assertIsDisplayed()
    }
}
