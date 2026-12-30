package com.karga.android.ui.karga.pairing

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.pairing.Refusal
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F04.06–F04.09 and F01.08–F01.10 on the approved copy: each notice shows its text, its one action
 * fires, and the frame renders to a PNG for review.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class RefusalScreensTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        val out = File(dir, "$name.png")
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("render written", out.length() > 0)
    }

    @Test
    fun `F04 06 key refused shows its notice and try again fires`() {
        var tried = 0
        compose.setContent { KargaRefusalScreen(reason = Refusal.SignatureRejected, onTryAgain = { tried++ }) }
        compose.onNodeWithText("The server didn’t recognise this phone").assertIsDisplayed()
        compose.onNodeWithText(KargaRefusalCopy.BACKDROP_TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaRefusalCopy.TRY_AGAIN).performClick()
        assertEquals(1, tried)
        capture("F04.06-key-refused")
    }

    @Test
    fun `F04 07 code no longer active renders`() {
        compose.setContent { KargaRefusalScreen(reason = Refusal.NoSession, onTryAgain = {}) }
        compose.onNodeWithText("That code no longer works").assertIsDisplayed()
        capture("F04.07-code-inactive")
    }

    @Test
    fun `F04 08 request refused renders`() {
        compose.setContent { KargaRefusalScreen(reason = Refusal.BadRequest, onTryAgain = {}) }
        compose.onNodeWithText("The server said no").assertIsDisplayed()
        capture("F04.08-join-refused")
    }

    @Test
    fun `F04 09 too many attempts renders`() {
        compose.setContent { KargaRefusalScreen(reason = Refusal.RateLimited, onTryAgain = {}) }
        compose.onNodeWithText("Too many attempts").assertIsDisplayed()
        capture("F04.09-attempt-limit")
    }

    @Test
    fun `F01 08 camera starting shows its copy`() {
        compose.setContent { KargaScanScreen(onClose = {}, onPasteLink = {}, feed = CameraFeed.STARTING) }
        compose.onNodeWithText("Starting camera\u2026").assertIsDisplayed()
        compose.onNodeWithText("Keep the code in view.").assertIsDisplayed()
        compose.onNodeWithText("Paste pairing code").assertIsDisplayed()
        capture("F01.08-camera-starting")
    }

    @Test
    fun `F01 09 no camera feed shows its copy`() {
        compose.setContent { KargaScanScreen(onClose = {}, onPasteLink = {}, feed = CameraFeed.NO_FEED) }
        compose.onNodeWithText("The camera isn’t showing anything").assertIsDisplayed()
        compose.onNodeWithText("Paste the pairing code instead, or close the scanner.").assertIsDisplayed()
        capture("F01.09-camera-unavailable")
    }

    @Test
    fun `F01 10 blocked camera offers scan again and paste`() {
        var scanAgain = 0
        var pasted = 0
        compose.setContent {
            KargaCameraBlockedScreen(onClose = {}, onScanAgain = { scanAgain++ }, onPasteLink = { pasted++ })
        }
        compose.onNodeWithText(KargaCameraBlockedCopy.TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaCameraBlockedCopy.SCAN_AGAIN).performClick()
        assertEquals(1, scanAgain)
        compose.onNodeWithText(KargaCameraBlockedCopy.PASTE).performClick()
        assertEquals(1, pasted)
        capture("F01.10-camera-access-blocked")
    }
}
