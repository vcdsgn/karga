package com.karga.android.ui.karga.chat

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaDialogHost
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.karga.android.BuildConfig
import com.karga.android.R
import com.karga.android.net.DeliveryMode
import com.karga.android.net.NotificationsHttp
import com.karga.android.net.ServerNotifications
import com.karga.android.net.SttSettings
import com.karga.android.theme.KargaThemeMode
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaPage
import com.karga.android.ui.karga.kit.KargaSheetHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The approval mode for the Approvals row (Figma F24). Hermes reads its off as false. Null when there is no value,
 * so the row shows no value rather than a guess.
 */
internal fun approvalModeLabel(raw: String?): String? = when (raw?.trim()?.lowercase()) {
    null, "" -> null
    "manual" -> "Manual"
    "smart" -> "Smart"
    "off", "false" -> "Off"
    else -> raw.trim()
}

/**
 * Settings (Flow 24) and everything that opens from it: the approvals mode (K42), the theme (K40), the dictation
 * pages (Flow 25), the notifications pages and sheets (K44) and the Servers surfaces (Flow 27). The drawer opens
 * Settings. This function is always composed by [KargaChatRoute] — the Servers surfaces open from pairing as well
 * as from Settings, not only while Settings is on screen — so its saveable state survives the recreate a theme
 * change triggers.
 */
