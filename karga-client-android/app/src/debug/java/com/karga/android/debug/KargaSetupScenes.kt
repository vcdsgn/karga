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
import com.karga.android.ui.karga.chat.KargaDeviceRow
import com.karga.android.ui.karga.chat.KargaDictationSetup
import com.karga.android.ui.karga.chat.KargaNoticeBanner
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.chat.KargaQueuedMessage
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaServerDetail
import com.karga.android.ui.karga.chat.KargaServerRow
import com.karga.android.ui.karga.chat.KargaServersScreen
import com.karga.android.ui.karga.chat.KargaThinkingDots
import com.karga.android.ui.karga.chat.KargaToast
import com.karga.android.ui.karga.chat.KargaUnpairDialog
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** The twelve Flow 25–27 frames: dictation off, how to, ready, mic appears; the connection states; servers and devices. */
internal enum class SetupFrame {
    DictationOff, HowTo, DictationReady, MicAppears,
    Reconnecting, Offline, HermesDown, BackOnline,
    Servers, ServerDetail, Unpair, SwitchServer,
}

internal const val SETUP_WHY = "Why did the nightly backup fail?"
internal const val SETUP_REPLY = "The backup stopped at 03:12: the disk was full. /var/backups is at 98% (38 GB free of 1.8 TB). " +
    "Snapshots older than 30 days take 41 GB. Want me to prune them?"
internal const val SETUP_QUEUED = "Yes, prune them."
internal val SERVER_ROWS = listOf(
    KargaServerRow("studio", "karga · Online", current = true),
    KargaServerRow("nas", "default · Offline · last seen 2d", current = false),
)
internal val SERVER_FACTS = listOf(
    "Address" to "studio · 100.64.0.20",
    "Hermes" to "0.14 · profile karga",
    "Dictation" to "Ready · refine on",
    "Paired" to "12 May · Galaxy Z Fold",
)
internal val SERVER_DEVICES = listOf(
    KargaDeviceRow("Galaxy Z Fold", "This phone · active now"),
    KargaDeviceRow("Pixel 8", "Last seen 3 weeks ago"),
)

/** One Flow 25–27 frame. Chat frames show the connection in the top bar; the rest are screens and sheets. */
@Composable
internal fun SetupFlowScene(frame: SetupFrame) {
    when (frame) {
        SetupFrame.DictationOff, SetupFrame.DictationReady -> Box(Modifier.fillMaxSize()) {
            SettingsFlowScene(SettingsFrame.Settings, dictationOff = frame == SetupFrame.DictationOff)
            if (frame == SetupFrame.DictationReady) {
                KargaToast(message = "Dictation is ready on studio", modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 40.dp).align(Alignment.BottomCenter))
            }
        }
        SetupFrame.HowTo -> KargaDictationSetup(server = "studio", onBack = {}, onCopy = {}, onCheckAgain = {})
        SetupFrame.MicAppears -> AttachFlowScene(AttachFrame.Home)
        SetupFrame.Reconnecting -> ChatConnection(subtitle = "studio · reconnecting…", banner = "Reconnecting to studio…", action = null)
        SetupFrame.Offline -> ChatConnection(subtitle = "studio · offline", banner = "Can't reach studio. Check Tailscale on this phone.", action = "Retry", queued = true)
        SetupFrame.HermesDown -> Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
            ChatTurns(subtitle = "studio · Hermes not running", backTurn = false)
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaNoticeSheet(
                    icon = R.drawable.karga_chat_alert,
                    iconCircle = KargaTokenColors.bgWarningSoft,
                    title = "Hermes isn't running on studio",
                    body = "The phone reaches studio, but the Hermes dashboard isn't answering. Start it on the server, then retry.",
                    primaryLabel = "Retry",
                    onPrimary = {},
                    secondaryLabel = "Copy diagnostics",
                    onSecondary = {},
                )
            }
        }
        SetupFrame.BackOnline -> Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
            Column(Modifier.fillMaxSize()) {
                KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
                Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    KargaUserMessage(text = SETUP_WHY)
                    KargaAssistantMessage(paragraphs = listOf(SETUP_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                    KargaUserMessage(text = SETUP_QUEUED)
                    KargaThinkingDots()
                }
                KargaToast(message = "Back online · 1 message sent", modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                KargaComposer(value = "", onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {}, busy = true, onStop = {})
            }
        }
        SetupFrame.Servers -> KargaServersScreen(servers = SERVER_ROWS, onBack = {}, onOpen = {}, onPair = {})
        SetupFrame.ServerDetail -> KargaServerDetail(name = "studio", state = "Online", facts = SERVER_FACTS, devices = SERVER_DEVICES, onBack = {}, onUnpair = {})
        SetupFrame.Unpair -> Box(Modifier.fillMaxSize()) {
            KargaServerDetail(name = "studio", state = "Online", facts = SERVER_FACTS, devices = SERVER_DEVICES, onBack = {}, onUnpair = {})
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                KargaUnpairDialog(server = "studio", onConfirm = {}, onCancel = {})
            }
        }
        SetupFrame.SwitchServer -> ChatsFlowScene(ChatsFrame.Drawer)
    }
}

/** A chat whose connection is not healthy: the top bar says so, a banner explains, and an optional queued message waits. */
@Composable
private fun ChatConnection(subtitle: String, banner: String, action: String?, queued: Boolean = false) {
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = subtitle, onMenu = {}, onModel = {}, onNewChat = {})
            Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                KargaUserMessage(text = SETUP_WHY)
                KargaReasoningRow(summary = "Thought for 6s", detail = "", expanded = false, onToggle = {})
                KargaAssistantMessage(paragraphs = listOf(SETUP_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
            }
            KargaNoticeBanner(text = banner, action = action, onAction = {}, modifier = Modifier.padding(horizontal = 16.dp))
            if (queued) {
                KargaQueuedMessage(text = SETUP_QUEUED, onSteerNow = {}, onRemove = {}, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            KargaComposer(value = "", onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {})
        }
    }
}

/** The two-turn chat under the Hermes-down sheet. */
@Composable
private fun ChatTurns(subtitle: String, backTurn: Boolean) {
    Column(Modifier.fillMaxSize()) {
        KargaChatTopBar(model = "Sonnet 4.5", subtitle = subtitle, onMenu = {}, onModel = {}, onNewChat = {})
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            KargaUserMessage(text = SETUP_WHY)
            KargaAssistantMessage(paragraphs = listOf(SETUP_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
        }
        KargaComposer(value = "", onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {})
    }
}
