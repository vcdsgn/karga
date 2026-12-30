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
    var failedTabs by remember { mutableStateOf(setOf<Int>()) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(open, attempt) {
        if (open) {
            loadingTabs = setOf(0, 1, 2, 3)
            failedTabs = emptySet()
            // an answer that did not come is said as that, never as an empty list
            fun read(tab: Int, answered: Boolean) {
                if (!answered) failedTabs = failedTabs + tab
                loadingTabs = loadingTabs - tab
            }
            kotlinx.coroutines.coroutineScope {
                launch { val it = chat.skills(); skillGroups = it.orEmpty(); read(0, it != null) }
                launch { val it = chat.toolsets(profile); toolsets = it.orEmpty(); read(1, it != null) }
                launch { val it = chat.mcpServers(); mcpServers = it.orEmpty(); read(2, it != null) }
                launch { memory = chat.memory(); read(3, memory != null) }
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
            failedTabs = failedTabs,
            onRetry = { attempt++ },
            onSkill = { name, on ->
                skillGroups = skillGroups.switched(name, on)
                scope.launch {
                    val done = chat.setSkillEnabled(name, on)
                    if (done != true) {
                        skillGroups = skillGroups.switched(name, !on)
                        toast = KargaCapabilityCopy.switchFailed(name, on, done)
                    }
                }
            },
            // the routes came to karga-core together: one that tells a skill's state switches an MCP server too
            onMcpServer = if (skillGroups.none { it.known.isNotEmpty() }) null else ({ name, on ->
                fun List<McpServerRow>.set(on: Boolean) = map { if (it.name == name) it.copy(disabled = !on) else it }
                mcpServers = mcpServers.set(on)
                scope.launch {
                    val done = chat.setMcpServerEnabled(name, on)
                    if (done != true) {
                        mcpServers = mcpServers.set(!on)
                        toast = KargaCapabilityCopy.switchFailed(name, on, done)
                    }
                }
            }),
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

/** The groups with one skill's switch turned. */
internal fun List<SkillGroup>.switched(name: String, on: Boolean): List<SkillGroup> =
    map { group -> group.known[name]?.let { group.copy(known = group.known + (name to it.copy(enabled = on))) } ?: group }

internal object KargaCapabilityCopy {
    /** Over the Tools list: what its switches change (V, 2026-11-26: "hermes-telegram looks off but I use it"). */
    const val TOOLS_SCOPE = "For chats from this app and the terminal. Telegram and other channels keep their own."
    const val NEW_CHATS = "Changes count for new chats."
    fun switchFailed(name: String, on: Boolean, answered: Boolean?): String =
        if (answered == null) "No word back from Hermes. Open this page again to see how $name stands." else toolsetFailed(name, on)
    const val NO_SKILLS = "No skills yet"
    const val NO_SKILLS_BODY = "Skills are how-tos your bot writes or you install. They show up here."
    const val NO_MCP = "No MCP servers"
    const val NO_MCP_BODY = "Add one to Hermes on your server, and it shows up here."
    fun failed(tab: Int): String = "Couldn’t load " + listOf("the skills", "the tools", "the MCP servers", "the memory")[tab]
    fun toolsetFailed(name: String, on: Boolean): String =
        "Hermes didn’t turn $name ${if (on) "on" else "off"}. Try again."
}
