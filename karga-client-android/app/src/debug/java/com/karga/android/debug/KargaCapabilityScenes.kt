package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaThemeMode
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.chat.KargaApprovalModeSheet
import com.karga.android.ui.karga.chat.KargaMemoryItem
import com.karga.android.ui.karga.chat.KargaSegmentedControl
import com.karga.android.ui.karga.chat.KargaSettingEnd
import com.karga.android.ui.karga.chat.KargaSettingsCopy
import com.karga.android.ui.karga.chat.KargaSettingsGroup
import com.karga.android.ui.karga.chat.KargaSettingsRow
import com.karga.android.ui.karga.chat.KargaSettingsScreen
import com.karga.android.ui.karga.chat.KargaThemeSheet
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaTopBar

/** The four capability tabs (F23.01–F23.04) and the settings frames (F24.02–F24.04). */
internal enum class CapabilityTab { Skills, Tools, Mcp, Memory }
internal enum class SettingsFrame { Settings, Approvals, Theme }

private val CAP_TABS = listOf("Skills", "Tools", "MCP", "Memory")

/** One capability tab: the top bar, the four-way control, and the tab's body. */
@Composable
internal fun CapabilityScene(tab: CapabilityTab) {
    Column(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = "Capabilities", onBack = {})
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            KargaSegmentedControl(options = CAP_TABS, selected = tab.ordinal, onSelect = {})
            when (tab) {
                CapabilityTab.Skills -> SkillsBody()
                CapabilityTab.Tools -> ToolsBody()
                CapabilityTab.Mcp -> McpBody()
                CapabilityTab.Memory -> MemoryBody()
            }
        }
    }
}

@Composable
private fun SkillsBody() {
    SearchField("Search 42 skills")
    KargaSettingsGroup(label = null) {
        SkillRow("restic-backups", "Manage restic repositories and snapshots")
        SkillRow("mail", "Read and draft email · needs sign-in")
        SkillRow("home-assistant", "Lights, sensors and scenes")
        SkillRow("github", "Issues, PRs and reviews")
        SkillRow("pdf-tools", "Read, split and fill PDFs")
    }
}

@Composable
private fun SkillRow(name: String, detail: String) {
    // DG6 §30: no server report yet, so the switch is read-only rather than on or off
    KargaSettingsRow(icon = R.drawable.karga_chat_tool, label = name, detail = detail, end = KargaSettingEnd.Unknown, onClick = {})
}

