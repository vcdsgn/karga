package com.karga.android.debug

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.karga.android.ui.karga.chat.KargaChatActionsSheet
import com.karga.android.ui.karga.chat.KargaChatSearch
import com.karga.android.ui.karga.chat.KargaChatSearchResult
import com.karga.android.ui.karga.chat.KargaChatSection
import com.karga.android.ui.karga.chat.KargaDeleteChatDialog
import com.karga.android.ui.karga.chat.KargaDrawer
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.debug.KargaDrawerPreview
import com.karga.android.debug.KargaChatSearchPreview

/** The Flow 17 frames: the chat, the drawer over it, search, the chat actions, and the delete confirm. */
internal enum class ChatsFrame { Chat, Drawer, Search, Actions, Delete }

private fun chatSection(label: String, prefix: String, vararg titles: String) =
    KargaChatSection(label, titles.mapIndexed { index, title -> KargaChatSearchResult("$prefix-$index", title) })

internal const val CHAT_OPEN = "Nightly backup failure"
internal val CHAT_SECTIONS = listOf(
    chatSection("Today", "today", CHAT_OPEN, "Rotate the Grafana API key", "Summarize inbox from Friday"),
    chatSection("Previous 7 days", "week", "Plan the home lab rewire", "Draft reply to the landlord", "Why is Jellyfin buffering", "Compare two NAS options"),
)
internal const val SEARCH_QUERY = "backup"
internal val SEARCH_RESULTS = listOf("Nightly backup failure", "Backup retention policy", "Move backups to the NAS")
    .mapIndexed { index, title -> KargaChatSearchResult("chat-$index", title) }
internal const val ACTIONS_SUBTITLE = "Today · 14 messages"
internal const val CHATS_HOST = "studio"

/** One Flow 17 frame. The drawer, actions sheet and delete dialog sit over the chat or the search results. */
@Composable
internal fun ChatsFlowScene(frame: ChatsFrame) {
    when (frame) {
        ChatsFrame.Chat -> ModelFlowScene(ModelFrame.Chat)
        ChatsFrame.Drawer -> Box(Modifier.fillMaxSize()) {
            ModelFlowScene(ModelFrame.Chat)
            KargaScrim(onDismiss = null)
            KargaDrawerPreview(
                sections = CHAT_SECTIONS,
                openId = "today-0",
                tasksCount = 2,
                host = CHATS_HOST,
                onSearch = {},
                onNewChat = {},
                onTasks = {},
                onAutomations = {},
                onCapabilities = {},
                onChat = {},
                onSettings = {},
            )
        }
        ChatsFrame.Search -> KargaChatSearchPreview(query = SEARCH_QUERY, results = SEARCH_RESULTS, openId = "chat-0", onOpen = {}, onActions = {})
        ChatsFrame.Actions -> Box(Modifier.fillMaxSize()) {
            KargaChatSearchPreview(query = SEARCH_QUERY, results = SEARCH_RESULTS, onOpen = {}, onActions = {})
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaChatActionsSheet(
                    subtitle = ACTIONS_SUBTITLE,
                    onRename = {},
                    onPin = {},
                    onBranch = {},
                    onExport = {},
                    onDelete = {},
                    onClose = {},
                )
            }
        }
        ChatsFrame.Delete -> Box(Modifier.fillMaxSize()) {
            KargaChatSearchPreview(query = SEARCH_QUERY, results = SEARCH_RESULTS, onOpen = {}, onActions = {})
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                KargaDeleteChatDialog(title = CHAT_OPEN, server = "studio", onConfirm = {}, onCancel = {})
            }
        }
    }
}
