package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaDialogHost
import com.karga.android.ui.karga.kit.KargaDrawerMotion
import com.karga.android.ui.karga.kit.KargaPage
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSheetHost
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
 * BL-26: what the search shows for [query]: the chats [loaded] whose title holds it, in their order, then the server's
 * [matches] that are not among them. A match of the server's is not filtered again by the app's own rule (the gateway
 * searches title and id, and without punctuation: "an94" finds "AN-94"), and each chat is shown once by id. A match
 * the loaded rows know keeps what they know of it, its pin.
 */
internal fun searchResults(loaded: List<ChatSummary>, matches: List<ChatSummary>, query: String): List<ChatSummary> {
    val shown = filterChats(loaded, query)
    val ids = shown.asSequence().map { it.id }.toHashSet()
    val known = loaded.asSequence().associateBy { it.id }
    return shown + matches.mapNotNull { match ->
        if (ids.add(match.id)) known[match.id] ?: match else null
    }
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
    onQuitDemo: () -> Unit,
    /** Flows 37–43: the bots; null draws the drawer as before bots. */
    bots: KargaBotsUi? = null,
    onSwitchBot: (String) -> Unit,
    onBotMenu: (String) -> Unit,
    /** BL-25: the connection as the chat shows it. The footer names it; without it the list's line comes after 2 s, not the read's 15. */
    connection: ConnectionNote = ConnectionNote.Online,
    /** BL-25: a result of the chat actions that comes when neither the drawer nor the search is open, said over the chat. */
    onToast: (String?) -> Unit,
    /** The actions of the chat on screen are asked for, from the top bar. */
    options: Boolean = false,
    onOptions: (Boolean) -> Unit = {},
    /** Opens how full the chat on screen is (F21). */
    onContext: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tell by rememberUpdatedState(onToast)
    // F17, F37.04: the chats of each bot on each server are kept for as long as the route lives, shown as they were
    // read on every opening and on a switch of bots, and read behind; BL-25: a list that could not be read says so
    // and drops nothing. The rules are [KargaChatList]'s.
    val lists = remember { KargaChatList(scope) { tell(it) } }
    val list = KargaChatList.Key(bots?.server, bots?.active)
    // F17.03–05: titles are display labels, not the identity of a stored chat.
    var searching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    // BL-25: a line said while neither is open goes to the chat instead
    SideEffect { lists.open = drawer || searching }
    // BL-25: each request of a listing is asked for the bot on screen at that moment, so a read must not go on past a
    // switch of bots: the reads of every other list are cancelled the moment the key changes, the drawer open or closed
    LaunchedEffect(list) { lists.show(list) }
    // the drawer's chat list is read each time the drawer opens (F17), behind the one kept from before
    LaunchedEffect(drawer, list) {
        if (drawer) lists.read(list) { chat.chats() }
    }
    // BL-25: back Online with the drawer or the search open, the list is read again by itself; a read under way is left to answer
    LaunchedEffect(connection) {
        if (connection == ConnectionNote.Online && (drawer || searching)) lists.read(list) { chat.chats() }
    }
    // BL-26: the server is asked for the query on screen after a pause in typing, and its matches are kept beside the
    // list; a search closed forgets them. The rules are [KargaChatList.search]'s.
    LaunchedEffect(searching, searchQuery) {
        lists.search(list, if (searching) searchQuery else null) { chat.searchChats(it) }
    }
    // BL-25: without a connection the person does not wait for the read's 15 s: not Online for 2 s with the drawer or
    // the search open, and the line is there
    var offline by remember { mutableStateOf(false) }
    LaunchedEffect(connection, drawer || searching) {
        if ((drawer || searching) && connection != ConnectionNote.Online) {
            delay(OFFLINE_LINE_MS)
            offline = true
        } else {
            offline = false
        }
    }
    var actionsFor by remember { mutableStateOf<ChatSummary?>(null) }
    var renameFor by remember { mutableStateOf<ChatSummary?>(null) }
    var renameTitle by remember { mutableStateOf("") }
    var renamePending by remember { mutableStateOf(false) }
    var renameError by remember { mutableStateOf<String?>(null) }
    var renameKey by remember { mutableStateOf<String?>(null) }
    var deleteFor by remember { mutableStateOf<ChatSummary?>(null) }
    var branchInFlight by remember { mutableStateOf(false) }
    val branchKeys = remember(chat) { mutableMapOf<String, String>() }
    var pinInFlight by remember { mutableStateOf(false) }
    val pinKeys = remember(chat) { mutableMapOf<String, String>() }
    // BL-25: the list's state is read where it is drawn, inside the drawer's and the search's own scopes, and when a row's
    // actions are asked for: a value taken in this scope would stay behind the list
    fun retryList() = lists.read(list) { chat.chats() }
    // BL-26: a chat is looked up where its actions are asked for: the drawer's rows, or the search's results, which hold
    // the server's matches too
    fun chatActions(rows: List<ChatSummary>, id: String) {
        actionsFor = rows.firstOrNull { it.id == id }
    }
    // K34: Export. Hermes renders the redacted Markdown; nothing is written until the user picks a
    // destination in the system Save dialog. The rendered text is held only until that choice.
    var pendingExport by remember { mutableStateOf<ChatExportResult.Rendered?>(null) }
    val saveExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val rendered = pendingExport
        pendingExport = null
        if (uri == null || rendered == null) return@rememberLauncherForActivityResult // cancelled: write nothing
        scope.launch {
            val saved = try {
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
            lists.say(saved)
        }
    }
    // several chats at once: chosen in the drawer or in the search, whichever is open, and forgotten when it closes
    val selection = remember { KargaSelection() }
    val bulk = remember(chat) { KargaBulkActions(chat, lists, scope) }
    var bulkDelete by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(drawer, searching, list) { selection.end() }
    fun selecting(rows: List<ChatSummary>): KargaSelecting {
        val chosen = rows.filter { selection.ids?.contains(it.id) == true }
        val unpin = chosen.isNotEmpty() && chosen.all { it.pin?.pinned == true }
        return KargaSelecting(
            onStart = selection::start,
            onToggle = selection::toggle,
            onToggleAll = selection::toggleAll,
            onDone = selection::end,
            unpin = unpin,
            onPin = {
                selection.end()
                bulk.pin(list, chosen, !unpin)
            },
            onDelete = { bulkDelete = chosen.map { it.id } },
        )
    }
    // the chat on screen is looked up as its actions open: a chat begun a minute ago may not be in the list kept
    LaunchedEffect(options, list) {
        if (options) lists.read(list) { chat.chats() }
    }
    if (drawer) {
        BackHandler(onBack = { if (selection.on) selection.end() else onDrawer(false) })
        KargaScrim(onDismiss = { onDrawer(false) })
    }
    KargaDrawerMotion(visible = drawer) {
        val chatRows = lists.rows(list).orEmpty()
        val listLine = lists.line(list, offline)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
            KargaDrawer(
                sections = chatSections(chatRows, System.currentTimeMillis() / 1000.0),
                // BL-25: placeholders only where nothing was read and no line stands in their place
                loading = lists.rows(list) == null && listLine == null,
                openId = openId,
                host = serverHost,
                // K58: with no server there is no connection for the footer's status line to report
                hostStatus = when {
                    bots != null && demo != null -> bots.active
                    bots != null -> KargaBotsCopy.footer(bots.active, topBarStatusLabel(connection))
                    // BL-25: the footer names the connection as the top bar does, with one bot as with several
                    demo == null -> KargaBotsCopy.footer("karga", topBarStatusLabel(connection))
                    else -> null
                },
                // BL-25: the dot as the top bar draws it; the demo's stays neutral (K58)
                hostDot = if (demo != null) com.karga.android.theme.KargaTokenColors.iconSecondary else topBarStatusDot(connection),
                bots = bots,
                listLine = listLine,
                onRetryList = ::retryList,
                selected = selection.among(chatRows.map { it.id }),
                selecting = selecting(chatRows),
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
                onChatActions = { id -> chatActions(chatRows, id) },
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
        BackHandler(onBack = { if (selection.on) selection.end() else searching = false })
        val chatRows = lists.rows(list).orEmpty()
        // BL-26: the loaded matches first, then the server's that are not among them, read here where they are drawn
        val results = searchResults(chatRows, lists.matches(list, searchQuery).orEmpty(), searchQuery)
        KargaChatSearch(
            query = searchQuery,
            results = results.map { KargaChatSearchResult(it.id, it.title) },
            openId = openId,
            onOpen = { id ->
                chat.openChat(id)
                searching = false
            },
            onActions = { id -> chatActions(results, id) },
            onQueryChange = { searchQuery = it },
            onBack = { searching = false },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            listLine = lists.line(list, offline),
            onRetryList = ::retryList,
            chosen = selection.among(results.map { it.id }),
            selecting = selecting(results),
        )
    }
    // BL-25: the drawer's and the search's one transient line ([KargaChatList.say])
    if (searching || drawer) {
        lists.said?.let { message ->
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                KargaToast(message = message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
    // the chat on screen: its row in the list, or its id alone until the list has it; none for a chat not stored yet
    val onScreen = openId?.let { id -> lists.rows(list)?.firstOrNull { it.id == id } ?: ChatSummary(id, "", 0.0) }
    fun closeActions() {
        actionsFor = null
        onOptions(false)
    }
    KargaSheetHost(target = actionsFor ?: (onScreen ?: NOT_STORED).takeIf { options }, onDismiss = ::closeActions) { actionChat ->
        val here = actionsFor == null
        KargaChatActionsSheet(
            stored = actionChat !== NOT_STORED,
            onNewChat = if (here) ({ closeActions(); chat.newChat() }) else null,
            onContext = if (here) ({ closeActions(); onContext() }) else null,
            onSelect = if (here) null else ({ closeActions(); selection.start(actionChat.id) }),
            subtitle = actionChat.title,
            pinned = actionChat.pin?.pinned == true,
            onRename = {
                renameFor = actionChat
                renameTitle = actionChat.title
                renameError = null
                renameKey = null
                closeActions()
            },
            onPin = {
                closeActions()
                if (!pinInFlight) {
                    pinInFlight = true
                    val target = actionChat.pin?.pinned != true
                    lists.say(KargaChatsCopy.PIN_PENDING, pending = true)
                    // A retry after an unconfirmed result replays the same write against the same snapshot.
                    val key = pinKeys.getOrPut(actionChat.id) { UUID.randomUUID().toString() }
                    scope.launch {
                        try {
                            val result = chat.setPinned(actionChat, target, key)
                            if (result !is ChatPinResult.Unconfirmed) pinKeys.remove(actionChat.id)
                            lists.say(when (result) {
                                is ChatPinResult.Confirmed -> if (target) KargaChatsCopy.PIN_PINNED else KargaChatsCopy.PIN_UNPINNED
                                ChatPinResult.Unavailable -> KargaChatsCopy.PIN_UNSUPPORTED
                                ChatPinResult.Rejected -> KargaChatsCopy.PIN_REJECTED
                                ChatPinResult.Unconfirmed -> KargaChatsCopy.PIN_UNCONFIRMED
                            })
                            // Only a confirmed write moves the row; the open chat and draft are untouched.
                            if (result is ChatPinResult.Confirmed) {
                                lists.amend(list) { rows -> rows.map { if (it.id == actionChat.id) it.copy(pin = result.state) else it } }
                            }
                        } finally {
                            pinInFlight = false
                            lists.endPending()
                        }
                    }
                }
            },
            onBranch = {
                closeActions()
                if (!branchInFlight) {
                    branchInFlight = true
                    lists.say(KargaChatsCopy.BRANCH_PENDING, pending = true)
                    val key = branchKeys.getOrPut(actionChat.id) { UUID.randomUUID().toString() }
                    scope.launch {
                        try {
                            val result = chat.branchChat(actionChat.id, key)
                            if (result != ChatBranchResult.Unconfirmed) branchKeys.remove(actionChat.id)
                            lists.say(when (result) {
                                is ChatBranchResult.Created -> KargaChatsCopy.BRANCH_CREATED
                                ChatBranchResult.Unsupported -> KargaChatsCopy.BRANCH_UNSUPPORTED
                                ChatBranchResult.Rejected -> KargaChatsCopy.BRANCH_REJECTED
                                ChatBranchResult.Unconfirmed -> KargaChatsCopy.BRANCH_UNCONFIRMED
                            })
                            // BL-25: through the same road as every read: one under way began before the write, so it is
                            // dropped and the list is read once more. A read that failed keeps the list as it is.
                            if (result is ChatBranchResult.Created) {
                                lists.reread(list) { chat.chats() }.join()
                                val branch = lists.rows(list)?.firstOrNull { it.id == result.storedId }
                                if (branch != null && filterChats(listOf(branch), searchQuery).isEmpty()) searchQuery = ""
                            }
                        } finally {
                            branchInFlight = false
                            lists.endPending()
                        }
                    }
                }
            },
            onExport = {
                closeActions()
                // K34: Hermes renders; the phone only writes after the user picks a destination.
                scope.launch {
                    lists.say(KargaChatsCopy.EXPORT_PENDING, pending = true)
                    val result = chat.exportChat(actionChat)
                    when (result) {
                        is ChatExportResult.Rendered -> {
                            pendingExport = result
                            saveExport.launch(result.filename)
                            // BL-25: the line ends without a result; the save's own line follows the Save dialog
                            lists.endPending()
                        }
                        ChatExportResult.Unavailable -> lists.say(KargaChatsCopy.EXPORT_UNSUPPORTED)
                        ChatExportResult.Rejected -> lists.say(KargaChatsCopy.EXPORT_REJECTED)
                        ChatExportResult.Unconfirmed -> lists.say(KargaChatsCopy.EXPORT_UNCONFIRMED)
                    }
                }
            },
            onDelete = {
                deleteFor = actionChat
                closeActions()
            },
            onClose = ::closeActions,
        )
    }
    val dismissRename = { if (!renamePending) renameFor = null }
    KargaSheetHost(target = renameFor, onDismiss = dismissRename) { selected ->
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
                                    lists.amend(list) { rows -> rows.map { if (it.id == selected.id) it.copy(title = result.title) else it } }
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
            onCancel = dismissRename,
        )
    }
    KargaDialogHost(target = deleteFor, onDismiss = { deleteFor = null }) { deleteChat ->
        KargaDeleteChatDialog(
            title = deleteChat.title,
            server = bots?.server?.takeIf { it.isNotBlank() } ?: "this server",
            onConfirm = {
                deleteFor = null
                scope.launch {
                    when (val result = chat.deleteChat(deleteChat.id)) {
                        // BL-24: the controller leaves a chat on screen that was deleted. BL-25: the row goes at once, the
                        // list is read once more past any read begun before the delete, and the line says so.
                        ChatDeleteResult.Deleted -> {
                            lists.amend(list) { rows -> rows.filterNot { it.id == deleteChat.id } }
                            lists.reread(list) { chat.chats() }
                            lists.say(KargaChatsCopy.DELETE_DELETED)
                        }
                        // BL-25: a delete that did not happen changes nothing, and says why
                        ChatDeleteResult.Busy -> lists.say(KargaChatsCopy.DELETE_BUSY)
                        ChatDeleteResult.Rejected -> lists.say(KargaChatsCopy.DELETE_REJECTED)
                        ChatDeleteResult.Unconfirmed -> lists.say(KargaChatsCopy.DELETE_UNCONFIRMED)
                    }
                }
            },
            onCancel = { deleteFor = null },
        )
    }
    KargaDialogHost(target = bulkDelete, onDismiss = { bulkDelete = null }) { ids ->
        KargaDialog(
            title = KargaSelectCopy.deleteTitle(ids.size),
            body = KargaSelectCopy.deleteBody(ids.size, bots?.server?.takeIf { it.isNotBlank() } ?: "this server"),
            confirmLabel = KargaChatsCopy.DELETE,
            confirmDanger = true,
            onConfirm = {
                bulkDelete = null
                selection.end()
                bulk.delete(list, ids)
            },
            cancelLabel = KargaChatsCopy.CANCEL,
            onCancel = { bulkDelete = null },
        )
    }
}

/** The chat on screen before the server has it: its first message is on the way, and there is nothing to act on by id. */
private val NOT_STORED = ChatSummary("", "", 0.0)

/** What the chosen chats are asked for (pin, delete), one write after another, with one line for all of them. */
internal class KargaBulkActions(
    private val chat: TypedChatController,
    private val lists: KargaChatList,
    private val scope: kotlinx.coroutines.CoroutineScope,
) {
    private var running = false

    fun pin(list: KargaChatList.Key, chats: List<ChatSummary>, pin: Boolean) = run {
        lists.say(KargaSelectCopy.pinning(pin), pending = true)
        val result = pinChats(
            chats, pin,
            write = { chat.setPinned(it, pin, UUID.randomUUID().toString()) },
            onPinned = { id, state -> lists.amend(list) { rows -> rows.map { if (it.id == id) it.copy(pin = state) else it } } },
        )
        KargaSelectCopy.pinned(pin, result)
    }

    fun delete(list: KargaChatList.Key, ids: List<String>) = run {
        val result = deleteChats(
            ids,
            delete = chat::deleteChat,
            onProgress = { done, of -> lists.say(KargaSelectCopy.deleting(done, of), pending = true) },
            onDeleted = { id -> lists.amend(list) { rows -> rows.filterNot { it.id == id } } },
        )
        // one read after the last write, past any that began before it
        lists.reread(list) { chat.chats() }
        KargaSelectCopy.deleted(result)
    }

    private fun run(work: suspend () -> String) {
        if (running) return
        running = true
        scope.launch {
            try {
                lists.say(work())
            } finally {
                running = false
                lists.endPending()
            }
        }
    }
}

/** BL-25: how long the drawer or the search is open without a connection before the list's line is there. */
private const val OFFLINE_LINE_MS = 2_000L
