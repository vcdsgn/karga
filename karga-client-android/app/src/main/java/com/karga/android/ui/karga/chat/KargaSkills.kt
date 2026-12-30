package com.karga.android.ui.karga.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.karga.android.ui.chat.SkillState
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

/** The groups from karga-core's list (`GET /v1/capabilities/skills`); a skill with no category goes under "Other". */
internal fun knownSkillGroups(body: String): List<SkillGroup>? {
    val rows = Json.parseToJsonElement(body).jsonObject["skills"]?.jsonArray ?: return null
    fun text(row: JsonObject, key: String) = row[key]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
    val byCategory = rows.map { it.jsonObject }.filter { text(it, "name").isNotEmpty() }.groupBy { text(it, "category").ifEmpty { "Other" } }
    return skillGroupsOf(byCategory.mapValues { (_, skills) -> skills.map { text(it, "name") } }).map { group ->
        group.copy(known = byCategory.getValue(group.category).associate { text(it, "name") to SkillState(text(it, "description"), it["enabled"]?.jsonPrimitive?.booleanOrNull != false) })
    }
}

/** The detail line for a toolset: how many tools it has. */
/** Hermes' description, without its "Plugin toolset: <name>" echo of the row's own name. */
internal fun toolsetDescription(set: ToolsetSummary): String =
    if (set.description.trim().equals("Plugin toolset: ${set.name}", ignoreCase = true)) "Plugin" else set.description.trim()

/** A toolset wears the glyph its tools have in the chat; one this app has never heard of has the plain tool's. */
internal fun toolsetGlyph(name: String): Int = when (name.removePrefix("hermes-")) {
    "terminal" -> R.drawable.karga_tool_terminal
    "file", "files" -> R.drawable.karga_tool_folder
    "web" -> R.drawable.karga_tool_web
    "search", "x_search" -> R.drawable.karga_tool_search
    "browser" -> R.drawable.karga_tool_browser
    "code_execution" -> R.drawable.karga_tool_code
    "vision" -> R.drawable.karga_tool_look
    "image_gen" -> R.drawable.karga_tool_image
    "video", "video_gen" -> R.drawable.karga_tool_video
    "tts" -> R.drawable.karga_tool_voice
    "skills" -> R.drawable.karga_tool_skill
    "todo" -> R.drawable.karga_tool_todo
    "memory" -> R.drawable.karga_tool_memory
    "session_search" -> R.drawable.karga_tool_find
    "clarify" -> R.drawable.karga_tool_ask
    "delegation" -> R.drawable.karga_tool_delegate
    "cronjob" -> R.drawable.karga_tool_schedule
    "computer_use" -> R.drawable.karga_tool_pointer
    else -> R.drawable.karga_tool_other
}

internal fun toolsetDetail(toolCount: Int): String = if (toolCount == 1) "1 tool" else "$toolCount tools"

/** The state line for an MCP server, from its runtime state. Copy is a decision to confirm. */
internal fun mcpStatusLine(connected: Boolean, needsAuth: Boolean, disabled: Boolean): String = when {
    disabled -> "Disabled"
    needsAuth -> "Needs sign-in"
    connected -> "Connected"
    else -> "Not connected"
}