@Composable
internal fun KargaChatSettingsHost(
    chat: TypedChatController,
    /** Flow 24: Settings is open over the chat. */
    settings: Boolean,
    onSettings: (Boolean) -> Unit,
    /** The paired server address, shown in Settings, Servers and the sheets here. */
    serverHost: String,
    dictationOn: Boolean,
    /** Flow 25: this phone's dictation choices, the server's speech report and Test speech. */
    dictationPort: KargaDictationPort,
    /** Flow 27: the paired servers, switching, unpairing and pairing another. */
    serversPort: KargaServersPort,
    /** F25.02 "Check again": refetches the server's dictation config; true when dictation is on afterwards. */
    onCheckDictation: suspend () -> Boolean,
    /** K44: the paired server's notification choice and this phone's delivery, as the runtime last reported them. Null = none: the row only reports. */
    serverNotifications: StateFlow<ServerNotifications?>?,
    delivery: StateFlow<DeliveryMode>?,
    /** K44: how many test wakes (F30.16) this process has received; the test flow waits on the next one. */
    testNotifications: StateFlow<Long>?,
    /** K44 (F30.15): asks the server for one test wake. */
    onSendTestNotification: suspend () -> NotificationsHttp.TestResult,
    /** K44 (F30.14): the phone asks its server to register it again. */
    onRegisterThisPhoneAgain: () -> Unit,
    /** A word raised over the chat; the Servers surfaces raise theirs there. */
    toast: String?,
    onToast: (String?) -> Unit,
    /** F24.02 (A8): the number of bots, and Settings › Bots; null hides the row (the demo has no Settings). */
    botsCount: Int? = null,
    onBots: () -> Unit,
    /** karga-dev #27: the bot whose recent models the Default model sheet offers; null is the default bot. */
    recentBot: String? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val prefs = remember { context.getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE) }
    // Flow 27 (Servers) opens over Settings; its state outlives the Settings page (it opens from pairing too).
    var serversSurface by remember { mutableStateOf<KargaServersSurface>(KargaServersSurface.Closed) }
    val pairedCount by remember(serversPort) { serversPort.servers }.collectAsState(initial = emptyList())
    // the approval mode Hermes uses, read when Settings opens (F24); null until it is read or when it cannot be
    var approvalMode by remember { mutableStateOf<String?>(null) }
    // "Not reported" only once a read has answered without a value; before that the value is loading
    var approvalRead by remember { mutableStateOf(false) }
    LaunchedEffect(settings) {
        if (settings) {
            approvalMode = approvalModeLabel(chat.setting("approvals.mode"))
            approvalRead = true
        }
    }
    // K42: the mode is settable from here. DG6 §30: the sheet only requests a change; the host confirms it, naming
    // the server and the old and new mode, and only then writes it the way Hermes Desktop does (KARGA-K42-APPROVALS).
    var approvalSheet by rememberSaveable { mutableStateOf(false) }
    // K54: the default model for new chats lives here, apart from the chat's own sheet
    var defaultModelSheet by rememberSaveable { mutableStateOf(false) }
    var defaultModelLine by remember { mutableStateOf<String?>(null) }
    var defaultModelRead by remember { mutableStateOf(false) }
    LaunchedEffect(settings) {
        if (settings) {
            defaultModelLine = defaultModelLine(chat.defaultModel(), chat.defaultReasoningEffort())
            defaultModelRead = true
        }
    }
    var approvalRequest by remember { mutableStateOf<Int?>(null) }
    var settingsToast by remember { mutableStateOf<String?>(null) }
    var dictationHowTo by remember { mutableStateOf(false) }
    var dictationDetail by remember { mutableStateOf(false) }
    var languageSheet by remember { mutableStateOf(false) }
    val sttSettings by remember(dictationPort) { dictationPort.settings }.collectAsState(initial = SttSettings())
    // K44: which notifications sheet is open (F30), null for none; the Firebase guide (F30.10) is a page over Settings.
    var notificationSheetName by rememberSaveable { mutableStateOf<String?>(null) }
    var notificationsPage by remember { mutableStateOf(false) }
    var notificationsTestLine by remember { mutableStateOf<String?>(null) }
    var notificationsGuide by rememberSaveable { mutableStateOf(false) }
    val serverNotificationsFlow = remember(serverNotifications) {
        serverNotifications ?: MutableStateFlow<ServerNotifications?>(null)
    }
    val deliveryFlow = remember(delivery) {
        delivery ?: MutableStateFlow<DeliveryMode>(DeliveryMode.Checking)
    }
    val serverNotificationsNow by serverNotificationsFlow.collectAsState()
    val deliveryNow by deliveryFlow.collectAsState()
    // re-read on every resume: returning from Android settings must update the row at once
    val notificationsAllowed = rememberNotificationsAllowed()
    val notificationState = KargaNotificationState.of(serverNotificationsNow, deliveryNow, notificationsAllowed)
    LaunchedEffect(approvalSheet) { if (approvalSheet) approvalMode = approvalModeLabel(chat.setting("approvals.mode")) }
    // -1 when the server's mode could not be read: nothing is ringed rather than a guess
    val approvalIndex = KARGA_APPROVAL_MODES.indexOfFirst { approvalModeLabel(it) == approvalMode }
    // K40: the user's theme choice. "System" until they pick one; re-read here after the recreate a change triggers.
    var themeMode by remember { mutableStateOf(KargaThemeMode.load(prefs)) }
    var themeSheet by rememberSaveable { mutableStateOf(false) }
    // K86: Hermes' gateway restarts only after a question, and Settings follows it to its end
    val restart = remember { KargaRestart(scope) }
    var restartAsked by rememberSaveable { mutableStateOf(false) }
    val settingsShown by rememberUpdatedState(settings)
    KargaPage(visible = settings) {
        BackHandler(onBack = { onSettings(false) })
        KargaSettingsScreen(toast = settingsToast, onToastExpired = { settingsToast = null },
            server = serverHost,
            status = KargaRouteCopy.PAIRED,
            onBack = { onSettings(false) },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        ) {
            KargaSettingsRows(
                notificationState = notificationState,
                onNotifications = notificationState?.let { shown ->
                    {
                        // the mode is the server's: plain states open the page that says how to change it there;
                        // the two that need this phone keep their sheets
                        when (shown) {
                            KargaNotificationState.INSTANT, KargaNotificationState.TIME_BASED, KargaNotificationState.OFF ->
                                notificationsPage = true
                            else -> notificationSheetName = shown.sheet.name
                        }
                    }
                },
                approvalMode = approvalMode,
                approvalRead = approvalRead,
                onApprovals = { approvalSheet = true },
                defaultModel = defaultModelLine,
                defaultModelRead = defaultModelRead,
                onDefaultModel = { defaultModelSheet = true },
                dictationOn = dictationOn,
                serverHost = serverHost,
                sttSettings = sttSettings,
                onCleanup = { on -> scope.launch { dictationPort.setCleanup(on) } },
                onLanguage = { languageSheet = true },
                onDictation = { dictationDetail = true },
                onDictationHowTo = { dictationHowTo = true },
                themeLabel = themeMode.label,
                onTheme = { themeSheet = true },
                serversCount = pairedCount.size.coerceAtLeast(1),
                botsCount = botsCount,
                onBots = onBots,
                onServers = {
                    onSettings(false)
                    serversSurface = KargaServersSurface.List
                },
                restarting = restart.running,
                onRestart = { restartAsked = true },
            )
        }
    }
    KargaDialogHost(visible = restartAsked, onDismiss = { restartAsked = false }) {
        KargaDialog(
            title = KargaRestartCopy.TITLE,
            body = KargaRestartCopy.body(serverHost),
            confirmLabel = KargaRestartCopy.CONFIRM,
            onConfirm = {
                restartAsked = false
                restart.begin(chat::restartHermes, chat::hermesRestartStatus) { end ->
                    // said where the person is: over Settings, or over the chat once Settings is closed
                    if (settingsShown) settingsToast = end.words(serverHost) else onToast(end.words(serverHost))
                }
            },
            cancelLabel = KargaRestartCopy.CANCEL,
            onCancel = { restartAsked = false },
        )
    }
    // K42: Approvals. The sheet requests; this confirms, naming the server and the change; the write follows.
    KargaDefaultModelSheet(
        chat = chat,
        prefs = prefs,
        open = defaultModelSheet,
        onOpen = { defaultModelSheet = it },
        onSaved = { model, effort -> defaultModelLine = defaultModelLine(model, effort) },
        onToast = onToast,
        bot = recentBot,
    )
    KargaSheetHost(visible = approvalSheet, onDismiss = { approvalSheet = false }) {
        KargaApprovalModeSheet(
            selected = approvalIndex,
            host = serverHost,
            onClose = { approvalSheet = false },
            onRequestSelect = { index ->
                approvalRequest = index
                approvalSheet = false
            },
        )
    }
    KargaSheetHost(target = approvalRequest, onDismiss = { approvalRequest = null }) { index ->
        val target = approvalModeLabel(KARGA_APPROVAL_MODES[index]).orEmpty()
        KargaNoticeSheet(
            icon = R.drawable.karga_approval_shield,
            iconCircle = KargaTokenColors.bgWarningSoft,
            iconTint = KargaTokenColors.iconWarning,
            title = KargaApprovalModeCopy.CONFIRM_TITLE,
            body = KargaApprovalModeCopy.confirmBody(serverHost, approvalMode, target),
            primaryLabel = KargaApprovalModeCopy.CHANGE,
            onPrimary = {
                scope.launch {
                    val before = approvalMode
                    settingsToast = when (chat.setApprovalMode(KARGA_APPROVAL_MODES[index])) {
                        true -> { approvalMode = target; KargaApprovalModeCopy.changed(serverHost, before, target) }
                        false -> KargaApprovalModeCopy.REFUSED
                        null -> KargaApprovalModeCopy.NO_REPLY
                    }
                    approvalRequest = null
                }
            },
            secondaryLabel = KargaSettingsCopy.CANCEL,
            onSecondary = { approvalRequest = null },
        )
    }
    // K44: the Firebase guide (F30.10) is a page over Settings; the status sheets (F30.07–17, F30.21–22) sit over both.
    KargaPage(visible = notificationsGuide) {
        BackHandler(onBack = { notificationsGuide = false })
        KargaNotificationsGuideScreen(
            server = serverHost,
            onBack = { notificationsGuide = false },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    KargaNotificationsSheetHost(
        sheet = KargaNotificationSheet.fromName(notificationSheetName),
        server = serverHost,
        notifications = serverNotificationsNow,
        attention = serverNotificationsNow?.let { KargaNotificationState.attention(it, deliveryNow) },
        onSheet = { notificationSheetName = it?.name },
        onSendTest = onSendTestNotification,
        onRegisterAgain = onRegisterThisPhoneAgain,
        onOpenAndroidSettings = { context.openNotificationSettings() },
        onOpenGuide = { notificationsGuide = true },
        testReceived = testNotifications,
    )
    // K40: Theme. The choice is applied to the activity's context at create time (MainActivity.attachBaseContext),
    // so picking one recreates the activity, exactly as the phone's own theme toggle does.
    KargaSheetHost(visible = themeSheet, onDismiss = { themeSheet = false }) {
        KargaThemeSheet(
            selected = themeMode.ordinal,
            onClose = { themeSheet = false },
            onSelect = { index ->
                val picked = KargaThemeMode.entries[index]
                val changed = picked != themeMode // read before the row is updated below
                KargaThemeMode.store(prefs, picked)
                themeMode = picked // the row shows the choice at once; the recreate applies it everywhere
                themeSheet = false
                if (changed) context.hostingActivity()?.recreate()
            },
        )
    }
    // The Notifications page: the server's mode explained, and how to change it there.
    val pageNotifications = serverNotificationsNow
    KargaPage(visible = notificationsPage && pageNotifications != null) {
        val shownNotifications = pageNotifications ?: return@KargaPage
        BackHandler(onBack = { notificationsPage = false })
        KargaNotificationsDetail(
            server = serverHost,
            notifications = shownNotifications,
            notificationsAllowed = notificationsAllowed,
            testLine = notificationsTestLine,
            onBack = { notificationsPage = false },
            onCopy = { clipboard.setText(AnnotatedString(KargaNotificationsPageCopy.COMMAND)) },
            onSendTest = if (shownNotifications.mode == com.karga.android.net.ServerNotificationMode.INSTANT) ({
                notificationsTestLine = KargaDictationCopy.CHECKING
                scope.launch {
                    notificationsTestLine = when (val result = onSendTestNotification()) {
                        is NotificationsHttp.TestResult.Accepted -> "Sent · watch for it"
                        is NotificationsHttp.TestResult.Refused -> result.error.ifBlank { "Not sent" }
                    }
                }
            }) else null,
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    // F25.05: the Dictation page. The server's report loads on open; Test speech asks its engine now.
    KargaPage(visible = dictationDetail) {
        BackHandler(onBack = { dictationDetail = false })
        var info by remember { mutableStateOf<DictationInfo?>(null) }
        var lastCheck by remember { mutableStateOf(KargaDictationCopy.NOT_CHECKED) }
        var infoRead by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            info = dictationPort.info()
            infoRead = true
        }
        KargaDictationDetail(
            server = serverHost,
            facts = KargaDictationCopy.facts(info, sttSettings, lastCheck, loading = !infoRead),
            onBack = { dictationDetail = false },
            onCopy = { clipboard.setText(AnnotatedString(KargaDictationSetupCopy.COMMAND)) },
            onTest = {
                lastCheck = KargaDictationCopy.CHECKING
                scope.launch {
                    val ok = dictationPort.test()
                    // the page's own Last check row says it; a chat toast would appear behind this page
                    lastCheck = if (ok) KargaDictationCopy.CHECK_READY else KargaDictationCopy.CHECK_FAILED
                }
            },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    // F25.06: the language this phone dictates in, sent with every take
    KargaLanguageSheet(
        visible = languageSheet,
        selected = sttSettings.language,
        onSelect = { code ->
            languageSheet = false
            scope.launch { dictationPort.setLanguage(code) }
        },
        onClose = { languageSheet = false },
    )
    // F25.02: how to turn dictation on. Check again asks the server now; once it answers, F25.03's toast and row.
    KargaPage(visible = dictationHowTo) {
        BackHandler(onBack = { dictationHowTo = false })
        KargaDictationSetup(
            server = serverHost,
            onBack = { dictationHowTo = false },
            onCopy = { clipboard.setText(AnnotatedString(KargaDictationSetupCopy.COMMAND)) },
            onCheckAgain = {
                scope.launch {
                    if (onCheckDictation()) {
                        dictationHowTo = false
                        settingsToast = KargaDictationSetupCopy.readyToast(serverHost)
                    }
                }
            },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    KargaServersHost(
        port = serversPort,
        surface = serversSurface,
        onSurface = { serversSurface = it },
        currentHost = serverHost,
        dictation = if (dictationOn) KargaDictationSetupCopy.READY else KargaRouteCopy.OFF,
        notifications = notificationState?.badge,
        onToast = onToast,
    )
}

/** The rows of the Settings page (F24): Notifications, then Chat (K42), Dictation (Flow 25) and App (K40, Flow 27). */
@Composable
private fun KargaSettingsRows(
    notificationState: KargaNotificationState?,
    onNotifications: (() -> Unit)?,
    approvalMode: String?,
    approvalRead: Boolean = true,
    onApprovals: () -> Unit,
    /** K54: "glm-5.4 · Medium", the model new chats start with. */
    defaultModel: String? = null,
    defaultModelRead: Boolean = true,
    onDefaultModel: () -> Unit,
    dictationOn: Boolean,
    /** The paired server address, in the clean-up row's detail. */
    serverHost: String,
    sttSettings: SttSettings,
    onCleanup: (Boolean) -> Unit,
    onLanguage: () -> Unit,
    onDictation: () -> Unit,
    onDictationHowTo: () -> Unit,
    themeLabel: String,
    onTheme: () -> Unit,
    serversCount: Int,
    onServers: () -> Unit,
    botsCount: Int? = null,
    onBots: () -> Unit,
    restarting: Boolean,
    onRestart: () -> Unit,
) {
    // the server's notification answer arrives on connect; give it a moment before saying "Not reported"
    var notificationsWaited by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(NOTIFICATIONS_WAIT_MS)
        notificationsWaited = true
    }
    KargaNotificationsRow(
        state = notificationState,
        onClick = onNotifications,
        loading = !notificationsWaited,
    )
    // F24: the row is its own group, 8 dp under the server card and 8 dp above the next section header
    Spacer(Modifier.height(8.dp))
    // F24.02 (A8): Bots, in a group of its own under Notifications, with one bot too
    if (botsCount != null) {
        KargaSettingsGroup(label = null) {
            KargaSettingsRow(
                icon = R.drawable.karga_chat_people,
                label = KargaBotsCopy.BOTS,
                end = KargaSettingEnd.Value(botsCount.toString()),
                onClick = onBots,
            )
        }
        Spacer(Modifier.height(8.dp))
    }
    KargaSettingsGroup(label = KargaSettingsCopy.CHAT) {
        KargaSettingsRow(
            icon = R.drawable.karga_approval_shield,
            label = KargaSettingsCopy.APPROVALS,
            end = approvalMode?.let { KargaSettingEnd.Value(it) } ?: if (approvalRead) KargaSettingEnd.Unknown else KargaSettingEnd.Loading,
            onClick = onApprovals,
        )
        KargaSettingsRow(
            icon = R.drawable.karga_chat_newchat,
            label = KargaModelCopy.DEFAULT_MODEL,
            end = defaultModel?.let { KargaSettingEnd.Value(it) } ?: if (defaultModelRead) KargaSettingEnd.Unknown else KargaSettingEnd.Loading,
            onClick = onDefaultModel,
        )
    }
    KargaSettingsGroup(label = KargaSettingsCopy.DICTATION) {
        if (dictationOn) {
            // F25.03: Ready opens the Dictation page (F25.05); clean-up and language are this phone's choices
            KargaSettingsRow(
                icon = R.drawable.karga_chat_mic,
                label = KargaSettingsCopy.DICTATION,
                end = KargaSettingEnd.Value(KargaDictationSetupCopy.READY),
                onClick = onDictation,
            )
            KargaSettingsRow(
                icon = R.drawable.karga_chat_wand,
                label = KargaSettingsCopy.CLEAN_UP,
                detail = KargaDictationCopy.cleanUpDetail(serverHost),
                end = KargaSettingEnd.Toggle(sttSettings.cleanup),
                onClick = { onCleanup(!sttSettings.cleanup) },
            )
            KargaSettingsRow(
                icon = R.drawable.karga_chat_globe,
                label = KargaSettingsCopy.LANGUAGE,
                end = KargaSettingEnd.Value(KargaDictationCopy.languageName(sttSettings.language)),
                onClick = onLanguage,
            )
        } else {
            // F25.01: no dictation on the server is a complete setup; the row says how to add it.
            KargaSettingsRow(
                icon = R.drawable.karga_sheet_mic_off,
                label = KargaDictationSetupCopy.OFF_LABEL,
                detail = KargaDictationSetupCopy.OFF_DETAIL,
                end = KargaSettingEnd.None,
                onClick = onDictationHowTo,
            )
        }
    }
    KargaSettingsGroup(label = KargaSettingsCopy.SERVER) {
        KargaSettingsRow(
            icon = R.drawable.karga_icon_server,
            label = KargaServerCopy.SERVERS,
            end = KargaSettingEnd.Value(serversCount.toString()),
            onClick = onServers,
        )
        KargaSettingsRow(
            icon = R.drawable.karga_icon_restart,
            label = KargaRestartCopy.ROW,
            detail = if (restarting) KargaRestartCopy.RUNNING else KargaRestartCopy.DETAIL,
            end = KargaSettingEnd.None,
            onClick = onRestart.takeUnless { restarting },
            busy = restarting,
        )
    }
    KargaSettingsGroup(label = KargaSettingsCopy.APP) {
        KargaSettingsRow(
            icon = R.drawable.karga_icon_theme,
            label = KargaSettingsCopy.THEME,
            end = KargaSettingEnd.Value(themeLabel),
            onClick = onTheme,
        )
        // F24.02: Version is a row of the App group, like About in the design
        KargaSettingsRow(
            icon = R.drawable.karga_icon_info,
            label = KargaRouteCopy.VERSION_LABEL,
            end = KargaSettingEnd.Value("${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA})"),
        )   // reports only: no onClick, so no button role and nothing to tap

    }
}

/** The Activity hosting this composition, through any wrapper (Compose, a dialog, edge-to-edge) around it. */
private fun Context.hostingActivity(): Activity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

/** How long Settings waits for the server's notification answer before the row says "Not reported". */
private const val NOTIFICATIONS_WAIT_MS = 6_000L

/** "glm-5.4 · Medium" for the Default model row; the model alone when Hermes reports no effort. */
internal fun defaultModelLine(model: String?, effort: String?): String? =
    model?.takeIf { it.isNotBlank() }?.let { name ->
        listOfNotNull(name, KargaEffort.fromWire(effort)?.label).joinToString(" \u00b7 ")
    }
