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
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachSheet
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaAttachmentStrip
import com.karga.android.ui.karga.chat.KargaChatEmpty
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaSentAttachment
import com.karga.android.ui.karga.chat.KargaSuggestion
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** The six Flow 19 frames: home, the attach menu, uploading, ready, sent, and a refused file. */
internal enum class AttachFrame { Home, Sheet, Uploading, Ready, Sent, Failed }

internal val ATTACH_SUGGESTIONS = listOf(
    KargaSuggestion("Check my server", "disk, services, backups"),
    KargaSuggestion("Summarize my inbox", "since yesterday"),
    KargaSuggestion("Continue the NAS plan", "from Tuesday"),
    KargaSuggestion("What runs tonight?", "scheduled automations"),
)
internal val RACK_PHOTO = KargaAttachment("rack.jpg", "2.4 MB", KargaAttachKind.Image, KargaAttachState.Uploading(62))
internal val RACK_READY = RACK_PHOTO.copy(state = KargaAttachState.Ready)
internal val CONTRACT_FILE = KargaAttachment("lease-2026.pdf", "48 MB", KargaAttachKind.File, KargaAttachState.Failed("Too large · 48 MB of 25 MB"))
internal const val RACK_QUESTION = "What's wrong with this rack?"
internal const val CONTRACT_QUESTION = "Summarize this contract"
internal const val RACK_REPLY = "The top switch's uplink cable is unplugged at port 24 (the amber LED is off), and the UPS display " +
    "shows battery fault. Start with the cable."

/** One Flow 19 chat frame. The composer strip shows the attachment; the sent frame shows it in the turn. */
@Composable
internal fun AttachFlowScene(frame: AttachFrame) {
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            if (frame == AttachFrame.Sent) {
                Column(
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    KargaSentAttachment(attachment = RACK_READY)
                    KargaUserMessage(text = RACK_QUESTION)
                    KargaAssistantMessage(paragraphs = listOf(RACK_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                }
                KargaComposer(value = "", onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {})
            } else {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    KargaChatEmpty(greeting = "Good evening")
                }
                val draft: KargaAttachment? = when (frame) {
                    AttachFrame.Uploading -> RACK_PHOTO
                    AttachFrame.Ready -> RACK_READY
                    AttachFrame.Failed -> CONTRACT_FILE
                    else -> null
                }
                KargaComposer(
                    value = when (frame) {
                        AttachFrame.Uploading -> RACK_QUESTION
                        AttachFrame.Ready -> RACK_QUESTION
                        AttachFrame.Failed -> CONTRACT_QUESTION
                        else -> ""
                    },
                    onValueChange = {},
                    dictationOn = true,
                    onSend = {},
                    onDictate = {},
                    onAttach = {},
                    attachment = draft,
                )
            }
        }
        if (frame == AttachFrame.Sheet) {
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaAttachSheet(onCamera = {}, onPhotos = {}, onFiles = {}, onClose = {})
            }
        }
    }
}
