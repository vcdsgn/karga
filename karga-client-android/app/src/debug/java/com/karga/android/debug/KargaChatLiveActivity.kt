package com.karga.android.debug

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.karga.android.ClientRuntime
import com.karga.android.KargaApplication
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.karga.chat.KargaLiveChat
import kotlinx.coroutines.launch

/**
 * DEBUG ONLY (todo #82): the Karga chat rendered from the live host, so dictation can be tried on the device. The
 * speech controller, the microphone and the speech settings are the app's own; the chat transport is not connected,
 * so a send shows as interrupted.
 */
class KargaChatLiveActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime: ClientRuntime = (application as KargaApplication).runtime
        // DEBUG ONLY: the test speech endpoint, given by intent extras and stored through the app's own config store
        val baseUrl = intent.getStringExtra("stt_base_url")
        val token = intent.getStringExtra("stt_token")
        if (baseUrl != null && token != null) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runtime.configStore.saveServerStt(baseUrl, token)
            }
        }
        setContent {
            KargaChatLiveScreen(runtime.karga)
        }
    }
}

@Composable
private fun KargaChatLiveScreen(live: KargaLiveChat) {
    val state by live.chat.state.collectAsState()
    val ui by live.host.ui.collectAsState()
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        live.host.microphonePermissionAnswered(granted)
    }
    KargaChatScreen(
        state = state,
        model = "Sonnet 4.5",
        subtitle = "karga · live dictation (debug)",
        suggestions = emptyList(),
        dictationOn = true,
        onDraftChange = live.chat::edit,
        onSend = live.chat::send,
        onNewChat = live.chat::newChat,
        onMenu = {},
        onModel = {},
        onSuggestion = {},
        onAttach = {},
        onDictate = live.host::micTapped,
        voice = ui.voice,
        micPermission = ui.micPermission,
        onMicAllow = { microphone.launch(Manifest.permission.RECORD_AUDIO) },
        onMicDeny = { live.host.microphonePermissionAnswered(false) },
        speech = ui.speech,
        onRetrySpeech = live.host::retrySpeech,
        dictationSheet = ui.sheet,
        onDictationRetry = live.host::retryTranscription,
        onDictationDiscard = live.host::discardTranscription,
        onNotNow = live.host::discardTranscription,
        onVoiceCancel = live.host::cancelRecording,
        onVoiceFinish = live.host::finishRecording,
        onUseOriginal = live.chat::useOriginal,
    )
}
