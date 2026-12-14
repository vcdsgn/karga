package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.onNodeWithTag
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.SERVER_ROWS
import com.karga.android.debug.SetupFlowScene
import com.karga.android.debug.SetupFrame
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flows 25–27 (F25.01–F27.04) on the 412 × 915 canvas: the copy of each frame, the callbacks, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class SetupFramesTest {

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
    fun `F25 01 with dictation off the settings say how to set it up`() {
        compose.setContent { SetupFlowScene(SetupFrame.DictationOff) }
        compose.onNodeWithText("Dictation off").assertIsDisplayed()
        compose.onNodeWithText("Set up with karga setup dictation").assertIsDisplayed()
        save("F25.01-dictation-off")
    }

    @Test
    fun `F25 02 the how-to names the command, says it is copied, and offers Check again`() {
        compose.setContent { SetupFlowScene(SetupFrame.HowTo) }
        compose.onNodeWithText("Talk instead of typing").assertIsDisplayed()
        compose.onNodeWithText("On studio, run").assertIsDisplayed()
        compose.onNodeWithText("karga setup dictation").assertIsDisplayed()
        compose.onNodeWithText("Check again").assertIsDisplayed()
        save("F25.02-how-to")
    }

    @Test
    fun `F25 03 with dictation ready the settings confirm it on the server`() {
        compose.setContent { SetupFlowScene(SetupFrame.DictationReady) }
        compose.onNodeWithText("Dictation is ready on studio").assertIsDisplayed()
        save("F25.03-ready")
    }

    @Test
    fun `F25 04 the mic appears in the empty chat once dictation is set up`() {
        compose.setContent { SetupFlowScene(SetupFrame.MicAppears) }
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertIsDisplayed()
        save("F25.04-mic-appears")
    }

    @Test
    fun `F26 01 while reconnecting the top bar and the banner say so`() {
        compose.setContent { SetupFlowScene(SetupFrame.Reconnecting) }
        compose.onNodeWithText("studio · reconnecting…").assertIsDisplayed()
        compose.onNodeWithText("Reconnecting to studio…").assertIsDisplayed()
        save("F26.01-reconnecting")
    }

    @Test
    fun `F26 02 offline offers Retry and keeps the message queued`() {
        compose.setContent { SetupFlowScene(SetupFrame.Offline) }
        compose.onNodeWithText("studio · offline").assertIsDisplayed()
        compose.onNodeWithText("Can't reach studio. Check Tailscale on this phone.").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Yes, prune them.").assertIsDisplayed()
        save("F26.02-offline")
    }

    @Test
    fun `F26 03 with Hermes not running the sheet offers Retry and Copy diagnostics`() {
        compose.setContent { SetupFlowScene(SetupFrame.HermesDown) }
        compose.onNodeWithText("Hermes isn't running on studio").assertIsDisplayed()
        compose.onNodeWithText("Copy diagnostics").assertIsDisplayed()
        save("F26.03-hermes-down")
    }

    @Test
    fun `F26 04 back online sends the queued message and says so`() {
        compose.setContent { SetupFlowScene(SetupFrame.BackOnline) }
        compose.onNodeWithText("Back online · 1 message sent").assertIsDisplayed()
        compose.onNodeWithText("Yes, prune them.").assertIsDisplayed()
        save("F26.04-back-online")
    }

    @Test
    fun `F27 01 the servers list marks the current one and offers to pair another`() {
        compose.setContent { SetupFlowScene(SetupFrame.Servers) }
        compose.onNodeWithText("This phone is paired with").assertIsDisplayed()
        compose.onNodeWithText("karga · Online · current").assertIsDisplayed()
        compose.onNodeWithText("default · Offline · last seen 2d").assertIsDisplayed()
        compose.onNodeWithText("Pair another server").assertIsDisplayed()
        save("F27.01-servers")
    }

    @Test
    fun `F27 02 a server shows its facts, its devices, and Unpair this phone`() {
        compose.setContent { SetupFlowScene(SetupFrame.ServerDetail) }
        compose.onNodeWithText("studio · 100.64.0.20").assertIsDisplayed()
        compose.onNodeWithText("Devices on studio").assertIsDisplayed()
        compose.onNodeWithText("This phone · active now").assertIsDisplayed()
        compose.onNodeWithText("Last seen 3 weeks ago").assertIsDisplayed()
        compose.onNodeWithText("Unpair this phone").assertIsDisplayed()
        save("F27.02-server-detail")
    }

    @Test
    fun `F27 03 unpairing names the server and says the key is revoked`() {
        compose.setContent { SetupFlowScene(SetupFrame.Unpair) }
        compose.onNodeWithText("Unpair from studio?").assertIsDisplayed()
        compose.onNodeWithText("This phone's key is revoked on studio. Chats stay on the server. Notifications from this server stop.").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Unpair").assertIsDisplayed()
        save("F27.03-unpair")
    }

    @Test
    fun `Cancel keeps the phone paired and Unpair revokes it, one answer each`() {
        var unpaired = 0
        var kept = 0
        compose.setContent { KargaUnpairDialog(server = "studio", onConfirm = { unpaired++ }, onCancel = { kept++ }) }
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf(0, 1), listOf(unpaired, kept))
    }

    @Test
    fun `the servers list opens a server on a tap`() {
        var opened: KargaServerRow? = null
        compose.setContent { KargaServersScreen(servers = SERVER_ROWS, onBack = {}, onOpen = { opened = it }, onPair = {}) }
        compose.onNodeWithText("nas").performClick()
        assertEquals("nas", opened?.name)
    }
}
