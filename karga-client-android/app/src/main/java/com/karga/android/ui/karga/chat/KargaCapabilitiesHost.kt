package com.karga.android.ui.karga.chat

import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.karga.android.ui.chat.McpServerRow
import com.karga.android.ui.chat.MemoryStatus
import com.karga.android.ui.chat.SkillGroup
import com.karga.android.ui.chat.ToolsetSummary
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.kit.KargaPage

/**
 * Capabilities (F23): Skills, tools, MCP and memory, read from the server whenever the page opens. The drawer opens
 * it and resets the tab; the route owns the tab so that the drawer can. Always composed by [KargaChatRoute].
 *
 * Like the automations list, the tabs are read whenever the page is composed open: a recreated activity (a theme
 * change at sunset) shows the server's skills as well, not empty tabs until the page is closed and opened again.
 */
@Composable
internal fun KargaCapabilitiesHost(
    chat: TypedChatController,
    /** Flow 23: the page is open over the chat. */
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    tab: Int,
    onTab: (Int) -> Unit,
    /** The server's Hermes profile: its toolsets are the ones listed. */
    profile: String = com.karga.android.net.ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // the page's own word (a refused switch): the chat's toast would sit under this page
    var toast by remember { mutableStateOf<String?>(null) }
    // capabilities (F23): the Skills tab reads the server's skills when it opens
    var skillGroups by remember { mutableStateOf<List<SkillGroup>>(emptyList()) }
    var toolsets by remember { mutableStateOf<List<ToolsetSummary>>(emptyList()) }
    var mcpServers by remember { mutableStateOf<List<McpServerRow>>(emptyList()) }
    var memory by remember { mutableStateOf<MemoryStatus?>(null) }
    // the four reads run side by side (they used to wait on each other), each tab on placeholders until its own answers
    var loadingTabs by remember { mutableStateOf(setOf(0, 1, 2, 3)) }
    LaunchedEffect(open) {
        if (open) {
            loadingTabs = setOf(0, 1, 2, 3)
            kotlinx.coroutines.coroutineScope {
                launch { skillGroups = chat.skills() ?: emptyList(); loadingTabs = loadingTabs - 0 }
                launch { toolsets = chat.toolsets(profile) ?: emptyList(); loadingTabs = loadingTabs - 1 }
                launch { mcpServers = chat.mcpServers() ?: emptyList(); loadingTabs = loadingTabs - 2 }
                launch { memory = chat.memory(); loadingTabs = loadingTabs - 3 }
            }
        }
    }
    KargaPage(visible = open) {
        BackHandler(onBack = { onOpen(false) })
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
        KargaCapabilitiesScreen(
            groups = skillGroups,
            toolsets = toolsets,
            mcpServers = mcpServers,
            memory = memory,
            tab = tab,
            onTab = onTab,
            onBack = { onOpen(false) },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            loadingTabs = loadingTabs,
            // on at once, back if Hermes refuses: the switch never claims a state the server does not have
            onToolset = { set ->
                val want = !set.enabled
                toolsets = toolsets.map { if (it.name == set.name) it.copy(enabled = want) else it }
                scope.launch {
                    if (chat.setToolsetEnabled(set.name, want) != true) {
                        toolsets = toolsets.map { if (it.name == set.name) it.copy(enabled = set.enabled) else it }
                        toast = KargaCapabilityCopy.toolsetFailed(set.label, want)
                    } else {
                        // read back what Hermes now has, so the list never shows a state the server does not
                        chat.toolsets(profile)?.let { toolsets = it }
                    }
                }
            },
        )
            toast?.let { message ->
                KargaToast(
                    message = message,
                    modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter).windowInsetsPadding(WindowInsets.systemBars).padding(16.dp),
                )
                LaunchedEffect(message) {
                    kotlinx.coroutines.delay(4_000)
                    toast = null
                }
            }
        }
    }
}

internal object KargaCapabilityCopy {
    /** Over the Tools list: what its switches change (V, 2026-11-26: "hermes-telegram looks off but I use it"). */
    const val TOOLS_SCOPE = "Tools for chats from this app and the terminal. Telegram and other platforms keep their own."
    fun toolsetFailed(name: String, on: Boolean): String =
        "Hermes did not turn $name ${if (on) "on" else "off"}. Try again."
}
