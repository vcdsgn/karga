package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.karga.android.debug.FORECAST_REPLY
import com.karga.android.debug.FORECAST_TARGET
import com.karga.android.debug.FORECAST_TOOL
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.SECRET_NAME
import com.karga.android.debug.SECRET_SUBTITLE
import com.karga.android.debug.SUDO_COMMAND
import com.karga.android.debug.SecretFlowScene
import com.karga.android.debug.SecretFrame
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 13 (F13.01–F13.03) on the 412 × 915 canvas: the frames, the sheet's callbacks, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class SecretFramesTest {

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
    fun `F13 01 the secret request names the key, masks the value and offers save or skip`() {
        compose.setContent { SecretFlowScene(SecretFrame.Secret) }
        compose.onNodeWithText("Hermes needs a secret").assertIsDisplayed()
        compose.onNodeWithText(SECRET_SUBTITLE).assertIsDisplayed()
        compose.onNodeWithText("Value").assertIsDisplayed()
        compose.onNodeWithText("Saved by Hermes on studio. Not stored on this phone.").assertIsDisplayed()
        compose.onNodeWithText("Waiting for a secret").assertIsDisplayed()
        compose.onNodeWithText("Save secret").assertIsDisplayed()
        compose.onNodeWithText("Skip").assertIsDisplayed()
        save("F13.01-secret")
    }

    @Test
    fun `F13 02 the saved secret and the forecast it unlocked show as done`() {
        compose.setContent { SecretFlowScene(SecretFrame.Saved) }
        compose.onNodeWithText("Saved secret").assertIsDisplayed()
        compose.onNodeWithText(FORECAST_TOOL).assertIsDisplayed()
        compose.onNodeWithText(FORECAST_TARGET).assertIsDisplayed()
        compose.onNodeWithText(FORECAST_REPLY).assertIsDisplayed()
        compose.onNodeWithText("Saved on studio. Not stored on this phone.").assertIsDisplayed()
        compose.onAllNodesWithText("Save secret").assertCountEquals(0)
        save("F13.02-saved")
    }

    @Test
    fun `F13 03 the sudo password shows the command it will run, and no value is stored`() {
        compose.setContent { SecretFlowScene(SecretFrame.Sudo) }
        compose.onNodeWithText("Administrator password").assertIsDisplayed()
        compose.onNodeWithText("Needed to run the command below").assertIsDisplayed()
        compose.onNodeWithText("Password").assertIsDisplayed()
        compose.onNodeWithText("Sent to Hermes on studio for this session only. Review the command first.").assertIsDisplayed()
        compose.onNodeWithText("Send password").assertIsDisplayed()
        compose.onNodeWithText("Skip").assertIsDisplayed()
        compose.onNodeWithText("Waiting for a password").assertIsDisplayed()
        // the command appears in the command block and in the tool row
        compose.onAllNodesWithText(SUDO_COMMAND).assertCountEquals(2)
        save("F13.03-sudo")
    }

    @Test
    fun `typing fills the value, Save and Skip send their own answer, and the eye reveals`() {
        val value = mutableStateOf("")
        var saved = 0
        var skipped = 0
        var toggled = 0
        compose.setContent {
            KargaSecretSheet(
                title = KargaSecretCopy.SECRET_TITLE,
                subtitle = SECRET_SUBTITLE,
                label = KargaSecretCopy.VALUE,
                value = value.value,
                revealed = false,
                helper = KargaSecretCopy.secretHelper("studio"),
                primaryLabel = KargaSecretCopy.SAVE,
                onValueChange = { value.value = it },
                onToggleReveal = { toggled++ },
                onPrimary = { saved++ },
                onSkip = { skipped++ },
                onClose = {},
                onRemask = {},
            )
        }
        compose.onNodeWithTag(SECRET_FIELD_TAG).performTextInput("sk-test-0001")
        assertEquals("sk-test-0001", value.value)
        compose.onNodeWithContentDescription(KargaSecretCopy.SHOW_VALUE).performClick()
        compose.onNodeWithText("Save secret").performClick()
        compose.onNodeWithText("Skip").performClick()
        assertEquals(listOf(1, 1, 1), listOf(toggled, saved, skipped))
    }
}

/** Flow 13 secret sheet at 360 × 740 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class SecretFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the secret sheet keeps Save, Skip and the value field on screen`() {
        compose.setContent { SecretFlowScene(SecretFrame.Secret) }
        compose.onNodeWithText("Save secret").assertIsDisplayed()
        compose.onNodeWithText("Skip").assertIsDisplayed()
        compose.onNodeWithTag(SECRET_FIELD_TAG).assertIsDisplayed()
    }
}