@Composable
private fun ToolsBody() {
    KargaSettingsGroup(label = "Toolsets") {
        KargaSettingsRow(icon = R.drawable.karga_chat_terminal, label = "Terminal", detail = "Run shell commands on studio", end = KargaSettingEnd.Unknown, onClick = {})
        KargaSettingsRow(icon = R.drawable.karga_chat_tool, label = "Files", detail = "Read and edit files", end = KargaSettingEnd.Unknown, onClick = {})
        KargaSettingsRow(icon = R.drawable.karga_chat_globe, label = "Web", detail = "Search and fetch pages", end = KargaSettingEnd.Unknown, onClick = {})
        KargaSettingsRow(icon = R.drawable.karga_chat_background, label = "Browser", detail = "Drive a headless browser", end = KargaSettingEnd.Unknown, onClick = {})
        KargaSettingsRow(icon = R.drawable.karga_chat_bulb, label = "Vision", detail = "Look at images you attach", end = KargaSettingEnd.Unknown, onClick = {})
    }
    BasicText("Changes apply to new turns. Risky commands still ask for approval.", style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
}

@Composable
private fun McpBody() {
    KargaSettingsGroup(label = "Servers") {
        KargaSettingsRow(icon = R.drawable.karga_chat_tool, label = "filesystem", detail = "14 tools · connected", end = KargaSettingEnd.None, onClick = {})
        KargaSettingsRow(icon = R.drawable.karga_chat_tool, label = "linear", detail = "9 tools · connected", end = KargaSettingEnd.None, onClick = {})
        KargaSettingsRow(icon = R.drawable.karga_chat_tool, label = "grafana", detail = "Can't connect · token expired", end = KargaSettingEnd.None, onClick = {})
    }
    BasicText("Add or edit MCP servers in Hermes config on studio.", style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
}

@Composable
private fun MemoryBody() {
    BasicText("Hermes asks before saving", style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    BasicText("Waiting for review · 2", style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(start = 4.dp))
    KargaMemoryItem(text = "Prefers restic over borg for new backup jobs.", source = "From “Nightly backup failure” · user profile", pending = true, onDiscard = {}, onKeep = {})
    KargaMemoryItem(text = "The NAS is at 192.168.1.20 and only reachable over the tailnet.", source = "From “Move backups to the NAS” · environment", pending = true, onDiscard = {}, onKeep = {})
    BasicText("Saved", style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(start = 4.dp))
    KargaMemoryItem(text = "Prefers short answers with commands", source = "user profile", pending = false, onDiscard = {}, onKeep = {})
    KargaMemoryItem(text = "studio runs Debian 13", source = "environment", pending = false, onDiscard = {}, onKeep = {})
}

@Composable
private fun SearchField(hint: String) {
    Row(
        Modifier.fillMaxWidth().height(44.dp).clip(KargaShapes.pill).background(KargaTokenColors.bgSurface, KargaShapes.pill).padding(start = 14.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(painterResource(R.drawable.karga_chat_search), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        BasicText(hint, style = KargaTokenType.body.copy(color = KargaTokenColors.textMuted))
    }
}

/** Settings (F24.02), with the approval-mode sheet (F24.03) or the theme sheet (F24.04) over it. */
@Composable
internal fun SettingsFlowScene(frame: SettingsFrame, dictationOff: Boolean = false) {
    Box(Modifier.fillMaxSize()) {
        KargaSettingsScreen(server = "studio", status = KargaSettingsCopy.serverStatus("0.14"), onBack = {}, onToastExpired = {}) {
            KargaSettingsGroup(label = KargaSettingsCopy.CHAT) {
                KargaSettingsRow(icon = R.drawable.karga_approval_shield, label = KargaSettingsCopy.APPROVALS, end = KargaSettingEnd.Value("Manual"), onClick = {})
                KargaSettingsRow(icon = R.drawable.karga_chat_queue, label = KargaSettingsCopy.WHILE_WORKING, end = KargaSettingEnd.Value("Queue"), onClick = {})
                KargaSettingsRow(icon = R.drawable.karga_chat_bulb, label = KargaSettingsCopy.SHOW_REASONING, end = KargaSettingEnd.Unknown, onClick = {})
            }
            KargaSettingsGroup(label = KargaSettingsCopy.DICTATION) {
                if (dictationOff) {
                    // F25.01: off, with the way to set it up as the detail line
                    KargaSettingsRow(icon = R.drawable.karga_chat_mic, label = "Dictation off", detail = "Set up with karga setup dictation", end = KargaSettingEnd.None, onClick = {})
                } else {
                    KargaSettingsRow(icon = R.drawable.karga_chat_mic, label = KargaSettingsCopy.DICTATION, end = KargaSettingEnd.Value("Ready"), onClick = {})
                    KargaSettingsRow(icon = R.drawable.karga_chat_wand, label = KargaSettingsCopy.CLEAN_UP, detail = KargaSettingsCopy.cleanUpDetail("studio"), end = KargaSettingEnd.Unknown, onClick = {})
                }
            }
            KargaSettingsGroup(label = null) {
                KargaSettingsRow(icon = R.drawable.karga_chat_globe, label = KargaSettingsCopy.LANGUAGE, end = KargaSettingEnd.Value("Auto"), onClick = {})
            }
            KargaSettingsGroup(label = KargaSettingsCopy.APP) {
                KargaSettingsRow(icon = R.drawable.karga_chat_wand, label = KargaSettingsCopy.THEME, end = KargaSettingEnd.Value(KargaThemeMode.SYSTEM.label), onClick = {})
                KargaSettingsRow(icon = R.drawable.karga_chat_alert, label = KargaSettingsCopy.NOTIFICATIONS, end = KargaSettingEnd.Value("On"), onClick = {})
                KargaSettingsRow(icon = R.drawable.karga_chat_background, label = KargaSettingsCopy.ABOUT, end = KargaSettingEnd.Value(KargaSettingsCopy.VERSION), onClick = {})
            }
        }
        when (frame) {
            SettingsFrame.Settings -> Unit
            SettingsFrame.Approvals -> {
                KargaScrim(onDismiss = null)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    KargaApprovalModeSheet(selected = 0, onRequestSelect = {}, onClose = {})
                }
            }
            SettingsFrame.Theme -> {
                KargaScrim(onDismiss = null)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    KargaThemeSheet(selected = 0, onSelect = {}, onClose = {})
                }
            }
        }
    }
}
