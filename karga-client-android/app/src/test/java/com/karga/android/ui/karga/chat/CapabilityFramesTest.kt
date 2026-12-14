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
import com.karga.android.debug.CapabilityScene
import com.karga.android.debug.CapabilityTab
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.SettingsFlowScene
import com.karga.android.debug.SettingsFrame
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 23 (F23.01–F23.04) and Flow 24 (F24.02–F24.04) on the 412 × 915 canvas: the tabs, settings, sheets, and renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class CapabilityFramesTest {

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
    fun `F23 01 skills list each skill with what it does`() {
        compose.setContent { CapabilityScene(CapabilityTab.Skills) }
        compose.onNodeWithText("Capabilities").assertIsDisplayed()
        compose.onNodeWithText("Search 42 skills").assertIsDisplayed()
        compose.onNodeWithText("restic-backups").assertIsDisplayed()
        compose.onNodeWithText("Read and draft email · needs sign-in").assertIsDisplayed()
        save("F23.01-skills")
    }

    @Test
    fun `F23 02 tools are grouped as toolsets with the approval note`() {
        compose.setContent { CapabilityScene(CapabilityTab.Tools) }
        compose.onNodeWithText("Toolsets").assertIsDisplayed()
        compose.onNodeWithText("Run shell commands on studio").assertIsDisplayed()
        compose.onNodeWithText("Changes apply to new turns. Risky commands still ask for approval.").assertIsDisplayed()
        save("F23.02-tools")
    }

    @Test
    fun `F23 03 MCP servers show their tool count or the token that expired`() {
        compose.setContent { CapabilityScene(CapabilityTab.Mcp) }
        compose.onNodeWithText("Servers").assertIsDisplayed()
        compose.onNodeWithText("14 tools · connected").assertIsDisplayed()
        compose.onNodeWithText("Can't connect · token expired").assertIsDisplayed()
        save("F23.03-mcp")
    }

    @Test
    fun `F23 04 memory separates what waits for review from what is saved`() {
        compose.setContent { CapabilityScene(CapabilityTab.Memory) }
        compose.onNodeWithText("Waiting for review · 2").assertIsDisplayed()
        compose.onNodeWithText("Prefers restic over borg for new backup jobs.").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onNodeWithText("studio runs Debian 13").assertIsDisplayed()
        save("F23.04-memory")
    }

    @Test
    fun `F24 02 settings group the chat, dictation, language and app choices`() {
        compose.setContent { SettingsFlowScene(SettingsFrame.Settings) }
        compose.onNodeWithText("Settings").assertIsDisplayed()
        // the server card left Settings: it duplicated Servers (V, 2026-11-25)
        compose.onNodeWithText("karga · Online · Hermes 0.14").assertDoesNotExist()
        compose.onNodeWithText("Approvals").assertIsDisplayed()
        compose.onNodeWithText("Clean up dictation").assertIsDisplayed()
        compose.onNodeWithText("Fix punctuation and filler words on studio").assertIsDisplayed()
        compose.onNodeWithText("About Karga").assertIsDisplayed()
        compose.onNodeWithText("1.0.0").assertIsDisplayed()
        save("F24.02-settings")
    }

    @Test
    fun `F24 03 approval mode lists Manual, Smart and Off with their rules`() {
        compose.setContent { SettingsFlowScene(SettingsFrame.Approvals) }
        compose.onNodeWithText("Approval mode").assertIsDisplayed()
        compose.onNodeWithText("Ask before actions that require approval").assertIsDisplayed()
        compose.onNodeWithText("Automatically assess actions and ask when needed").assertIsDisplayed()
        compose.onNodeWithText("Run without approval prompts").assertIsDisplayed()
        save("F24.03-approval-mode")
    }

    @Test
    fun `F24 04 the theme sheet offers System, Light and Dark`() {
        compose.setContent { SettingsFlowScene(SettingsFrame.Theme) }
        // "Theme" and "System" also label the settings row behind the sheet: two matches each
        compose.onAllNodesWithText("Theme").assertCountEquals(2)
        compose.onAllNodesWithText("System").assertCountEquals(2)
        compose.onNodeWithText("Light").assertIsDisplayed()
        compose.onNodeWithText("Dark").assertIsDisplayed()
        save("F24.04-theme")
    }

    @Test
    fun `choosing an approval mode sends its own answer`() {
        var mode = -1
        compose.setContent { KargaApprovalModeSheet(selected = 0, onRequestSelect = { mode = it }, onClose = {}) }
        compose.onNodeWithText("Off").performClick()
        assertEquals(2, mode)
    }
}

/** Flow 24 settings at 360 × 740 dp: the server card and the first group stay on screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class CapabilityFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp settings keeps Approvals on screen`() {
        compose.setContent { SettingsFlowScene(SettingsFrame.Settings) }
        compose.onNodeWithText("Approvals").assertIsDisplayed()
    }
}
