package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.StagedAttachment
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaPage
import com.karga.android.ui.karga.kit.KargaScrim
import kotlinx.coroutines.delay

/**
 * A switch of bots (F38.01–F38.05, A5): the draft stays in the chat it was typed in, the bot it leaves keeps any
 * reply running there, and the bot it opens shows the request that has waited longest, else the chat last open
 * there, else a new chat. Nothing is paired again.
 */
internal class KargaBotSwitcher(
    private val bots: KargaBotsPort,
    private val chat: TypedChatController,
) {
    /** Each bot's composer as the user left it: its text, and what was staged in it (BL-63). */
    private val drafts = HashMap<String, Draft>()

    /** A bot's composer as it was left: the same tiles as were on screen, moved, not copied. */
    private data class Draft(val text: String, val staged: List<StagedAttachment>)

    /**
     * Switches to [name]. The chat it opens is the controller's to say (BL-10, `TypedChatState.openId`): the bot on
     * screen marks it from the moment the controller takes the switch. What was staged in the bot it leaves is kept
     * with its draft, and what was kept for [name] goes back to its composer with its text (BL-63).
     */
    fun switchTo(name: String) {
        val active = bots.ui.value?.active ?: return
        if (name == active) return
        val state = chat.state.value
        drafts[active] = Draft(state.draft, state.staged)
        val target = bots.switchTo(name, state.openId)
        val back = drafts.remove(name)
        chat.switchBot(target, back?.text.orEmpty(), back?.staged.orEmpty())
    }

    /** The bot on screen left the server (F41.02): the chat returns to [name], which the controller is on already. */
    fun returnTo(name: String) {
        val target = bots.switchTo(name, null)
        val back = drafts.remove(name)
        chat.switchBot(target, back?.text.orEmpty(), back?.staged.orEmpty())
    }
}

/**
 * The bots' surfaces over the chat (Flows 40–42): the bot menu, Settings › Bots, the "isn't running" sheet (F41.01,
 * A11) and the toasts of hiding (F40.04) and of a bot that left (F41.02). A separate composable, as the drawer is,
 * so the route stays under ART's method limit (`scripts/qa-karga-dex.py`).
 */
@Composable
internal fun KargaBotsHost(
    bots: KargaBotsPort,
    ui: KargaBotsUi?,
    /** The bot whose menu is open; null for none. */
    menuFor: String?,
    onMenuFor: (String?) -> Unit,
    /** Settings › Bots is open. */
    settingsOpen: Boolean,
    onSettingsOpen: (Boolean) -> Unit,
    /** The chat on screen has turns (A11: sending from the not-running bot's empty chat brings the sheet back). */
    turnCount: Int,
    onSwitch: (String) -> Unit,
    /** F41.02: back to the default bot, which the bots are on already. */
    onReturn: (String) -> Unit,
    /** K58: a change in the demo opens the call-to-action sheet. */
    onDemoChange: () -> Unit,
) {
    var toast by remember { mutableStateOf<String?>(null) }
    var undoHide by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(bots) {
        bots.left.collect { left ->
            onReturn(left.backTo)
            toast = KargaBotsCopy.leftToast(left.bot, left.server, left.backTo)
        }
    }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(TOAST_MS)
            toast = null
            undoHide = null
        }
    }
    fun change(action: () -> Unit) {
        if (bots.demo) onDemoChange() else action()
    }
    // F41.01: the bot on screen is not running. The sheet can be swiped away (A11); a send brings it back.
    val active = ui?.activeRow
    var dismissedFor by rememberSaveable { mutableStateOf<String?>(null) }
    var dismissedAt by rememberSaveable { mutableStateOf(0) }
    if (dismissedFor == active?.name && turnCount > dismissedAt) dismissedFor = null
    if (ui != null && active != null && !active.running && !bots.demo && dismissedFor != active.name && menuFor == null) {
        val dismiss = {
            dismissedFor = active.name
            dismissedAt = turnCount
        }
        BackHandler(onBack = dismiss)
        Box(Modifier.fillMaxSize()) {
            KargaScrim(onDismiss = dismiss)
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
                KargaNoticeSheet(
                    icon = R.drawable.karga_icon_server,
                    iconCircle = KargaTokenColors.bgWarningSoft,
                    iconTint = KargaTokenColors.iconWarning,
                    title = KargaBotsCopy.notRunningTitle(active.name),
                    body = KargaBotsCopy.notRunningBody(active.name, ui.server),
                    primaryLabel = KargaBotsCopy.TRY_AGAIN,
                    onPrimary = { bots.refresh() },
                    secondaryLabel = KargaBotsCopy.backTo(ui.defaultName),
                    onSecondary = { onSwitch(ui.defaultName) },
                )
            }
        }
    }
    KargaPage(visible = settingsOpen && ui != null) {
        val shown = ui ?: return@KargaPage
        BackHandler(onBack = { onSettingsOpen(false) })
        KargaBotsSettingsScreen(
            bots = shown,
            onBack = { onSettingsOpen(false) },
            onBot = { onMenuFor(it) },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    val row = menuFor?.let { name -> ui?.all?.firstOrNull { it.name == name } }
    if (row != null && ui != null) {
        BackHandler(onBack = { onMenuFor(null) })
        KargaScrim(onDismiss = { onMenuFor(null) })
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.BottomCenter) {
            KargaBotMenuSheet(
                row = row,
                server = ui.server,
                onPin = {
                    onMenuFor(null)
                    change { bots.setPinned(row.name, !row.pinned) }
                },
                onNotifications = { change { bots.setMuted(row.name, !row.muted) } },
                onHide = {
                    onMenuFor(null)
                    change {
                        if (row.hidden) {
                            bots.setHidden(row.name, false)
                        } else {
                            bots.setHidden(row.name, true)
                            undoHide = row.name
                            toast = KargaBotsCopy.hiddenToast(row.name)
                        }
                    }
                },
                onClose = { onMenuFor(null) },
            )
        }
    }
    toast?.let { message ->
        Box(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(start = 16.dp, end = 16.dp, bottom = 88.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val hidden = undoHide
            KargaToast(
                message = message,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                action = hidden?.let { KargaBotsCopy.UNDO },
                onAction = {
                    hidden?.let { bots.setHidden(it, false) }
                    undoHide = null
                    toast = null
                },
            )
        }
    }
}

/** How long a bots toast stays (the chat's toasts clear after 4 s). */
private const val TOAST_MS = 4_000L
