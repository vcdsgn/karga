package com.karga.android.ui.karga.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.demo.KargaDemoCopy
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaIconButton
import com.karga.android.ui.karga.kit.KargaMotion

/** A labelled group of chats in the drawer (F17.02): "Today" and "Previous 7 days". */
data class KargaChatSection(val label: String, val chats: List<KargaChatSearchResult>)

/** Search rows carry a stored session ID; the visible title need not be unique. */
data class KargaChatSearchResult(val id: String, val title: String)

/** Copy for the chat list (Figma F17.02–F17.05). Quoted strings are verbatim from the frames. */
internal object KargaChatsCopy {
    const val SEARCH_CHATS = "Search chats"
    const val NEW_CHAT = "New chat"
    const val TASKS = "Tasks"
    const val AUTOMATIONS = "Automations"
    const val CAPABILITIES = "Capabilities"
    const val SETTINGS = "Settings"
    const val ONLINE = "karga · Online"
    const val SWITCH_SERVER = "Switch server"
    const val BACK = "Back"
    const val RENAME = "Rename"
    const val PIN = "Pin"
    const val UNPIN = "Unpin"
    const val PINNED = "Pinned"
    const val PIN_PENDING = "Saving pin…"
    const val PIN_PINNED = "Chat pinned"
    const val PIN_UNPINNED = "Chat unpinned"
    const val PIN_UNSUPPORTED = "This server doesn’t support pinning saved chats."
    const val PIN_REJECTED = "Hermes couldn’t save the pin. Refresh your chats and try again."
    const val PIN_UNCONFIRMED = "Pin not confirmed. Check your chats before trying again."
    const val BRANCH = "Branch"
    const val BRANCH_PENDING = "Branching chat…"
    const val BRANCH_CREATED = "New chat created from this chat"
    const val BRANCH_UNSUPPORTED = "This server doesn’t support branching saved chats."
    const val BRANCH_REJECTED = "Hermes couldn’t branch this chat."
    const val BRANCH_UNCONFIRMED = "Branch not confirmed. Check your chats before trying again."
    const val EXPORT = "Export"
    const val THIS_CHAT = "This chat"
    const val CONTEXT = "Context"
    const val SELECT_SEVERAL = "Select chats"
    const val EXPORT_PENDING = "Preparing export…"
    const val EXPORT_SAVED = "Chat exported"
    const val EXPORT_SAVE_FAILED = "Couldn’t save the export. Try another location."
    const val EXPORT_UNSUPPORTED = "This server doesn’t support exporting saved chats."
    const val EXPORT_REJECTED = "Hermes couldn’t export this chat."
    const val EXPORT_UNCONFIRMED = "Export not confirmed. Try again."
    const val DELETE = "Delete"
    const val CANCEL = "Cancel"
    const val DELETE_TITLE = "Delete this chat?"
    fun deleteBody(title: String, server: String): String = "“$title” and its history are removed from $server. This can't be undone."
    /** BL-25: what the drawer says of a delete, by how it ended. */
    const val DELETE_DELETED = "Chat deleted"
    const val DELETE_BUSY = "A reply is still running in this chat. Stop it, then delete it."
    const val DELETE_REJECTED = "Hermes couldn’t delete this chat."
    const val DELETE_UNCONFIRMED = "Delete not confirmed. Check your chats before trying again."
    /** BL-25: the line of a chat list that could not be read, with Retry: over chats read before, else in place of the placeholders. */
    const val LIST_STALE = "These chats may be out of date."
    const val LIST_FAILED = "Couldn’t read your chats."
    const val RETRY = "Retry"
    const val MORE_ACTIONS = "More actions"
    /** DG6 §25: plural resources, so one chat reads "1 chat". */
    fun chatCount(count: Int): String = if (count == 1) "1 chat" else "$count chats"
}

/**
 * The chat drawer (Figma `Drawer`, F17.02): a 320 dp panel with the search pill, New chat, Tasks (with its count, only
 * while [onTasks] is given: K83 hides the row until background work is built), Automations and Capabilities, the chats
 * by section, and the server footer with Settings. The open chat is filled.
 */
