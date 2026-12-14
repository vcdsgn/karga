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
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 05 without dictation: F05.01 confirm ("Not set up") and F05.02 paired (no-dictation copy). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class FlowFiveScreensTest {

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
    fun `F05 01 confirm shows dictation not set up and the paired answer`() {
        var paired = 0
        compose.setContent {
            KargaConfirmScreen(
                serverName = "studio", address = "studio · 100.64.0.20", profile = "karga",
                dictation = "Not set up", expiresIn = "in 4:32",
                deviceName = "Galaxy Z Fold", onDeviceName = {}, nameEditable = false,
                onPair = { paired++ }, onCancel = {},
            )
        }
        compose.onNodeWithText("Connect to studio?").assertIsDisplayed()
        compose.onNodeWithText("Not set up").assertIsDisplayed()
        compose.onNodeWithText("Pair with studio").performClick()
        assertEquals(1, paired)
        save("F05.01-confirm")
    }

    @Test
    fun `F05 02 paired without dictation says how to add it later`() {
        var started = 0
        compose.setContent {
            KargaPairedScreen(
                serverName = "studio", profile = "karga", dictation = "Not set up", model = "Sonnet 4.5",
                device = "Galaxy Z Fold", onStart = { started++ }, dictationReady = false,
            )
        }
        compose.onNodeWithText("You're connected").assertIsDisplayed()
        compose.onNodeWithText(
            "This phone now talks to Hermes on studio. Dictation isn't set up there; add it any time with karga setup dictation.",
        ).assertIsDisplayed()
        compose.onNodeWithText("Not set up").assertIsDisplayed()
        compose.onNodeWithText("Start chatting").performClick()
        assertEquals(1, started)
        save("F05.02-paired-no-dictation")
    }
}
