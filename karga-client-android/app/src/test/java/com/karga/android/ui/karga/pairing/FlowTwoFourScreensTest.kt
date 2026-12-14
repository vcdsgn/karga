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
import androidx.compose.ui.test.performTextInput
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 02 (paste link), Flow 03 (expired notice), Flow 04 (unreachable notice): copy, callbacks, renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class FlowTwoFourScreensTest {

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
    fun `F02 02 paste link shows the copy, takes input and continues`() {
        var continued = 0
        var back = 0
        compose.setContent {
            var link by remember { mutableStateOf("") }
            KargaPasteLinkScreen(value = link, onValueChange = { link = it }, onBack = { back++ }, onContinue = { continued++ })
        }
        compose.onNodeWithText(KargaPasteCopy.HEADLINE).assertIsDisplayed()
        compose.onNodeWithText(KargaPasteCopy.HELPER).assertIsDisplayed()
        compose.onNodeWithContentDescription("Pairing link").performClick().performTextInput("karga://pair/studio#k7Qe")
        compose.onNodeWithContentDescription("Clear link").performClick()
        compose.onNodeWithText(KargaPasteCopy.CONTINUE).performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, continued)
        assertEquals(1, back)
        save("F02.02-paste-link")
    }

    @Test
    fun `F04 03 unreachable names the server and offers retry and Tailscale`() {
        var retried = 0
        var opened = 0
        compose.setContent { KargaUnreachableScreen(serverName = "studio", onTryAgain = { retried++ }, onOpenTailscale = { opened++ }) }
        compose.onNodeWithText("Can't reach studio").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithText("Open Tailscale").performClick()
        assertEquals(1, retried)
        assertEquals(1, opened)
        save("F04.03-unreachable")
    }

    @Test
    fun `F04 12 unreachable shows the pairing address without assuming a server name`() {
        compose.setContent {
            KargaUnreachableScreen(serverName = null, address = "studio:8904", onTryAgain = {}, onOpenTailscale = {})
        }
        compose.onNodeWithText("Pairing with studio:8904…").assertIsDisplayed()
        compose.onNodeWithText("Can't reach studio:8904").assertIsDisplayed()
        compose.onNodeWithText("Check that this phone and the server are connected to your tailnet, then try again.")
            .assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("Open Tailscale").assertIsDisplayed()
    }

    @Test
    fun `F03 02 expired names the server and offers scan again and paste`() {
        var again = 0
        var pasted = 0
        compose.setContent { KargaExpiredScreen(serverName = "studio", onScanAgain = { again++ }, onPasteLink = { pasted++ }) }
        compose.onNodeWithText("This code has expired").assertIsDisplayed()
        compose.onNodeWithText("Run karga pair on studio again, then scan the new code.").assertIsDisplayed()
        compose.onNodeWithText("Scan again").performClick()
        compose.onNodeWithText("Paste a link instead").performClick()
        assertEquals(1, again)
        assertEquals(1, pasted)
        save("F03.02-expired")
    }
}
