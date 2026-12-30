package com.karga.android.ui.karga.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import com.karga.android.net.DeliveryMode
import com.karga.android.net.NotificationsHttp
import com.karga.android.net.ServerNotifications
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.PaintTiming
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.karga.demo.KargaDemoCopy
import com.karga.android.ui.karga.demo.KargaDemoSheet
import com.karga.android.ui.onboarding.OnboardingFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.StateFlow

/** Copy the route shows for values the pairing does not carry (requests §5). */
internal object KargaRouteCopy {
    const val NOT_SHARED = "Not shared"
    const val COPIED = "Copied"
    /** Settings and Servers show the paired address; there is no server name yet (requests §5). */
    const val PAIRED = "Paired"
    const val ON = "On"
    const val OFF = "Off"
    const val VERSION_LABEL = "Version"
}

/**
 * The Karga chat after pairing (todo #38, #63). The chat and the composer come from the live host; without
 * dictation the typed chat shows alone (Flow 5).
 *
 * This function keeps only what the surfaces share — the chat on screen, the toast over the chat, and the switches
 * of the pages the drawer opens — and each surface owns the rest of its state in its own file:
 * [KargaChatStage] (the screen, attachments, the model and context sheets), [KargaChatsHost] (drawer, search, chat
 * actions), [KargaCapabilitiesHost], [KargaAutomationsHost], [KargaChatSettingsHost] and [KargaShare] (what another app
 * shared).
 *
 * The surfaces are always composed, never only while open, so a state lives exactly as long as it did when it was
 * declared in one function: a saveable survives the activity recreate a theme change triggers (K40).
 *
 * Why it is split: ART compiles no method of 16,383 or more code units (`Compiler::IsPathologicalCase`) and logs
 * "Method exceeds compiler instruction limit"; the method then runs interpreted. One function holding all of this
 * grew past the limit (23,384 units on 2026-11-25). `scripts/qa-karga-dex.py` checks a built APK against it.
 */
