package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaSecretCopy
import com.karga.android.ui.karga.chat.KargaSecretSheet
import com.karga.android.ui.karga.chat.KargaToast
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** The three Flow 13 frames: the secret request, the saved result, and the sudo password request. */
internal enum class SecretFrame { Secret, Saved, Sudo }

internal const val SECRET_PROMPT = "What's the weather in Lisbon tomorrow?"
internal const val SECRET_NAME = "OPENWEATHER_API_KEY"
internal const val SECRET_SUBTITLE = "OPENWEATHER_API_KEY · weather skill"
internal const val SUDO_PROMPT = "Restart nginx, the site is down."
internal const val SUDO_COMMAND = "sudo systemctl restart nginx"
internal const val FORECAST_TOOL = "Fetched forecast"
internal const val FORECAST_TARGET = "weather · Lisbon"
internal const val FORECAST_REPLY = "Tomorrow in Lisbon: 14–19 °C, light rain until about 11:00, then clearing. " +
    "Wind 20 km/h from the north-east."

/** Synthetic value for the debug frames only; the sheet masks it, so the frames show 16 bullets. */
internal const val SECRET_SAMPLE_VALUE = "0123456789abcdef"

/** One Flow 13 chat frame (F13.01–F13.03). Sheets are drawn over a scrim; callbacks default to no-ops. */
@Composable
internal fun SecretFlowScene(frame: SecretFrame, revealed: Boolean = false) {
    val busy = frame != SecretFrame.Saved
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onOptions = {})
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (frame) {
                    SecretFrame.Secret -> {
                        KargaUserMessage(text = SECRET_PROMPT)
                        KargaToolRow(icon = R.drawable.karga_chat_key, title = KargaSecretCopy.WAITING_SECRET, target = SECRET_NAME, status = KargaToolStatus.Waiting)
                    }
                    SecretFrame.Saved -> {
                        KargaUserMessage(text = SECRET_PROMPT)
                        KargaToolRow(icon = R.drawable.karga_chat_key, title = KargaSecretCopy.SAVED_SECRET, target = SECRET_NAME, status = KargaToolStatus.Done)
                        KargaToolRow(icon = R.drawable.karga_chat_globe, title = FORECAST_TOOL, target = FORECAST_TARGET, status = KargaToolStatus.Done)
                        KargaAssistantMessage(paragraphs = listOf(FORECAST_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                    }
                    SecretFrame.Sudo -> {
                        KargaUserMessage(text = SUDO_PROMPT)
                        KargaToolRow(icon = R.drawable.karga_chat_lock, title = KargaSecretCopy.WAITING_PASSWORD, target = SUDO_COMMAND, status = KargaToolStatus.Waiting)
                    }
                }
            }
            if (frame == SecretFrame.Saved) {
                KargaToast(message = KargaSecretCopy.savedToast("studio"), modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            KargaComposer(
                value = "",
                onValueChange = {},
                dictationOn = true,
                onSend = {},
                onDictate = {},
                onAttach = {},
                busy = busy,
                onStop = {},
            )
        }
        if (frame != SecretFrame.Saved) {
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                if (frame == SecretFrame.Secret) {
                    KargaSecretSheet(
                        title = KargaSecretCopy.SECRET_TITLE,
                        subtitle = SECRET_SUBTITLE,
                        label = KargaSecretCopy.VALUE,
                        value = SECRET_SAMPLE_VALUE,
                        revealed = revealed,
                        helper = KargaSecretCopy.secretHelper("studio"),
                        primaryLabel = KargaSecretCopy.SAVE,
                        onValueChange = {},
                        onToggleReveal = {},
                        onPrimary = {},
                        onSkip = {},
                        onClose = {},
                        onRemask = {},
                    )
                } else {
                    KargaSecretSheet(
                        title = KargaSecretCopy.PASSWORD_TITLE,
                        subtitle = KargaSecretCopy.PASSWORD_SUBTITLE,
                        label = KargaSecretCopy.PASSWORD,
                        value = SECRET_SAMPLE_VALUE,
                        revealed = revealed,
                        helper = KargaSecretCopy.passwordHelper("studio"),
                        primaryLabel = KargaSecretCopy.SEND,
                        onValueChange = {},
                        onToggleReveal = {},
                        onPrimary = {},
                        onSkip = {},
                        onClose = {},
                        onRemask = {},
                        command = SUDO_COMMAND,
                        onCopyCommand = {},
                    )
                }
            }
        }
    }
}
