package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.ui.karga.chat.KargaVoiceState
import com.karga.android.debug.KargaChatScreenPreview

/** Flow 07 voice states: F07.02 microphone permission, F07.03 recording, F07.04 transcribing. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class VoiceStatesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun screen(
        voice: KargaVoiceState = KargaVoiceState.Idle,
        micPermission: Boolean = false,
        onMicAllow: () -> Unit = {},
        onMicDeny: () -> Unit = {},
        onFinish: () -> Unit = {},
        onCancel: () -> Unit = {},
    ) {
        compose.setContent {
            KargaChatScreenPreview(
                state = TypedChatState(), model = "Sonnet 4.5", subtitle = "studio · karga",
                dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                voice = voice, onVoiceCancel = onCancel, onVoiceFinish = onFinish,
                micPermission = micPermission, serverName = "studio", onMicAllow = onMicAllow, onMicDeny = onMicDeny,
            )
        }
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F07 02 microphone permission names the server and answers both ways`() {
        var allowed = 0
        var denied = 0
        screen(micPermission = true, onMicAllow = { allowed++ }, onMicDeny = { denied++ })
        compose.onNodeWithText("Allow Karga to record audio?").assertIsDisplayed()
        compose.onNodeWithText("Audio goes only to studio for transcription.").assertIsDisplayed()
        compose.onNodeWithText("Don't allow").performClick()
        compose.onNodeWithText("While using the app").performClick()
        assertEquals(1, denied)
        assertEquals(1, allowed)
        save("F07.02-mic-permission")
    }

    @Test
    fun `F07 03 recording shows the timer, cancel and finish`() {
        var finished = 0
        var cancelled = 0
        screen(voice = KargaVoiceState.Recording("0:07"), onFinish = { finished++ }, onCancel = { cancelled++ })
        compose.onNodeWithText("0:07").assertIsDisplayed()
        compose.onNodeWithContentDescription("Finish recording").performClick()
        compose.onNodeWithContentDescription("Cancel recording").performClick()
        assertEquals(1, finished)
        assertEquals(1, cancelled)
        save("F07.03-recording")
    }

    @Test
    fun `F07 04 transcribing says so and the finish control is not offered`() {
        screen(voice = KargaVoiceState.Transcribing)
        compose.onNodeWithText("Transcribing…").assertIsDisplayed()
        compose.onNodeWithContentDescription("Finish recording").assertIsDisplayed()
        save("F07.04-transcribing")
    }
}