@Composable
fun KargaDrawer(
    sections: List<KargaChatSection>,
    /** The chat list has not answered yet: placeholder rows hold its place. */
    loading: Boolean = false,
    openId: String?,
    tasksCount: Int = 0,
    host: String,
    onSearch: () -> Unit,
    onNewChat: () -> Unit,
    /** K83: null, the default, draws no Tasks row. */
    onTasks: (() -> Unit)? = null,
    onAutomations: () -> Unit,
    onCapabilities: () -> Unit,
    onChat: (String) -> Unit,
    onSettings: () -> Unit,
    onChatActions: (String) -> Unit,
    /** K58: the demo's way out, one line above the server footer. Null for a paired server. */
    onQuitDemo: (() -> Unit)? = null,
    /** The line under the address in the footer. Null hides it: the demo has no connection to report (K58). */
    hostStatus: String? = KargaChatsCopy.ONLINE,
    modifier: Modifier = Modifier,
    /** Flows 37–43: the bots, for the rail at the drawer's edge. Null draws the drawer as it was before bots. */
    bots: KargaBotsUi? = null,
    onSwitchBot: (String) -> Unit,
    onBotMenu: (String) -> Unit,
    /** The footer's dot: the connection's green, or neutral for the demo (K58). */
    hostDot: androidx.compose.ui.graphics.Color? = null,
    /** BL-25: the line of a list that could not be read, at the top of the chats; its action reads again. Null draws none. */
    listLine: String? = null,
    onRetryList: () -> Unit,
    /** The chats being chosen; null is the ordinary drawer. */
    selected: Set<String>? = null,
    selecting: KargaSelecting? = null,
) {
    if (bots == null) {
        Column(
            modifier
                .width(320.dp)
                .fillMaxHeight()
                .background(KargaTokenColors.canvas)
                .padding(start = 12.dp, top = 48.dp, end = 12.dp, bottom = 32.dp),
        ) {
            DrawerContent(sections, loading, openId, tasksCount, host, onSearch, onNewChat, onTasks, onAutomations, onCapabilities, onChat, onSettings, onChatActions, onQuitDemo, hostStatus, null, hostDot, listLine, onRetryList, selected, selecting)
        }
        return
    }
    // F37.01, F37.02: 320 wide on every server, with one bot or several: the rail, a 1 dp divider, then 255 of content
    Row(modifier.width(320.dp).fillMaxHeight().background(KargaTokenColors.canvas)) {
        KargaBotRail(bots, onSwitch = onSwitchBot, onMenu = onBotMenu)
        Box(Modifier.width(1.dp).fillMaxHeight().background(KargaTokenColors.borderSubtle))
        Column(Modifier.weight(1f).fillMaxHeight().padding(start = 8.dp, top = 48.dp, end = 12.dp, bottom = 32.dp)) {
            DrawerContent(sections, loading, openId, tasksCount, host, onSearch, onNewChat, onTasks, onAutomations, onCapabilities, onChat, onSettings, onChatActions, onQuitDemo, hostStatus, bots.chatMarks, hostDot, listLine, onRetryList, selected, selecting)
        }
    }
}