@Composable
internal fun KargaChatRoute(
    karga: KargaLiveChat,
    dictationOn: Boolean,
    /** The paired server address, shown in the drawer, Settings and Servers. */
    serverHost: String,
    /** The profile the chat's sessions bind to, named by the model sheet and its default dialog. */
    serverProfile: String = com.karga.android.net.ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
    /** Files Hermes sends (`MEDIA:` tags), delivered through the server's media relay. */
    media: com.karga.android.domain.MediaDelivery? = null,
    mediaScope: kotlinx.coroutines.CoroutineScope = kotlinx.coroutines.MainScope(),
    /** Flow 25: this phone's dictation choices, the server's speech report and Test speech. */
    dictationPort: KargaDictationPort = KargaDictationPort.None,
    /** Flow 27: the paired servers, switching, unpairing and pairing another. */
    serversPort: KargaServersPort = KargaServersPort.None,
    /** F25.02 "Check again": refetches the server's dictation config; true when dictation is on afterwards. */
    onCheckDictation: suspend () -> Boolean,
    /** K44: the paired server's notification choice and this phone's delivery, as the runtime last reported them. Null = none: the row only reports. */
    serverNotifications: kotlinx.coroutines.flow.StateFlow<com.karga.android.net.ServerNotifications?>? = null,
    delivery: kotlinx.coroutines.flow.StateFlow<com.karga.android.net.DeliveryMode>? = null,
    /** K44: how many test wakes (F30.16) this process has received; the test flow waits on the next one. */
    testNotifications: kotlinx.coroutines.flow.StateFlow<Long>? = null,
    /** K44 (F30.15): asks the server for one test wake. */
    onSendTestNotification: suspend () -> com.karga.android.net.NotificationsHttp.TestResult,
    /** K44 (F30.14): the phone asks its server to register it again. */
    onRegisterThisPhoneAgain: () -> Unit,
    modifier: Modifier = Modifier,
    /** K58: the demo, when this chat runs over a ready-made conversation with no server. Null for a paired server. */
    demo: DemoChat? = null,
    onQuitDemo: () -> Unit,
    /** The demo's sheet sent the user to real pairing, at the camera (F01.03) or the paste screen (F02.02). */
    onPair: (OnboardingFlow.Stage) -> Unit,
    /** Flows 37–43: the bots of the server (or the demo's); [KargaBotsPort.None] draws the screens as before bots. */
    bots: KargaBotsPort = KargaBotsPort.None,
    /** BL-14: the chat a tapped notice opens, until this route opens it; null when none waits. */
    noticeOpen: kotlinx.coroutines.flow.StateFlow<com.karga.android.notify.NoticeOpen?>? = null,
    /** BL-14: the request was taken, or dropped: nothing opens again from it, whatever composes next. */
    onNoticeOpened: (com.karga.android.notify.NoticeOpen) -> Unit,
    /**
     * BL-30: the chat screen's speed, told of its frames here ([KargaPaintFrame]); the lines are read by
     * `scripts/bench-karga-device.py`. Null for the demo, the previews and the tests, which write none.
     */
    paint: PaintTiming? = null,
) {
    val state by karga.chat.state.collectAsState()
    val ui by karga.host.ui.collectAsState()
    // the stored chat's earlier turns, once, when the chat opens (F06, after a restart)
    LaunchedEffect(Unit) { karga.chat.loadHistory() }
    // the chat on screen, so the stage reads each chat's model, level and goal again: the controller's own (BL-10), the
    // chat being opened from the moment it is asked for and the one before again when it could not be, null on a new chat
    val openId = state.openId
    // BL-24: the chat on screen for the chat list, the drawer's and the search's mark: the controller's own while there
    // is one, else the port's stored chat (a chat a launch restored, or one this phone's first message started). The
    // stage keeps [openId]: a new chat is not read again when its first message gives it an id
    val shown by karga.chat.chatOnScreen.collectAsState()
    // a word raised over the chat (Copied, a saved secret, a refused model switch). The chat screen draws it, beneath
    // every page; the Servers surfaces raise theirs here too.
    var toast by remember { mutableStateOf<String?>(null) }
    // the connection as the chat shows it (todo #134), read as a flow once per route
    val connectionFlow = remember(karga) { karga.chat.connection() }
    val connection by connectionFlow.collectAsState(initial = ConnectionNote.Online)
    // Flow 17 (drawer), Flow 22 (Automations), Flow 23 (Capabilities) and Flow 24 (Settings) open over the chat. The
    // drawer is the way into the last three, so their switches live here; the surfaces own everything else.
    var drawer by rememberSaveable { mutableStateOf(false) }
    var automationsOpen by rememberSaveable { mutableStateOf(false) }
    var capabilitiesOpen by rememberSaveable { mutableStateOf(false) }
    // the Capabilities tab: the drawer's entry resets it to Skills
    var capTab by rememberSaveable { mutableStateOf(0) }
    // Saveable: a recreate (the user picking a theme, K40, or the phone's own theme toggle) must not throw the
    // user out of Settings or Servers and back onto the chat.
    var settings by rememberSaveable { mutableStateOf(false) }
    // Flows 37–43: the bots, the bot menu and Settings › Bots
    val botsUi by bots.ui.collectAsState()
    var botMenu by rememberSaveable { mutableStateOf<String?>(null) }
    var botsPage by rememberSaveable { mutableStateOf(false) }
    val switcher = remember(bots, karga) { KargaBotSwitcher(bots, karga.chat) }
    // BL-14: counts the chats a tapped notice opened; the stage's sheets close on each
    var sheetsClose by remember { mutableIntStateOf(0) }
    // the actions of the chat on screen (the top bar's right side), and how often its context was asked for from there
    var chatOptions by remember { mutableStateOf(false) }
    var contextAsked by remember { mutableIntStateOf(0) }
    // BL-14, BL-20: the drawer and the pages over the chat close when a tapped notice opens its chat, or a share is taken
    fun closeOverlays() {
        drawer = false
        automationsOpen = false
        capabilitiesOpen = false
        settings = false
        botMenu = null
        botsPage = false
        chatOptions = false
        sheetsClose++
    }
    fun switchBot(name: String, ui: KargaBotsUi? = botsUi) {
        if (ui != null && name != ui.active) {
            // F39.03: a bot that needs you opens at its request, over the chat; any other switch keeps the drawer
            // open on the bot's chats (F38.03)
            val needsYou = ui.all.firstOrNull { it.name == name }?.mark == com.karga.android.net.BotMark.NeedsYou
            switcher.switchTo(name)
            if (needsYou) drawer = false
        }
    }
    if (noticeOpen != null) {
        // BL-14: a request that waits is dropped when the person opens a chat themselves meanwhile: it was never theirs
        // to overtake. The chat on screen, as the controller last said it; a notice's own open sets it itself below, and
        // the chat a launch restores opens no chat id.
        var openIdSeen by remember { mutableStateOf(openId) }
        // BL-14: a tapped notice opens what it announced. The request waits for what it needs — the bot on screen, and
        // the roster when it names a bot — and is taken once: over a reply that runs elsewhere, as a switch of bots
        // does; the chat on screen already is not read again; the drawer and the pages over the chat close. A bot the
        // roster does not have goes with no effect.
        LaunchedEffect(noticeOpen, bots) {
            kotlinx.coroutines.flow.combine(noticeOpen, bots.ui) { request, ui -> request to ui }.collect { (request, ui) ->
                if (request == null || ui == null) return@collect
                if (request.bot != null && !ui.rosterKnown) return@collect
                onNoticeOpened(request)
                val bot = request.bot ?: ui.defaultName
                if (ui.all.none { it.name == bot }) return@collect
                closeOverlays()
                if (bot != ui.active) switchBot(bot, ui)
                val id = request.storedId
                if (id != null && !(bot == ui.active && karga.chat.shows(id))) karga.chat.openChat(id)
                // the chat on screen is this open's doing, not the person's: nothing waits to be dropped by it
                openIdSeen = karga.chat.state.value.openId
            }
        }
        LaunchedEffect(openId) {
            if (openIdSeen != openId) {
                openIdSeen = openId
                noticeOpen.value?.let(onNoticeOpened)
            }
        }
    }
    // BL-20: what another app shared stands in the composer. For a paired server alone: the demo's route leaves it
    // waiting, and a share offered before pairing is taken by the paired route composed later. It waits while a
    // tapped notice has yet to open its chat, which is a state of its own.
    if (demo == null) KargaShare(karga.chat, notice = noticeOpen, onTaken = ::closeOverlays)
    val botsLine = botsUi?.let { ui ->
        when {
            demo != null -> KargaBotsCopy.topBar(KargaDemoCopy.STATUS, ui.active)
            connection == ConnectionNote.Online -> KargaBotsCopy.topBar(ui.server, ui.active)
            else -> KargaBotsCopy.topBar(topBarStatusLabel(connection), ui.active)
        }
    }
    // BL-23: the dictation sheets and the microphone question name the server: as the bots name it, else by its
    // paired address. The demo has no server to name
    val serverName = if (demo == null) botsUi?.server?.takeIf { it.isNotBlank() } ?: serverHost else null
    Box(Modifier.fillMaxSize()) {
        KargaPaintFrame(if (demo == null) paint else null, state.turns.size, state.loadingChat)
        KargaChatStage(
            karga = karga,
            state = state,
            ui = ui,
            connection = connection,
            dictationOn = dictationOn,
            serverHost = serverHost,
            serverName = serverName,
            serverProfile = botsUi?.active ?: serverProfile,
            defaultBot = botsUi?.defaultName,
            media = media,
            mediaScope = mediaScope,
            openId = openId,
            toast = toast,
            onToast = { toast = it },
            onMenu = { drawer = true },
            // K58: the demo's status line reads "Demo", never "Online" (V, 2026-11-26)
            statusLabel = botsLine ?: demo?.let { KargaDemoCopy.STATUS },
            menuBadge = botsUi?.otherNeedsYou == true,
            neutralDot = botsUi?.activeRow?.running == false,
            greeting = botsUi?.takeIf { it.several }?.let { KargaBotsCopy.newChatHeadline(it.active) },
            demo = demo,
            modifier = modifier,
            sheetsClose = sheetsClose,
            onChatOptions = { chatOptions = true }.takeIf { shown != null || state.turns.isNotEmpty() },
            contextAsked = contextAsked,
        )
        KargaChatsHost(
            chat = karga.chat,
            drawer = drawer,
            onDrawer = { drawer = it },
            openId = shown,
            serverHost = serverHost,
            onOpenAutomations = { automationsOpen = true },
            onOpenCapabilities = {
                capabilitiesOpen = true
                capTab = 0
            },
            onOpenSettings = { settings = true },
            demo = demo,
            onQuitDemo = onQuitDemo,
            bots = botsUi,
            onSwitchBot = { name ->
                bots.refresh()
                switchBot(name)
            },
            onBotMenu = { botMenu = it },
            connection = connection,
            // BL-25: a result of the chat actions that comes with the drawer and the search closed
            onToast = { toast = it },
            options = chatOptions,
            onOptions = { chatOptions = it },
            onContext = { contextAsked++ },
        )
        KargaCapabilitiesHost(
            chat = karga.chat,
            open = capabilitiesOpen,
            onOpen = { capabilitiesOpen = it },
            tab = capTab,
            onTab = { capTab = it },
            profile = botsUi?.active ?: serverProfile,
        )
        KargaAutomationsHost(
            chat = karga.chat,
            open = automationsOpen,
            onOpen = { automationsOpen = it },
            connection = connection,
            bot = botsUi?.active ?: serverProfile,
        )
        KargaChatSettingsHost(
            chat = karga.chat,
            settings = settings,
            onSettings = { settings = it },
            serverHost = serverHost,
            dictationOn = dictationOn,
            dictationPort = dictationPort,
            serversPort = serversPort,
            onCheckDictation = onCheckDictation,
            serverNotifications = serverNotifications,
            delivery = delivery,
            testNotifications = testNotifications,
            onSendTestNotification = onSendTestNotification,
            onRegisterThisPhoneAgain = onRegisterThisPhoneAgain,
            toast = toast,
            onToast = { toast = it },
            botsCount = botsUi?.all?.size,
            onBots = { botsPage = true },
            // karga-dev #27: the recent models are the bot on screen's own; the default bot keeps the list it had
            recentBot = botsUi?.let { ui -> ui.active.takeUnless { it == ui.defaultName } },
        )
        KargaBotsHost(
            bots = bots,
            ui = botsUi,
            menuFor = botMenu,
            onMenuFor = { botMenu = it },
            settingsOpen = botsPage,
            onSettingsOpen = { botsPage = it },
            turnCount = state.turns.size,
            onSwitch = { switchBot(it) },
            onReturn = { name -> switcher.returnTo(name) },
            onDemoChange = { demo?.ask() },
        )
    }
    // K58: the call-to-action sheet, raised by every change the demo cannot make (DemoChat.ask)
    if (demo != null) {
        val sheet by demo.sheet.collectAsState()
        if (sheet) {
            KargaDemoSheet(
                onScan = {
                    demo.dismissSheet()
                    onPair(OnboardingFlow.Stage.CAMERA)
                },
                onPaste = {
                    demo.dismissSheet()
                    onPair(OnboardingFlow.Stage.PASTE)
                },
                onDismiss = demo::dismissSheet,
            )
        }
    }
}

/**
 * BL-30: the chat screen's frames to [PaintTiming]. The screen's first frame is the composer's
 * ([PaintTiming.frame] ends it there), and one is answered after each frame the timing asked for ([PaintTiming.wanted]
 * moves when a measure's content is on screen). The time is taken after the frame that holds the content —
 * `withFrameNanos` resumes on the next one — never at composition. Nothing asks for a frame while nothing waits, so
 * nothing stays behind. Null composes nothing: the demo, the previews and the tests write no lines.
 */
@Composable
private fun KargaPaintFrame(paint: PaintTiming?, turns: Int, loading: Boolean) {
    if (paint == null) return
    val wanted by paint.wanted.collectAsState()
    DisposableEffect(paint) {
        val here = paint.screenHere()
        onDispose { paint.screenGone(here) }
    }
    LaunchedEffect(paint, wanted) {
        withFrameNanos { paint.frame(wanted, turns, loading) }
    }
}
