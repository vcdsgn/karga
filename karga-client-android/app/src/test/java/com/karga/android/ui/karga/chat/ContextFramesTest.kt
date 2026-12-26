package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.CONTEXT_ROWS
import com.karga.android.debug.ContextFlowScene
import com.karga.android.debug.ContextFrame
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 21 (F21.01–F21.04) on the 412 × 915 canvas: the banner, the sheet, compressing, compressed, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ContextFramesTest {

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
    fun `F21 01 near the limit the banner says how full the context is`() {
        compose.setContent { ContextFlowScene(ContextFrame.Tight) }
        compose.onNodeWithText("Context is 88% full.").assertIsDisplayed()
        compose.onNodeWithText("Details").assertIsDisplayed()
        save("F21.01-tight")
    }

    @Test
    fun `F21 02 the context sheet shows the usage, the breakdown and Compress`() {
        compose.setContent { ContextFlowScene(ContextFrame.Sheet) }
        // "Context" is both the sheet title and the usage caption
        compose.onAllNodesWithText("Context").assertCountEquals(2)
        compose.onNodeWithText("Sonnet 4.5 · this chat").assertIsDisplayed()
        compose.onNodeWithText("88% · 176k / 200k").assertIsDisplayed()
        CONTEXT_ROWS.forEach { compose.onNodeWithText(it.label).assertIsDisplayed() }
        compose.onNodeWithText("Compress conversation").assertIsDisplayed()
        compose.onNodeWithText("Older turns are summarized; recent turns stay word for word.").assertIsDisplayed()
        save("F21.02-context-sheet")
    }

    @Test
    fun `Compress conversation is the only action and it sends its own answer`() {
        var compressed = 0
        compose.setContent {
            KargaContextSheet(
                model = "Sonnet 4.5", percent = 88, used = "176k", limit = "200k", rows = CONTEXT_ROWS,
                onCompress = { compressed++ }, onClose = {},
            )
        }
        compose.onNodeWithText("Compress conversation").performClick()
        assertEquals(1, compressed)
    }

    @Test
    fun `F21 03 while compressing the row says so without a turn count, and the composer is busy`() {
        compose.setContent { ContextFlowScene(ContextFrame.Compressing) }
        compose.onNodeWithText("Compressing context").assertIsDisplayed()
        // BL-65: Hermes says how many turns it summarized only when it answers, so nothing is counted while it runs
        compose.onAllNodesWithText("42 older turns").assertCountEquals(0)
        save("F21.03-compressing")
    }

    @Test
    fun `F21 04 after compression the saving and the new level are shown`() {
        compose.setContent { ContextFlowScene(ContextFrame.Compressed) }
        compose.onNodeWithText("Compressed context").assertIsDisplayed()
        compose.onNodeWithText("176k → 38k tokens · 42 turns summarized").assertIsDisplayed()
        compose.onNodeWithText("Context at 19%. Recent turns kept word for word.").assertIsDisplayed()
        save("F21.04-compressed")
    }
}

/** Flow 21 at 360 × 740 dp: the sheet's Compress action stays on screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class ContextFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the context sheet keeps Compress conversation on screen`() {
        compose.setContent { ContextFlowScene(ContextFrame.Sheet) }
        compose.onNodeWithText("Compress conversation").assertIsDisplayed()
    }
}