/** The drawer's column: search, the destinations, the chats by section, and the server footer. */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.DrawerContent(
    sections: List<KargaChatSection>,
    loading: Boolean,
    openId: String?,
    tasksCount: Int,
    host: String,
    onSearch: () -> Unit,
    onNewChat: () -> Unit,
    onTasks: (() -> Unit)?,
    onAutomations: () -> Unit,
    onCapabilities: () -> Unit,
    onChat: (String) -> Unit,
    onSettings: () -> Unit,
    onChatActions: (String) -> Unit,
    onQuitDemo: (() -> Unit)?,
    hostStatus: String?,
    chatMarks: Map<String, com.karga.android.net.BotMark>?,
    hostDot: androidx.compose.ui.graphics.Color?,
    listLine: String?,
    onRetryList: () -> Unit,
    selected: Set<String>?,
    selecting: KargaSelecting?,
) {
    if (selected != null && selecting != null) {
        KargaSelectionHeader(KargaSelectCopy.count(selected.size), onDone = selecting.onDone)
    } else {
        SearchPill(onClick = onSearch)
        Spacer(Modifier.height(8.dp))
        NavItem(icon = R.drawable.karga_chat_newchat, label = KargaChatsCopy.NEW_CHAT, onClick = onNewChat)
        onTasks?.let { NavItem(icon = R.drawable.karga_nav_tasks, label = KargaChatsCopy.TASKS, count = tasksCount.toString(), onClick = it) }
        NavItem(icon = R.drawable.karga_nav_automations, label = KargaChatsCopy.AUTOMATIONS, onClick = onAutomations)
        NavItem(icon = R.drawable.karga_nav_capabilities, label = KargaChatsCopy.CAPABILITIES, onClick = onCapabilities)
    }
    run {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            // BL-25: a list that could not be read says so, over the chats kept, else where the placeholders stood
            if (listLine != null) {
                KargaNoticeBanner(text = listLine, action = KargaChatsCopy.RETRY, onAction = onRetryList, tone = KargaNoticeTone.Warning, modifier = Modifier.padding(start = 4.dp, end = 4.dp))
            }
            if (loading && sections.isEmpty()) {
                com.karga.android.ui.karga.kit.KargaSkeletonList(
                    count = 6, rowHeight = 52.dp, subtitle = false,
                    modifier = Modifier.padding(start = 20.dp, top = 12.dp, end = 20.dp),
                )
            }
            sections.forEachIndexed { index, section ->
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, top = 12.dp, end = 4.dp, bottom = 2.dp).heightIn(min = 32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(section.label, Modifier.weight(1f), style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
                    if (selecting != null) {
                        val ids = section.chats.map { it.id }
                        when {
                            selected != null -> KargaTextAction(if (selected.containsAll(ids)) KargaSelectCopy.CLEAR else KargaSelectCopy.SELECT_ALL, { selecting.onToggleAll(ids) })
                            // once, over the first group: the whole list is what it opens
                            index == 0 -> KargaTextAction(KargaSelectCopy.SELECT, { selecting.onStart(null) })
                        }
                    }
                }
                section.chats.forEach { (id, title) ->
                    ChatRow(
                        title, id == openId && selected == null,
                        onClick = { if (selected != null) selecting?.onToggle?.invoke(id) else onChat(id) },
                        onActions = { if (selected != null) selecting?.onToggle?.invoke(id) else onChatActions(id) },
                        mark = chatMarks?.get(id),
                        checked = selected?.contains(id),
                    )
                }
            }
        }
        if (selected != null && selecting != null) {
            KargaSelectionActions(selected.isNotEmpty(), chatActions(selecting.unpin, selecting.onPin, selecting.onDelete))
            return@run
        }
        // K58: the demo's way out, above a footer that reads "Demo" in place of a server (V, 2026-11-26)
        onQuitDemo?.let { quit -> NavItem(icon = R.drawable.karga_icon_close, label = KargaDemoCopy.QUIT, onClick = quit) }
        ServerFooter(host = host, status = hostStatus, onSettings = onSettings, dot = hostDot)
    }
}

/** Choosing several chats, as the drawer and the search ask for it; the caller holds which are chosen. */
class KargaSelecting(
    val onStart: (String?) -> Unit,
    val onToggle: (String) -> Unit,
    val onToggleAll: (List<String>) -> Unit,
    val onDone: () -> Unit,
    /** Every chat chosen is pinned already, so the action takes the pins away. */
    val unpin: Boolean,
    val onPin: () -> Unit,
    val onDelete: () -> Unit,
)

/** The check mark that slides in before a row's title while chats are being chosen. */
@Composable
internal fun RowScope.KargaRowCheck(checked: Boolean?) {
    androidx.compose.animation.AnimatedVisibility(
        visible = checked != null,
        enter = androidx.compose.animation.fadeIn(KargaMotion.fade()) + androidx.compose.animation.expandHorizontally(KargaMotion.fade()),
        exit = androidx.compose.animation.fadeOut(KargaMotion.fade()) + androidx.compose.animation.shrinkHorizontally(KargaMotion.fade()),
    ) {
        KargaCheckMark(checked == true, Modifier.padding(end = 12.dp))
    }
}

