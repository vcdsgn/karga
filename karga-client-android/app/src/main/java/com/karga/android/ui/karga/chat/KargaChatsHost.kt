package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.demo.KargaDemoCopy
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.karga.kit.KargaDrawerMotion
import com.karga.android.ui.karga.kit.KargaPage
import com.karga.android.ui.karga.kit.KargaScrim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Groups the drawer's chats (Figma F17.02): pinned first, then today, the previous 7 days, then older.
 * A pinned chat appears once, under Pinned, whatever its age. A chat is placed by when it was last active, as
 * the store says, else by when it started (karga-dev #26); the order inside a group is the server's, newest first.
 */
internal fun chatSections(rows: List<ChatSummary>, nowSeconds: Double): List<KargaChatSection> {
    val day = 86_400.0
    fun ageOf(row: ChatSummary) = nowSeconds - (row.lastActiveAt ?: row.startedAt)
    fun drawerRows(chats: List<ChatSummary>) = chats.map { KargaChatSearchResult(it.id, it.title) }
    val pinned = rows.filter { it.pin?.pinned == true }
    val rest = rows.filterNot { it.pin?.pinned == true }
    val today = drawerRows(rest.filter { ageOf(it) < day })
    val week = drawerRows(rest.filter { ageOf(it) >= day && ageOf(it) < 7 * day })
    val older = drawerRows(rest.filter { ageOf(it) >= 7 * day })
    return listOfNotNull(
        pinned.takeIf { it.isNotEmpty() }?.let { KargaChatSection(KargaChatsCopy.PINNED, drawerRows(it)) },
        today.takeIf { it.isNotEmpty() }?.let { KargaChatSection("Today", it) },
        week.takeIf { it.isNotEmpty() }?.let { KargaChatSection("Previous 7 days", it) },
        older.takeIf { it.isNotEmpty() }?.let { KargaChatSection("Older", it) },
    )
}

/** Chats whose title contains the query, ignoring case (F17.03). A blank query keeps every chat. */
internal fun filterChats(rows: List<ChatSummary>, query: String): List<ChatSummary> {
    val needle = query.trim()
    if (needle.isEmpty()) return rows
    return rows.filter { it.title.contains(needle, ignoreCase = true) }
}

/**
 * The saved chats (Flow 17): the drawer's list, search, and each chat's actions — pin (K33), branch (K37, K38),
 * export (K34), rename and delete. The drawer is also the way into Automations, Capabilities and Settings, which
 * [KargaChatRoute] opens. This function is always composed by the route, so its state lives as long as the route.
 */
@Composable
internal fun KargaChatsHost(
    chat: TypedChatController,
    /** Flow 17: the drawer is open over the chat. */
    drawer: Boolean,
    onDrawer: (Boolean) -> Unit,
    /** The chat on screen, the controller's ([TypedChatController.chatOnScreen], BL-24), so the drawer and the search mark it. */
    openId: String?,
    /** The paired server address, shown in the drawer. */
    serverHost: String,
    onOpenAutomations: () -> Unit,
    onOpenCapabilities: () -> Unit,
    onOpenSettings: () -> Unit,
    /** K58: the demo, when there is no server. Null for a paired server. */
    demo: DemoChat? = null,
    /** The demo's way out, from the drawer's last line. */
    onQuitDemo: () -> Unit = {},
    /** Flows 37–43: the bots; null draws the drawer as before bots. */
    bots: KargaBotsUi? = null,
    onSwitchBot: (String) -> Unit = {},
    onBotMenu: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var chatRows by remember { mutableStateOf<List<ChatSummary>>(emptyList()) }
    // F17.03–05: titles are display labels, not the identity of a stored chat.
    var searching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var actionsFor by remember { mutableStateOf<ChatSummary?>(null) }
    var renameFor by remember { mutableStateOf<ChatSummary?>(null) }
    var renameTitle by remember { mutableStateOf("") }
    var renamePending by remember { mutableStateOf(false) }
    var renameError by remember { mutableStateOf<String?>(null) }
    var renameKey by remember { mutableStateOf<String?>(null) }
    var deleteFor by remember { mutableStateOf<ChatSummary?>(null) }
    var branchInFlight by remember { mutableStateOf(false) }
    var branchStatus by remember { mutableStateOf<String?>(null) }
    val branchKeys = remember(chat) { mutableMapOf<String, String>() }
    var pinInFlight by remember { mutableStateOf(false) }
    var pinStatus by remember { mutableStateOf<String?>(null) }
    val pinKeys = remember(chat) { mutableMapOf<String, String>() }
    // the drawer's chat list is read each time the drawer opens (F17)
    // the list is kept between opens; only the very first open waits on placeholders
    var chatsLoaded by remember { mutableStateOf(false) }
    // each bot has its own chats (F37.04): another bot on screen reads its list again, with placeholders meanwhile
    val activeBot = bots?.active
    var listedBot by remember { mutableStateOf(activeBot) }
    if (listedBot != activeBot) {
        listedBot = activeBot
        chatRows = emptyList()
        chatsLoaded = false
    }
    LaunchedEffect(drawer, activeBot) {
        if (drawer) {
            val rows = chat.chats()
            if (listedBot == activeBot) {
                chatRows = rows
                chatsLoaded = true
            }
        }
    }
    // K34: Export. Hermes renders the redacted Markdown; nothing is written until the user picks a
    // destination in the system Save dialog. The rendered text is held only until that choice.
    var pendingExport by remember { mutableStateOf<ChatExportResult.Rendered?>(null) }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    val saveExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val rendered = pendingExport
        pendingExport = null
        if (uri == null || rendered == null) return@rememberLauncherForActivityResult // cancelled: write nothing
        scope.launch {
            exportStatus = try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(rendered.markdown.toByteArray(Charsets.UTF_8)) }
                        ?: throw java.io.IOException("no stream")
                }
                KargaChatsCopy.EXPORT_SAVED
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                KargaChatsCopy.EXPORT_SAVE_FAILED
            }
        }
    }
    if (drawer) {
        BackHandler(onBack = { onDrawer(false) })
        KargaScrim(onDismiss = { onDrawer(false) })
    }
    KargaDrawerMotion(visible = drawer) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
            KargaDrawer(
                sections = chatSections(chatRows, System.currentTimeMillis() / 1000.0),
                loading = !chatsLoaded,
                openId = openId,
                host = serverHost,
                // K58: with no server there is no connection for the footer's status line to report
                hostStatus = when {
                    bots != null && demo != null -> bots.active
                    bots != null -> KargaBotsCopy.footer(bots.active, KargaTopBarCopy.ONLINE)
                    demo == null -> KargaChatsCopy.ONLINE
                    else -> null
                },
                hostDot = if (demo != null) com.karga.android.theme.KargaTokenColors.iconSecondary else null,
                bots = bots,
                onSwitchBot = onSwitchBot,
                onBotMenu = onBotMenu,
                // K58: with no server, the destinations that would open empty raise the call-to-action sheet instead.
                // The chats themselves are real to the eye and open. K83: the Tasks row is drawn nowhere until background
                // work is built, in the demo as in the app.
                onSearch = {
                    onDrawer(false)
                    if (demo != null) {
                        demo.ask()
                        return@KargaDrawer
                    }
                    searchQuery = ""
                    if (!branchInFlight) branchStatus = null
                    searching = true
                },
                onNewChat = {
                    chat.newChat()
                    onDrawer(false)
                },
                onAutomations = {
                    onDrawer(false)
                    if (demo != null) {
                        demo.ask()
                        return@KargaDrawer
                    }
                    onOpenAutomations()
                },
                onCapabilities = {
                    onDrawer(false)
                    if (demo != null) {
                        demo.ask()
                        return@KargaDrawer
                    }
                    onOpenCapabilities()
                },
                // a reply still running keeps its chat on screen: the controller marks the open chat only when it takes the switch
                onChat = { id ->
                    chat.openChat(id)
                    onDrawer(false)
                },
                onChatActions = { id -> actionsFor = chatRows.firstOrNull { it.id == id } },
                onSettings = {
                    onDrawer(false)
                    if (demo != null) {
                        demo.ask()
                        return@KargaDrawer
                    }
                    onOpenSettings()
                },
                onQuitDemo = demo?.let {
                    {
                        onDrawer(false)
                        onQuitDemo()
                    }
                },
            )
        }
    }
    KargaPage(visible = searching) {
        BackHandler(onBack = { searching = false })
        KargaChatSearch(
            query = searchQuery,
            results = filterChats(chatRows, searchQuery).map { KargaChatSearchResult(it.id, it.title) },
            openId = openId,
            onOpen = { id ->
                chat.openChat(id)
                searching = false
            },
            onActions = { id -> actionsFor = chatRows.firstOrNull { it.id == id } },
            onQueryChange = { searchQuery = it },
            onBack = { searching = false },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    if (searching || drawer) {
        (exportStatus ?: pinStatus ?: branchStatus)?.let { message ->
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                KargaToast(message = message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
    val actionChat = actionsFor
    if (actionChat != null) {
        BackHandler(onBack = { actionsFor = null })
        KargaScrim(onDismiss = { actionsFor = null })
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
            // Export retains its existing design and integration gap.
            KargaChatActionsSheet(
                subtitle = actionChat.title,
                pinned = actionChat.pin?.pinned == true,
                onRename = {
                    renameFor = actionChat
                    renameTitle = actionChat.title
                    renameError = null
                    renameKey = null
                    actionsFor = null
                },
                onPin = {
                    actionsFor = null
                    if (!pinInFlight) {
                        pinInFlight = true
                        val target = actionChat.pin?.pinned != true
                        pinStatus = KargaChatsCopy.PIN_PENDING
                        // A retry after an unconfirmed result replays the same write against the same snapshot.
                        val key = pinKeys.getOrPut(actionChat.id) { UUID.randomUUID().toString() }
                        scope.launch {
                            try {
                                val result = chat.setPinned(actionChat, target, key)
                                if (result !is ChatPinResult.Unconfirmed) pinKeys.remove(actionChat.id)
                                pinStatus = when (result) {
                                    is ChatPinResult.Confirmed -> if (target) KargaChatsCopy.PIN_PINNED else KargaChatsCopy.PIN_UNPINNED
                                    ChatPinResult.Unavailable -> KargaChatsCopy.PIN_UNSUPPORTED
                                    ChatPinResult.Rejected -> KargaChatsCopy.PIN_REJECTED
                                    ChatPinResult.Unconfirmed -> KargaChatsCopy.PIN_UNCONFIRMED
                                }
                                // Only a confirmed write moves the row; the open chat and draft are untouched.
                                if (result is ChatPinResult.Confirmed) {
                                    chatRows = chatRows.map { if (it.id == actionChat.id) it.copy(pin = result.state) else it }
                                }
                            } finally {
                                pinInFlight = false
                            }
                        }
                    }
                },
                onBranch = {
                    actionsFor = null
                    if (!branchInFlight) {
                        branchInFlight = true
                        branchStatus = KargaChatsCopy.BRANCH_PENDING
                        val key = branchKeys.getOrPut(actionChat.id) { UUID.randomUUID().toString() }
                        scope.launch {
                            try {
                                val result = chat.branchChat(actionChat.id, key)
                                if (result != ChatBranchResult.Unconfirmed) branchKeys.remove(actionChat.id)
                                branchStatus = when (result) {
                                    is ChatBranchResult.Created -> KargaChatsCopy.BRANCH_CREATED
                                    ChatBranchResult.Unsupported -> KargaChatsCopy.BRANCH_UNSUPPORTED
                                    ChatBranchResult.Rejected -> KargaChatsCopy.BRANCH_REJECTED
                                    ChatBranchResult.Unconfirmed -> KargaChatsCopy.BRANCH_UNCONFIRMED
                                }
                                if (result is ChatBranchResult.Created) {
                                    val refreshed = chat.chats()
                                    if (refreshed.isNotEmpty()) {
                                        chatRows = refreshed
                                        val branch = refreshed.firstOrNull { it.id == result.storedId }
                                        if (branch != null && filterChats(listOf(branch), searchQuery).isEmpty()) searchQuery = ""
                                    }
                                }
                            } finally {
                                branchInFlight = false
                            }
                        }
                    }
                },
                onExport = {
                    actionsFor = null
                    // K34: Hermes renders; the phone only writes after the user picks a destination.
                    scope.launch {
                        exportStatus = KargaChatsCopy.EXPORT_PENDING
                        val result = chat.exportChat(actionChat)
                        exportStatus = when (result) {
                            is ChatExportResult.Rendered -> {
                                pendingExport = result
                                saveExport.launch(result.filename)
                                null
                            }
                            ChatExportResult.Unavailable -> KargaChatsCopy.EXPORT_UNSUPPORTED
                            ChatExportResult.Rejected -> KargaChatsCopy.EXPORT_REJECTED
                            ChatExportResult.Unconfirmed -> KargaChatsCopy.EXPORT_UNCONFIRMED
                        }
                    }
                },
                onDelete = {
                    deleteFor = actionChat
                    actionsFor = null
                },
                onClose = { actionsFor = null },
            )
        }
    }
    renameFor?.let { selected ->
        val dismiss = { if (!renamePending) renameFor = null }
        BackHandler(onBack = dismiss)
        KargaScrim(onDismiss = dismiss)
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
            KargaRenameChatSheet(
                original = selected.title,
                title = renameTitle,
                pending = renamePending,
                error = renameError,
                onTitle = { updated ->
                    if (updated.trim() != renameTitle.trim()) renameKey = null
                    renameTitle = updated
                    renameError = null
                },
                onSave = {
                    if (!renamePending && canSaveChatTitle(renameTitle, selected.title)) {
                        val submitted = renameTitle.trim()
                        val key = renameKey ?: UUID.randomUUID().toString()
                        renameKey = key
                        renamePending = true
                        renameError = null
                        scope.launch {
                            try {
                                when (val result = chat.renameChat(selected.id, submitted, key)) {
                                    is ChatRenameResult.Renamed -> {
                                        chatRows = chatRows.map { if (it.id == selected.id) it.copy(title = result.title) else it }
                                        renameFor = null
                                    }
                                    ChatRenameResult.Unavailable -> {
                                        renameKey = null
                                        renameError = "This server couldn’t open that chat for renaming."
                                    }
                                    ChatRenameResult.Rejected -> {
                                        renameKey = null
                                        renameError = "Hermes couldn’t save this title. Try another title or reopen the chat list."
                                    }
                                    ChatRenameResult.Unconfirmed -> renameError = "Title change not confirmed. Check the chat list if the connection changed."
                                }
                            } finally {
                                renamePending = false
                            }
                        }
                    }
                },
                onCancel = dismiss,
            )
        }
    }
    val deleteChat = deleteFor
    if (deleteChat != null) {
        BackHandler(onBack = { deleteFor = null })
        KargaScrim(onDismiss = { deleteFor = null })
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            KargaDeleteChatDialog(
                title = deleteChat.title,
                onConfirm = {
                    deleteFor = null
                    scope.launch {
                        // BL-24: the controller leaves a chat on screen that was deleted; the list is read again. A chat Hermes
                        // is still in, a refused delete and one not confirmed change nothing here: the lines are BL-25's.
                        when (chat.deleteChat(deleteChat.id)) {
                            ChatDeleteResult.Deleted -> chatRows = chat.chats()
                            ChatDeleteResult.Busy, ChatDeleteResult.Rejected, ChatDeleteResult.Unconfirmed -> Unit
                        }
                    }
                },
                onCancel = { deleteFor = null },
            )
        }
    }
}
