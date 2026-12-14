package com.karga.android.ui.karga

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.karga.android.debug.FrameHostActivity
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F01.01 welcome: approved copy, both actions reachable, callbacks wired. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class KargaWelcomeScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun render(scan: () -> Unit = {}, paste: () -> Unit = {}) {
        compose.setContent {
            KargaWelcomeScreen(onScanCode = scan, onPasteLink = paste)
        }
    }

    @Test
    fun `shows the approved copy`() {
        render()
        compose.onNodeWithText(KargaWelcomeCopy.HEADLINE).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.SUPPORT).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.SCAN).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.PASTE).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.HINT).assertIsDisplayed()
    }

    @Test
    fun `each action calls its own callback`() {
        var scanned = 0
        var pasted = 0
        render(scan = { scanned++ }, paste = { pasted++ })
        compose.onNodeWithText(KargaWelcomeCopy.SCAN).performClick()
        assertEquals(1, scanned)
        assertEquals(0, pasted)
        compose.onNodeWithText(KargaWelcomeCopy.PASTE).performClick()
        assertEquals(1, pasted)
    }

    @Test
    fun `renders the screen to a PNG for review`() {
        render()
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        val out = File(dir, "welcome-render.png")
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("render written", out.length() > 0)
    }
}
