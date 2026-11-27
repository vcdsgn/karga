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
import com.karga.android.ui.karga.chat.KargaGuardDialog
import com.karga.android.ui.karga.chat.modelsNoticeFor
import com.karga.android.ui.karga.chat.KargaEffort
import com.karga.android.ui.karga.chat.KargaModel
import com.karga.android.ui.karga.chat.KargaModelCopy
import com.karga.android.ui.karga.chat.KargaModelSheet
import com.karga.android.ui.karga.chat.KargaProviderEntry
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaToast
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** The Flow 18 frames: the chat, the model sheet, the switched chat, and the default flow (F18.05–F18.07). */
internal enum class ModelFrame { Chat, Sheet, Switched, DefaultSheet, DefaultDialog, DefaultSaved, SheetReading }

internal const val MODEL_PROMPT = "Why did the nightly backup fail?"
internal const val MODEL_REPLY = "The backup stopped at 03:12: the disk was full. /var/backups is at 98% " +
    "(38 GB free of 1.8 TB). Snapshots older than 30 days take 41 GB. Want me to prune them?"
internal const val MODEL_HOST = "studio"
/** The profile the chat's sessions bind to, as F18.02's subtitle and F18.06's dialog name it. */
internal const val MODEL_PROFILE = "karga"
internal const val MODEL_LOG = "/var/log/backup/nightly.log"
internal const val MODEL_COMMAND = "df -h /var/backups"

internal val MODEL_LIST = listOf(
    KargaModel("Sonnet 4.5", "Anthropic · 200k context"),
    KargaModel("Opus 4.1", "Anthropic · slower, strongest"),
    KargaModel("GPT-5", "OpenRouter · 400k context"),
    KargaModel("Qwen3 Coder", "Local · llama.cpp on studio"),
)

/** What the sheet shows in one frame: the model this chat uses, the effort chosen, and the footer's state. */
private data class SheetState(val current: String, val effort: KargaEffort?)

/** The providers F18.02 lists, as the sheet opens on them: the one in use names the model this chat uses under it. */
internal fun modelSceneProviders(current: String): List<KargaProviderEntry> = listOf(
    KargaProviderEntry(slug = "anthropic", name = "Anthropic", count = 2, isCurrent = true, currentModel = current),
    KargaProviderEntry(slug = "openrouter", name = "OpenRouter", count = 2, isCurrent = false),
    KargaProviderEntry(slug = "local", name = "Local", count = 1, isCurrent = false),
)

/**
 * One Flow 18 chat frame. The model sheet sits over the chat. F18.02's sheet still matches the default for new chats;
 * F18.05's has moved to Opus 4.1 and High, so its footer offers to set the default; F18.06 asks first; F18.03 and
 * F18.07 show the chat under a toast. [ModelFrame.SheetReading] (not a frame, K56) is F18.02's sheet in the moment before
 * its reads are back: the list is still loading and the footer's place waits.
 */
@Composable
internal fun ModelFlowScene(frame: ModelFrame) {
    val switched = frame == ModelFrame.Switched || frame == ModelFrame.DefaultSheet || frame == ModelFrame.DefaultDialog ||
        frame == ModelFrame.DefaultSaved
    val current = if (switched) "Opus 4.1" else "Sonnet 4.5"
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = current, subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                KargaUserMessage(text = MODEL_PROMPT)
                KargaReasoningRow(summary = "Thought for 6s", detail = "", expanded = false, onToggle = {})
                if (!switched) {
                    KargaToolRow(icon = R.drawable.karga_chat_tool, title = "Read log", target = MODEL_LOG, status = KargaToolStatus.Done)
                    KargaToolRow(icon = R.drawable.karga_chat_terminal, title = "Ran command", target = MODEL_COMMAND, status = KargaToolStatus.Done)
                }
                KargaAssistantMessage(paragraphs = listOf(MODEL_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
            }
            when (frame) {
                ModelFrame.Switched -> KargaToast(message = KargaModelCopy.switchedToast("Opus 4.1"), modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                ModelFrame.DefaultSaved -> KargaToast(message = KargaModelCopy.DEFAULT_SAVED_TOAST, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                else -> Unit
            }
            KargaComposer(value = "", onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {})
        }
        val sheet = when (frame) {
            ModelFrame.Sheet -> SheetState("Sonnet 4.5", KargaEffort.Medium)
            ModelFrame.DefaultSheet, ModelFrame.DefaultDialog -> SheetState("Opus 4.1", KargaEffort.High)
            ModelFrame.SheetReading -> SheetState("Sonnet 4.5", null)
            else -> null
        }
        if (sheet != null) {
            val reading = frame == ModelFrame.SheetReading
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaModelSheet(
                    models = if (reading) emptyList() else MODEL_LIST,
                    selected = MODEL_LIST.first { it.name == sheet.current },
                    providers = if (reading) emptyList() else modelSceneProviders(sheet.current),
                    effort = sheet.effort,
                    showReasoning = true,
                    title = if (frame == ModelFrame.Sheet || reading) KargaModelCopy.TITLE else KargaModelCopy.DEFAULT_MODEL,
                    reasoningSwitch = frame == ModelFrame.Sheet || reading,
                    loading = reading,
                    onSelect = {},
                    onEffort = {},
                    onToggleReasoning = {},
                    onClose = {},
                    notice = if (reading) modelsNoticeFor(loading = true, failed = false, count = 0) else null,
                )
            }
        }
        if (frame == ModelFrame.DefaultDialog) {
            // K54: Hermes' guard over the default sheet, in Hermes' words
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                KargaGuardDialog(
                    message = "Opus 4.1 can cost many times more per reply. Switch anyway?",
                    onConfirm = {},
                    onCancel = {},
                )
            }
        }
    }
}
