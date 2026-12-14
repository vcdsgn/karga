package com.karga.android.ui.karga.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.karga.kit.KARGA_CLOSE
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The tool detail sheet's height rule (design requests, section 17): the body hugs short content, scrolls long
 * content, and is capped at the smaller of 480 dp and the height left on screen. Close stays visible. Checked at
 * the canvas size (412 × 915) and at the narrow reference phone (360 × 740).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ToolDetailSheetCanvasHeightTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `a long output is capped at 480 dp, a short one hugs its content`() {
        checkHeights(compose, longOutput = 160)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class ToolDetailSheetNarrowHeightTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `a long output is capped at 480 dp, a short one hugs its content`() {
        checkHeights(compose, longOutput = 160)
    }
}

private fun checkHeights(compose: AndroidComposeTestRule<*, FrameHostActivity>, longOutput: Int) {
    val density = compose.activity.resources.displayMetrics.density
    val capPx = (480 * density).toInt()
    // one composition; the output changes through state (the rule allows a single setContent)
    val output = mutableStateOf(List(longOutput) { "backup line $it: ok" }.joinToString("\n"))
    compose.setContent { SheetAtBottom(output.value) }

    // long output: the body scrolls and is capped
    compose.waitForIdle()
    val long = compose.onNodeWithTag(KARGA_TOOL_BODY_TAG).fetchSemanticsNode().size
    assertTrue("long body ${long.height}px must not exceed ${capPx}px", long.height <= capPx + 1)
    compose.onNodeWithContentDescription(KARGA_CLOSE).assertIsDisplayed()
    val screen = compose.onRoot().fetchSemanticsNode().size
    assertTrue("the body stays inside the screen", long.height < screen.height)
    saveRender(compose, "tool-detail-long-${screen.width}x${screen.height}")

    // short output: the body is as tall as its content, well under the cap
    compose.runOnIdle { output.value = "ok" }
    compose.waitForIdle()
    val short = compose.onNodeWithTag(KARGA_TOOL_BODY_TAG).fetchSemanticsNode().size
    assertTrue("short body ${short.height}px must hug its content", short.height < capPx / 2)
    compose.onNodeWithContentDescription(KARGA_CLOSE).assertIsDisplayed()
}

@Composable
private fun SheetAtBottom(output: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        KargaToolDetailSheet(
            detail = ToolDetail(
                heading = "Ran command",
                subtitle = "terminal \u00b7 1.4 s \u00b7 exit 0",
                inputLanguage = "bash",
                input = "tail -n 160 /var/log/backup/nightly.log",
                output = output,
            ),
            onCopy = { true },
            onClose = {},
        )
    }
}

private fun saveRender(compose: AndroidComposeTestRule<*, FrameHostActivity>, name: String) {
    compose.waitForIdle()
    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
    val dir = java.io.File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
    dir.mkdirs()
    java.io.File(dir, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
}