/**
 * Capabilities (Figma F23): Skills, Tools, MCP and Memory. Skills, toolsets and MCP servers have switches, which count
 * for new chats; with a karga-core older than those of skills and MCP servers, these two only report. Memory shows whichever provider Hermes has active (the built-in memory when none is set),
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
    /** Turns a skill on or off. A skill whose state the server does not tell has no switch. */
    onSkill: ((name: String, on: Boolean) -> Unit)? = null,
    /** Turns an MCP server on or off. Null: the rows only report. */
    onMcpServer: ((name: String, on: Boolean) -> Unit)? = null,
    /** The tabs whose read got no answer: they say so, and [onRetry] reads again. A tab with nothing in it says that. */
    failedTabs: Set<Int> = emptySet(),
    onRetry: () -> Unit = {},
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
            } else if (tab in failedTabs) {
                KargaBlank(KargaCapabilityCopy.failed(tab), onRetry = onRetry)
            } else when (tab) {
                // lists, not menus (F23): no page opens from a row; a tap turns its switch, where it has one
                0 -> if (groups.isEmpty()) KargaBlank(KargaCapabilityCopy.NO_SKILLS, KargaCapabilityCopy.NO_SKILLS_BODY) else groups.forEachIndexed { index, group ->
                    if (index == 0 && group.known.isNotEmpty()) ScopeNote(KargaCapabilityCopy.NEW_CHATS)
                    KargaSettingsGroup(label = group.category) {
                        group.names.forEach { name ->
                            // no glyph: the same one on every row would say nothing
                            val state = group.known[name]
                            KargaSettingsRow(
                                icon = null,
                                label = name,
                                detail = state?.description?.ifBlank { null },
                                detailMaxLines = 2,
                                end = if (state != null) KargaSettingEnd.Toggle(state.enabled) else KargaSettingEnd.None,
                                onClick = if (state != null && onSkill != null) ({ onSkill(name, !state.enabled) }) else null,
                            )
                        }
                    }
                }
                1 -> {
                    // what the switches change, said once: Telegram and the other platforms keep their own lists
                    ScopeNote(KargaCapabilityCopy.TOOLS_SCOPE)
                    KargaSettingsGroup(label = null) {
                    toolsets.forEach { set ->
                        KargaSettingsRow(
                            icon = toolsetGlyph(set.name),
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
                2 -> if (mcpServers.isEmpty()) KargaBlank(KargaCapabilityCopy.NO_MCP, KargaCapabilityCopy.NO_MCP_BODY) else {
                    if (onMcpServer != null) ScopeNote(KargaCapabilityCopy.NEW_CHATS)
                    KargaSettingsGroup(label = null) {
                    mcpServers.forEach { server ->
                        KargaSettingsRow(
                            icon = R.drawable.karga_tool_connect,
                            label = server.name,
                            detail = mcpStatusLine(server.connected, server.needsAuth, server.disabled),
                            end = if (onMcpServer != null) KargaSettingEnd.Toggle(!server.disabled) else KargaSettingEnd.Value(server.transport),
                            onClick = onMcpServer?.let { switch -> { switch(server.name, server.disabled) } },
                        )
                    }
                    }
                }
                else -> if (memory != null) {
                    val active = memory.providers.firstOrNull { it.name == memory.active }
                    KargaSettingsGroup(label = "Active") {
                        KargaSettingsRow(
                            icon = R.drawable.karga_tool_memory,
                            label = if (memory.active.isBlank()) "Built-in memory" else memoryProviderTitle(memory.active),
                            detail = active?.description?.ifBlank { null },
                            end = active?.let { KargaSettingEnd.Value(memoryStatusLabel(it.status)) } ?: KargaSettingEnd.None,
                        )
                    }
                    KargaSettingsGroup(label = "Built-in memory") {
                        memory.builtinFiles.forEach { (key, bytes) ->
                            KargaSettingsRow(
                                icon = R.drawable.karga_tool_read,
                                label = builtinFileLabel(key),
                                end = KargaSettingEnd.Value(attachmentSizeLabel(bytes)),
                            )
                        }
                    }
                    if (memory.providers.isNotEmpty()) KargaSettingsGroup(label = "Providers") {
                        memory.providers.forEach { provider ->
                            KargaSettingsRow(
                                icon = null,
                                label = memoryProviderTitle(provider.name),
                                detail = provider.description.ifBlank { null },
                                end = KargaSettingEnd.Value(memoryStatusLabel(provider.status)),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Over a list: what its switches change, said once. */
@Composable
private fun ScopeNote(text: String) = BasicText(
    text,
    style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
    modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp),
)
