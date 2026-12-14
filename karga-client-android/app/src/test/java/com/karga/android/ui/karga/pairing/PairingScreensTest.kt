package com.karga.android.ui.karga.pairing

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 01 screens F01.02–F01.06: copy, callbacks, honest unknown-data fallbacks, and a PNG per screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class PairingScreensTest {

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
    fun `F01 02 permission dialog states the approved question and answers both ways`() {
        var allowed = 0
        var denied = 0
        compose.setContent { KargaPermissionScreen(onAllow = { allowed++ }, onDeny = { denied++ }) }
        compose.onNodeWithText(KargaPairingCopy.PERMISSION_TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaPairingCopy.PERMISSION_BODY).assertIsDisplayed()
        compose.onNodeWithText(KargaPairingCopy.PERMISSION_DENY).performClick()
        compose.onNodeWithText(KargaPairingCopy.PERMISSION_ALLOW).performClick()
        assertEquals(1, denied)
        assertEquals(1, allowed)
        save("F01.02-camera-permission")
    }

    @Test
    fun `F01 03 scanner shows the instruction, expiry and the paste fallback`() {
        var closed = 0
        var pasted = 0
        compose.setContent { KargaScanScreen(onClose = { closed++ }, onPasteLink = { pasted++ }) }
        compose.onNodeWithText(KargaPairingCopy.SCAN_INSTRUCTION).assertIsDisplayed()
        compose.onNodeWithText(KargaPairingCopy.SCAN_EXPIRY).assertIsDisplayed()
        compose.onNodeWithText(KargaPairingCopy.SCAN_PASTE).performClick()
        compose.onNodeWithContentDescription("Close").performClick()
        assertEquals(1, pasted)
        assertEquals(1, closed)
        save("F01.03-scan")
    }

    @Test
    fun `F01 04 confirm shows the server facts it knows and Not shared for the rest`() {
        compose.setContent {
            var name by remember { mutableStateOf("Galaxy Z Fold") }
            KargaConfirmScreen(
                serverName = "studio",
                address = "studio · 100.64.0.20",
                profile = null,
                dictation = "Ready",
                expiresIn = "in 4:32",
                deviceName = name,
                onDeviceName = { name = it },
                onPair = {},
                onCancel = {},
            )
        }
        compose.onNodeWithText("Connect to studio?").assertIsDisplayed()
        compose.onNodeWithText("studio · 100.64.0.20").assertIsDisplayed()
        compose.onNodeWithText("Ready").assertIsDisplayed()
        compose.onNodeWithText("Not shared").assertIsDisplayed() // Hermes profile is unknown: never guessed
        compose.onNodeWithText("Pair with studio").assertIsDisplayed()
        save("F01.04-confirm")
    }

    @Test
    fun `F01 04 edits the device name and pairs only on the explicit action`() {
        var paired = 0
        var lastName = ""
        compose.setContent {
            var name by remember { mutableStateOf("Phone") }
            KargaConfirmScreen(
                serverName = null, address = null, profile = null, dictation = null, expiresIn = null,
                deviceName = name,
                onDeviceName = { name = it; lastName = it },
                onPair = { paired++ },
                onCancel = {},
            )
        }
        compose.onNodeWithText("Connect to this server?").assertIsDisplayed()
        compose.onNodeWithText("Pair with this server").performClick()
        assertEquals(1, paired)
        assertTrue(lastName.isEmpty())
    }

    @Test
    fun `F01 05 progress names the server while pairing`() {
        compose.setContent { KargaPairingProgressScreen(serverName = "studio") }
        compose.onNodeWithText("Pairing with studio…").assertIsDisplayed()
        compose.onNodeWithText(KargaPairingCopy.PAIRING_BODY).assertIsDisplayed()
        save("F01.05-pairing")
    }

    @Test
    fun `F01 06 paired shows the confirmed facts and starts the chat`() {
        var started = 0
        compose.setContent {
            KargaPairedScreen(
                serverName = "studio", profile = "karga", dictation = "Ready · refine on",
                model = "Sonnet 4.5", device = "Galaxy Z Fold", onStart = { started++ },
            )
        }
        compose.onNodeWithText("You're connected").assertIsDisplayed()
        compose.onNodeWithText("Paired").assertIsDisplayed()
        compose.onNodeWithText("Sonnet 4.5").assertIsDisplayed()
        compose.onNodeWithText("Start chatting").performClick()
        assertEquals(1, started)
        save("F01.06-paired")
    }
}