/** The search results and the search field (Figma F17.03): the query, the count, and the matching chats. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KargaChatSearch(
    query: String,
    results: List<KargaChatSearchResult>,
    openId: String? = null,
    onOpen: (String) -> Unit,
    onActions: (String) -> Unit,
    /** When given, the search field can be typed in (F17.03). Without it the field only shows [query]. */
    onQueryChange: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** The back arrow beside the field (V, 2026-11-25: search could only be left with the gesture). */
    onBack: (() -> Unit)? = null,
    /** BL-25: the line of a list that could not be read, under the field; its action reads again. Null draws none. */
    listLine: String? = null,
    onRetryList: () -> Unit,
    /** The results being chosen; null is the ordinary search. */
    chosen: Set<String>? = null,
    selecting: KargaSelecting? = null,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    if (onQueryChange != null) {
        LaunchedEffect(Unit) {
            focus.requestFocus()
            withFrameNanos { }
            keyboard?.show()
        }
    }
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas).imePadding()) {
        if (chosen != null && selecting != null) {
            KargaSelectionHeader(KargaSelectCopy.count(chosen.size), onDone = selecting.onDone, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
        } else Row(verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            KargaIconButton(R.drawable.karga_icon_back, KargaChatsCopy.BACK, onBack, Modifier.padding(start = 4.dp))
        }
        Row(
            Modifier
                .weight(1f)
                .padding(start = if (onBack != null) 0.dp else 16.dp, top = 8.dp, end = 16.dp, bottom = 8.dp)
                .height(44.dp)
                .clip(KargaShapes.pill)
                .background(KargaTokenColors.bgSurface, KargaShapes.pill)
                .padding(start = 14.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Image(painterResource(R.drawable.karga_chat_search), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
            if (onQueryChange == null) {
                BasicText(query, style = KargaTokenType.body.copy(color = KargaTokenColors.textMuted), maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                    cursorBrush = SolidColor(KargaTokenColors.textPrimary),
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    decorationBox = { inner ->
                        if (query.isEmpty()) BasicText(KargaChatsCopy.SEARCH_CHATS, style = KargaTokenType.body.copy(color = KargaTokenColors.textMuted))
                        inner()
                    },
                )
            }
        }
        }
        // BL-25: the chats kept are searched, and the list's line is here as it is in the drawer
        if (listLine != null) {
            KargaNoticeBanner(text = listLine, action = KargaChatsCopy.RETRY, onAction = onRetryList, tone = KargaNoticeTone.Warning, modifier = Modifier.padding(start = 16.dp, end = 16.dp))
        }
        Row(Modifier.fillMaxWidth().padding(start = 28.dp, top = 8.dp, end = 20.dp, bottom = 2.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(KargaChatsCopy.chatCount(results.size), Modifier.weight(1f), style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
            if (selecting != null && results.isNotEmpty()) {
                val ids = results.map { it.id }
                if (chosen == null) {
                    KargaTextAction(KargaSelectCopy.SELECT, { selecting.onStart(null) })
                } else {
                    KargaTextAction(if (chosen.containsAll(ids)) KargaSelectCopy.CLEAR else KargaSelectCopy.SELECT_ALL, { selecting.onToggleAll(ids) })
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
            results.forEach { (id, title) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(KargaShapes.sm)
                        .then(if (id == openId && chosen == null) Modifier.background(KargaTokenColors.bgPressed) else Modifier)
                        .semantics {
                            // DG6 §25: the current chat is distinguished by selection, and the actions sheet is an accessibility action
                            selected = chosen?.contains(id) ?: (id == openId)
                            if (chosen != null) toggleableState = ToggleableState(id in chosen)
                            customActions = listOf(CustomAccessibilityAction(KargaChatsCopy.MORE_ACTIONS) { onActions(id); true })
                        }
                        .combinedClickable(
                            role = if (chosen != null) Role.Checkbox else Role.Button,
                            onClick = { if (chosen != null) selecting?.onToggle?.invoke(id) else onOpen(id) },
                            onLongClick = { if (chosen != null) selecting?.onToggle?.invoke(id) else onActions(id) },
                        )
                        .padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KargaRowCheck(chosen?.contains(id))
                    BasicText(title, Modifier.weight(1f), style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // the trailing More is a 48 dp target that opens the same sheet as a long press
                    if (chosen == null) Box(
                        Modifier
                            .size(48.dp)
                            .clickable(role = Role.Button, onClick = { onActions(id) })
                            .semantics { contentDescription = KargaChatsCopy.MORE_ACTIONS },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(painterResource(R.drawable.karga_chat_more), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                    }
                }
            }
        }
        if (chosen != null && selecting != null) {
            KargaSelectionActions(chosen.isNotEmpty(), chatActions(selecting.unpin, selecting.onPin, selecting.onDelete), Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp))
        }
    }
}

/**
 * The actions for one chat (Figma F17.04, `List sheet`): Rename, Pin, Branch, Export, and Delete in danger. From the
 * list it also starts choosing several ([onSelect]); over the chat on screen it has what only an open chat has: a new
 * chat, and how full this one is ([onNewChat], [onContext]). A chat the server does not hold yet ([stored] false) has
 * nothing to rename, pin, copy or delete.
 */
@Composable
fun KargaChatActionsSheet(
    subtitle: String,
    onRename: () -> Unit,
    onPin: () -> Unit,
    onBranch: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    pinned: Boolean = false,
    stored: Boolean = true,
    onNewChat: (() -> Unit)? = null,
    onContext: (() -> Unit)? = null,
    onSelect: (() -> Unit)? = null,
) {
    KargaListSheet(
        title = subtitle.ifBlank { KargaChatsCopy.THIS_CHAT },
        rows = buildList {
            onNewChat?.let { add(KargaSheetRow(R.drawable.karga_chat_newchat, KargaChatsCopy.NEW_CHAT, onClick = it)) }
            onContext?.let { add(KargaSheetRow(R.drawable.karga_tool_process, KargaChatsCopy.CONTEXT, onClick = it)) }
            if (stored) {
                add(KargaSheetRow(R.drawable.karga_chat_rename, KargaChatsCopy.RENAME, onClick = onRename))
                add(KargaSheetRow(R.drawable.karga_chat_pin, if (pinned) KargaChatsCopy.UNPIN else KargaChatsCopy.PIN, onClick = onPin))
                add(KargaSheetRow(R.drawable.karga_list_branch, KargaChatsCopy.BRANCH, onClick = onBranch))
                add(KargaSheetRow(R.drawable.karga_chat_export, KargaChatsCopy.EXPORT, onClick = onExport))
                onSelect?.let { add(KargaSheetRow(R.drawable.karga_tool_todo, KargaChatsCopy.SELECT_SEVERAL, onClick = it)) }
                add(KargaSheetRow(R.drawable.karga_chat_delete, KargaChatsCopy.DELETE, danger = true, onClick = onDelete))
            }
        },
        onClose = onClose,
        modifier = modifier,
    )
}

/** Delete this chat? (Figma F17.05): the title and the history line, with Cancel and a danger Delete. */
@Composable
fun KargaDeleteChatDialog(title: String, server: String, onConfirm: () -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    KargaDialog(
        title = KargaChatsCopy.DELETE_TITLE,
        body = KargaChatsCopy.deleteBody(title, server),
        confirmLabel = KargaChatsCopy.DELETE,
        onConfirm = onConfirm,
        cancelLabel = KargaChatsCopy.CANCEL,
        onCancel = onCancel,
        modifier = modifier,
        confirmDanger = true,
    )
}

@Composable
private fun SearchPill(onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(KargaShapes.pill)
            .background(KargaTokenColors.bgSurface, KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 14.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(painterResource(R.drawable.karga_chat_search), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        BasicText(KargaChatsCopy.SEARCH_CHATS, style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary))
    }
}

@Composable
private fun NavItem(icon: Int, label: String, onClick: () -> Unit, count: String? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(KargaShapes.sm)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(painterResource(icon), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        BasicText(label, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary), modifier = Modifier.weight(1f))
        if (count != null) {
            Box(
                Modifier.clip(KargaShapes.pill).background(KargaTokenColors.bgSurface, KargaShapes.pill).padding(horizontal = 8.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(count, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(
    title: String,
    open: Boolean,
    onClick: () -> Unit,
    onActions: () -> Unit,
    mark: com.karga.android.net.BotMark? = null,
    /** Whether the row is chosen; null while nothing is being chosen, and no mark is drawn. */
    checked: Boolean? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(KargaShapes.sm)
            .background(if (open) KargaTokenColors.bgPressed else KargaTokenColors.canvas.copy(alpha = 0f), KargaShapes.sm)
            .semantics {
                selected = checked ?: open
                if (checked != null) toggleableState = ToggleableState(checked)
            }
            .combinedClickable(
                role = if (checked != null) Role.Checkbox else Role.Button,
                onClick = onClick,
                onLongClickLabel = KargaChatsCopy.MORE_ACTIONS,
                onLongClick = onActions,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KargaRowCheck(checked)
        BasicText(title, Modifier.weight(1f), style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        // F37.02: a chat's mark at the row's end (Working, Needs you, Unread), as the rail's are
        if (mark != null) {
            Spacer(Modifier.width(8.dp))
            KargaRowMark(mark)
        }
    }
}

/**
 * The server footer: one card that opens Settings (V, 2026-11-25). It names the server and its state; switching
 * servers lives in Settings › Servers, not here.
 */
@Composable
private fun ServerFooter(host: String, status: String?, onSettings: () -> Unit, dot: androidx.compose.ui.graphics.Color? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .clickable(role = Role.Button, onClick = onSettings)
            .semantics { contentDescription = KargaChatsCopy.SETTINGS }
            .padding(start = 12.dp, top = 10.dp, end = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(36.dp).clip(KargaShapes.sm).background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sm),
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_icon_server), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(host, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            if (status != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(dot ?: KargaTokenColors.statusOk, CircleShape))
                BasicText(status, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            }
        }
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.karga_chat_settings), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        }
    }
}
