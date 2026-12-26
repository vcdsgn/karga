package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * A sheet opened from the top bar puts the keyboard away. Found on the S9: the model sheet opened behind the keys
 * while the composer held focus, and only its handle showed above them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ModelSheetKeyboardTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
        KargaTokenColors.select(light = false)
    }

    private object Port : TypedChatPort {
        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
    }

    @Test
    fun `opening the model sheet takes the focus off the composer`() {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, Port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }

        val composer = compose.onAllNodes(hasSetTextAction()).onFirst()
        composer.performClick()
        composer.assertIsFocused()

        compose.onNodeWithText(topBarModelLabel(null, null)).performClick()

        composer.assertIsNotFocused()
    }
}
