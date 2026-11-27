package com.karga.android.ui.karga.chat

import com.karga.android.theme.KargaTokenType
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.McpServerRow
import com.karga.android.ui.chat.MemoryStatus
import com.karga.android.ui.chat.SkillGroup
import com.karga.android.ui.chat.ToolsetSummary
import com.karga.android.ui.karga.kit.KargaTopBar

/** The Capabilities tabs (Figma F23). */
internal val CAPABILITY_TABS = listOf("Skills", "Tools", "MCP", "Memory")

/**
 * The skills by category, for the Skills tab (Figma F23): categories in name order, each with its skill names in name
 * order. A category with no skills is left out. Pure, so the order is tested without a server.
 */
internal fun skillGroupsOf(categories: Map<String, List<String>>): List<SkillGroup> =
    categories.entries
        .filter { it.value.isNotEmpty() }
        .sortedBy { it.key.lowercase() }
        .map { entry -> SkillGroup(category = entry.key, names = entry.value.sortedBy { it.lowercase() }) }

/** The detail line for a toolset: how many tools it has. */
/** Hermes' description, without its "Plugin toolset: <name>" echo of the row's own name. */
internal fun toolsetDescription(set: ToolsetSummary): String =
    if (set.description.trim().equals("Plugin toolset: ${set.name}", ignoreCase = true)) "Plugin" else set.description.trim()

internal fun toolsetDetail(toolCount: Int): String = if (toolCount == 1) "1 tool" else "$toolCount tools"

/** The state line for an MCP server, from its runtime state. Copy is a decision to confirm. */
internal fun mcpStatusLine(connected: Boolean, needsAuth: Boolean, disabled: Boolean): String = when {
    disabled -> "Disabled"
    needsAuth -> "Needs sign-in"
    connected -> "Connected"
    else -> "Not connected"
}

/**
 * Capabilities (Figma F23): Skills, Tools, MCP and Memory, all read only. The server gives skill names only, and no
 * enable or disable call for skills, so there are no switches; toolset and MCP switches would write configuration, which
 * needs a decision first. Memory shows whichever provider Hermes has active (the built-in memory when none is set),
 * and every provider the server lists.
 */
@Composable
internal fun KargaCapabilitiesScreen(
    groups: List<SkillGroup>,
    toolsets: List<ToolsetSummary>,
    mcpServers: List<McpServerRow>,
    memory: MemoryStatus?,
    tab: Int,
    onTab: (Int) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** Which tabs are still being read (by tab index): their list waits on placeholder rows. */
    loadingTabs: Set<Int> = emptySet(),
    /** A toolset's switch: on or off for new chats. Null: the switches only report. */
    onToolset: ((ToolsetSummary) -> Unit)? = null,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaChatsCopy.CAPABILITIES, onBack = onBack)
        KargaSegmentedControl(options = CAPABILITY_TABS, selected = tab, onSelect = onTab, modifier = Modifier.padding(horizontal = 16.dp))
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            // the list starts clear of the tabs (V, 2026-11-26: the first card touched them)
            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
            if (tab in loadingTabs) {
                KargaSettingsGroup(label = null) {
                    com.karga.android.ui.karga.kit.KargaSkeletonList(count = 6, rowHeight = 56.dp, subtitle = tab != 0, leading = true, modifier = Modifier.padding(horizontal = 12.dp))
                }
            } else when (tab) {
                0 -> groups.forEach { group ->
                    KargaSettingsGroup(label = group.category) {
                        group.names.forEach { name ->
                            // the row glyph is a decision to confirm (requests section 30): the generic bulb
                            KargaSettingsRow(icon = R.drawable.karga_chat_bulb, label = name, end = KargaSettingEnd.None, onClick = {})
                        }
                    }
                }
                1 -> {
                    // what the switches change, said once: Telegram and the other platforms keep their own lists
                    BasicText(
                        KargaCapabilityCopy.TOOLS_SCOPE,
                        style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                        modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp),
                    )
                    KargaSettingsGroup(label = null) {
                    toolsets.forEach { set ->
                        KargaSettingsRow(
                            icon = R.drawable.karga_chat_wand,
                            label = set.label,
                            detail = listOf(toolsetDescription(set), toolsetDetail(set.toolCount)).filter { it.isNotBlank() }.joinToString(" \u00b7 "),
                            detailMaxLines = 2,
                            // a real switch: the row turns the toolset on or off for new chats
                            end = if (onToolset != null) KargaSettingEnd.Toggle(set.enabled) else KargaSettingEnd.Value(if (set.enabled) KargaRouteCopy.ON else KargaRouteCopy.OFF),
                            onClick = onToolset?.let { toggle -> { toggle(set) } },
                        )
                    }
                    }
                }
                2 -> KargaSettingsGroup(label = null) {
                    mcpServers.forEach { server ->
                        KargaSettingsRow(
                            icon = R.drawable.karga_chat_globe,
                            label = server.name,
                            detail = mcpStatusLine(server.connected, server.needsAuth, server.disabled),
                            end = KargaSettingEnd.Value(server.transport),
                            onClick = {},
                        )
                    }
                }
                else -> if (memory != null) {
                    val active = memory.providers.firstOrNull { it.name == memory.active }
                    KargaSettingsGroup(label = "Active") {
                        KargaSettingsRow(
                            icon = R.drawable.karga_chat_bulb,
                            label = if (memory.active.isBlank()) "Built-in memory" else memoryProviderTitle(memory.active),
                            detail = active?.description?.ifBlank { null },
                            end = active?.let { KargaSettingEnd.Value(memoryStatusLabel(it.status)) } ?: KargaSettingEnd.None,
                            onClick = {},
                        )
                    }
                    KargaSettingsGroup(label = "Built-in memory") {
                        memory.builtinFiles.forEach { (key, bytes) ->
                            KargaSettingsRow(
                                icon = R.drawable.karga_chat_bulb,
                                label = builtinFileLabel(key),
                                end = KargaSettingEnd.Value(attachmentSizeLabel(bytes)),
                                onClick = {},
                            )
                        }
                    }
                    KargaSettingsGroup(label = "Providers") {
                        memory.providers.forEach { provider ->
                            KargaSettingsRow(
                                icon = R.drawable.karga_chat_bulb,
                                label = memoryProviderTitle(provider.name),
                                detail = provider.description.ifBlank { null },
                                end = KargaSettingEnd.Value(memoryStatusLabel(provider.status)),
                                onClick = {},
                            )
                        }
                    }
                }
            }
        }
    }
}
