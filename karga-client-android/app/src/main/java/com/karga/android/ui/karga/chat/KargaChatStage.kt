package com.karga.android.ui.karga.chat

import android.Manifest
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.karga.android.BuildConfig
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.SlashCommands
import com.karga.android.ui.attach.FileAttachLoader
import com.karga.android.ui.attach.StageFileResult
import com.karga.android.ui.attach.refused
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.domain.MediaTags
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.kit.KargaPage
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.openAppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding

/** The speech state the chat screen gets (Flow 5, todo #38). With no dictation set up there is no speech outage to
 * report, so the banner stays hidden: [KargaSpeech.Ready] hides it, and the composer's `dictationOn && Ready` gate keeps
 * the mic off. With dictation set up, the host's state is passed through unchanged. */
internal fun speechForRoute(dictationOn: Boolean, speech: KargaSpeech): KargaSpeech =
    if (dictationOn) speech else KargaSpeech.Ready

/** A draft that is one slash token, such as "/", "/he" or "/help": the palette is offered for it (F20.01, F20.02). */
internal fun isSlashToken(draft: String): Boolean = draft.startsWith("/") && !draft.contains(' ')

/** The composer's ways to attach (F19), and the microphone permission ask (F07.02). */
private class KargaAttachmentLaunchers(
    val camera: () -> Unit,
    val photos: () -> Unit,
    val files: () -> Unit,
    val microphone: () -> Unit,
)

/**
 * Attachments (F19): the picker and the camera stage a file for the next prompt, through the controller.
 *
 * A picked or captured file is read by [FileAttachLoader], off the main thread: a file over the limit is refused
 * without being read, one that cannot be read is refused with its name, and the rest are staged. The picker keeps
 * its kind (Photos and Camera stage a picture, Files a file). The camera writes to the app's cache, through the file
 * provider the app already declares for agent media. The system permission request's answer, not an assumed one,
 * goes to the host (F07.02).
 */
@Composable
private fun rememberKargaAttachments(karga: KargaLiveChat): KargaAttachmentLaunchers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var captureUri by remember { mutableStateOf<Uri?>(null) }
    fun stageAttachment(uri: Uri, kind: KargaAttachKind) {
        scope.launch {
            when (val read = FileAttachLoader.read(context, uri)) {
                is StageFileResult.Read -> karga.chat.addAttachment(read.name, attachmentSizeLabel(read.bytes.size.toLong()), kind, read.mime, read.bytes)
                is StageFileResult.NotRead -> read.refused().let { karga.chat.refuseAttachment(it.name, it.size, kind, it.reason) }
            }
        }
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) stageAttachment(uri, KargaAttachKind.Image)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) stageAttachment(uri, KargaAttachKind.File)
    }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val uri = captureUri
        if (saved && uri != null) stageAttachment(uri, KargaAttachKind.Image)
    }
    fun launchCamera() {
        val file = File(File(context.cacheDir, "captures").apply { mkdirs() }, "capture-${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.files", file)
        captureUri = uri
        takePhoto.launch(uri)
    }
    // The system permission request. Its answer, not an assumed one, goes to the host (F07.02).
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        karga.host.microphonePermissionAnswered(granted)
    }
    return KargaAttachmentLaunchers(
        camera = ::launchCamera,
        photos = { pickPhoto.launch("image/*") },
        files = { pickFile.launch("*/*") },
        microphone = { microphone.launch(Manifest.permission.RECORD_AUDIO) },
    )
}

/**
 * The Karga chat itself (todo #38, #63): the screen with its dictation review and its attachments (F19), and the two
 * sheets that hang off its top bar and context banner, the model sheet (F18) and the context sheet (F21). The chat
 * and the composer come from the live host. The mic shows only when dictation is set up ([dictationOn]) and the
 * speech state is Ready, so a server without dictation shows the typed chat alone (Flow 5).
 *
 * The model, reasoning and context state lives here, because the top bar and the context banner read it and the
 * sheets change it. This function is always composed by [KargaChatRoute], so its state lives as long as the route.
 */
@Composable
internal fun KargaChatStage(
    karga: KargaLiveChat,
    state: TypedChatState,
    ui: KargaDictationUi,
    /** The connection as the chat shows it (todo #134). */
    connection: ConnectionNote,
    dictationOn: Boolean,
    /** The paired server address, shown in the model sheet. */
    serverHost: String,
    /** The server's name as the dictation sheets and the microphone question say it (BL-23); null reads "this server". */
    serverName: String? = null,
    /** The profile the chat's sessions bind to, named by the model sheet and its default dialog. */
    serverProfile: String,
    /** The server's default bot (A2), to tell whether the bot on screen is it (karga-dev #27); null when the server named none. */
    defaultBot: String? = null,
    /** Files Hermes sends (`MEDIA:` tags), delivered through the server's media relay. */
    media: MediaDelivery?,
    mediaScope: CoroutineScope,
    /** The chat on screen, the controller's (BL-10): the stored id of a chat opened from the list, from the moment it is asked for; null on a new chat and for the chat a launch restores. */
    openId: String?,
    /** A word raised over the chat; the chat screen draws it. */
    toast: String?,
    onToast: (String?) -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    /** K58: the demo, when this chat has no server. Null for a paired server. */
    demo: DemoChat? = null,
    /** The status line in place of the connection's (the demo says "Demo"). */
    statusLabel: String? = null,
    /** F39.01: another bot needs you. */
    menuBadge: Boolean = false,
    /** F37.05: "What should ops do?" with several bots; null keeps the greeting for the time of day. */
    greeting: String? = null,
    /** F41.01: the bot on screen is not running — the status dot is neutral. */
    neutralDot: Boolean = false,
    /** BL-14: changes when a tapped notice opens a chat: the sheets over the chat close. */
    sheetsClose: Int = 0,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf(false) }
    // BL-21: the message sheet is open for the reply its More stands under, and every action on it closes the sheet
    var messageSheetFor by remember { mutableStateOf<TypedChatTurn?>(null) }
    // BL-22: the tool detail sheet (F10.03) is open for the call whose row was tapped, finished or stopped
    var toolDetail by remember { mutableStateOf<ToolDetail?>(null) }
    // BL-21: Select text, a page over the chat for one reply; [pageText] is what it shows as it leaves
    var selectTextFor by remember { mutableStateOf<String?>(null) }
    var pageText by remember { mutableStateOf("") }
    LaunchedEffect(selectTextFor) { selectTextFor?.let { pageText = it } }
    val branches = remember(karga.chat) { ReplyBranches(karga.chat) }
    // context (F21, DG6 section 28): counters are read when a reply ends; the banner follows the pressure rule
    var usage by remember { mutableStateOf<ContextUsage?>(null) }
    var pressure by remember { mutableStateOf(false) }
    var contextSheet by rememberSaveable { mutableStateOf(false) }
    // karga-dev #27: the chat a launch restores is on screen with no chat id of its own, so New chat over it leaves
    // [openId] as it was; the controller counts the chats it shows, that one included, and the screen follows the count
    val chatsShown by karga.chat.chatsShown.collectAsState()
    // BL-65: the compression of the chat on screen: the row while it runs (F21.03) and the row it leaves (F21.04).
    // Another chat shows neither, and starts nothing again. K58: the demo's first conversation was compressed before
    // it was reopened
    val chatKey = openId to chatsShown
    var compressing by remember(chatKey) { mutableStateOf(false) }
    var compressed by remember(chatKey) {
        mutableStateOf<ContextCompression.Done?>(if (demo == null) null else demo.compressedFor(openId))
    }
    val attachments = rememberKargaAttachments(karga)
    // F09.03: back in the app, as from Android's settings, the microphone is looked at again: allowed now, the
    // microphone-off notice closes. Nothing records by itself; the next tap on the mic does
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, karga.host) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) karga.host.recheckMicrophonePermission() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // K58: in the demo, what would reach a server opens the call-to-action sheet instead; `live` is a paired server
    val live = demo == null
    val demoAsk: () -> Unit = demo?.ask ?: {}
    // Model and reasoning (F18.02-F18.03). The title opens the sheet; a pick changes this chat only.
    var modelSheet by rememberSaveable { mutableStateOf(false) }
    var modelChoices by remember { mutableStateOf<ModelChoices?>(null) }
    // BL-14: a tapped notice opens its chat; the sheets over it close. A recreate starts the count at zero again, so
    // a sheet the person had open stays open across a rotation
    LaunchedEffect(sheetsClose) {
        if (sheetsClose > 0) {
            review = false
            messageSheetFor = null
            toolDetail = null
            selectTextFor = null
            contextSheet = false
            modelSheet = false
        }
    }
    var chatModel by remember { mutableStateOf<String?>(null) }
    // K74: the chat's reasoning level as Hermes holds it; the sheet's segments and the top bar read it
    val effort = remember { KargaEffortState(scope, karga.chat) }
    val prefs = remember { context.getSharedPreferences(KARGA_CHAT_PREFS, android.content.Context.MODE_PRIVATE) }
    // "Show reasoning in chat" is this phone's intent for Hermes' display setting (Hermes streams reasoning only
    // while the setting is on). The intent is saved on the tap; the server confirms it. A tap that got no answer
    // is kept and sent again when the connection is back — never put back as if Hermes had refused it.
    var showReasoning by remember { mutableStateOf(prefs.getBoolean(KARGA_SHOW_REASONING_KEY, true)) }
    var reasoningPending by remember { mutableStateOf(prefs.getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, false)) }
    // the last value the server confirmed (a read, or a taken toggle); a refusal puts the switch back there
    var serverReasoning by remember { mutableStateOf<Boolean?>(null) }
    // counts the taps, so a read of the switch that began before a tap cannot overwrite it
    var reasoningEpoch by remember { mutableIntStateOf(0) }
    // the menu's load state, so the sheet can say why the list is not there (loading, failed, or no models)
    var modelsLoading by remember { mutableStateOf(false) }
    var modelsFailed by remember { mutableStateOf(false) }
    // the provider the menu is showing the models of (null: the providers)
    var modelProvider by remember { mutableStateOf<String?>(null) }
    // the switch on screen and the saved intent follow one value: what the server last confirmed
    val followReasoning: (Boolean) -> Unit = { server ->
        showReasoning = server
        prefs.edit().putBoolean(KARGA_SHOW_REASONING_KEY, server).apply()
    }
    // Sends the switch to Hermes. A refusal puts it back where the server has it (a word only when a tap just asked);
    // no answer leaves it where it was put, and the next connection sends it again before anything is read.
    // A tap that came after this one owns the switch: only its answer counts.
    fun sendReasoning(wanted: Boolean, epoch: Int, tap: Boolean) {
        scope.launch {
            val result = karga.chat.setShowReasoning(wanted)
            if (epoch != reasoningEpoch) return@launch
            when (result) {
                SettingResult.Taken -> {
                    serverReasoning = wanted
                    reasoningPending = false
                    prefs.edit().putBoolean(KARGA_SHOW_REASONING_PENDING_KEY, false).apply()
                }
                SettingResult.Refused -> {
                    reasoningPending = false
                    followReasoning(serverReasoning ?: !wanted)
                    prefs.edit().putBoolean(KARGA_SHOW_REASONING_PENDING_KEY, false).apply()
                    if (tap) onToast(KargaModelCopy.REASONING_FAILED)
                }
                SettingResult.Unconfirmed -> Unit
            }
        }
    }
    // the sheet's switch: the tap is the intent, saved at once; what the server answers settles it above
    val toggleReasoning: () -> Unit = {
        val wanted = !showReasoning
        reasoningEpoch++
        reasoningPending = true
        showReasoning = wanted
        prefs.edit().putBoolean(KARGA_SHOW_REASONING_KEY, wanted).putBoolean(KARGA_SHOW_REASONING_PENDING_KEY, true).apply()
        sendReasoning(wanted, reasoningEpoch, tap = true)
    }
    LaunchedEffect(modelSheet) {
        if (modelSheet) {
            effort.opened()
            // the sheet shows the last known level at once; this read refreshes it, and does not wait for the model list
            launch { effort.read() }
            modelsLoading = true
            // bounded: a list that never comes back ends as "could not load", not as an endless "Loading models"
            val load = loadModelMenu(MODEL_MENU_TIMEOUT_MS) { karga.chat.modelChoices() }
            modelChoices = (load as? ModelMenuLoad.Loaded)?.choices
            modelsFailed = load is ModelMenuLoad.Failed
            modelsLoading = false
        }
    }
    // a chat that is opened, started fresh or restored by a launch shows its own model again
    LaunchedEffect(openId, chatsShown) {
        chatModel = null
        // an effort pick still on its way belonged to the chat that was left; its answer must not settle on this one.
        // The level and the context are read for this chat, a stored chat once it is open (the port waits for that),
        // and nothing of the chat before is named until then (karga-dev #27: a large chat's load showed the chat
        // before's level over it)
        effort.anotherChat()
        // K58: the demo answers the context for the chat on screen, so it is told which one before the read
        demo?.showing(openId)
        usage = null
        usage = karga.chat.contextUsage()
    }
    // The reasoning switch follows the server: read when a chat opens and again whenever the connection is back.
    // A toggle that got no answer goes out once more first, so the switch catches up without being touched again.
    // karga-dev #27: a bot's reasoning level is its own as well (A12): when the bot on screen changes, nothing of the
    // bot before is named until this bot's level is read
    LaunchedEffect(serverProfile) { effort.anotherChat() }
    // The chat's effort level is read on the same occasions, and on every bot switch (K74), so the top bar and the sheet
    // name it: a pick that got no answer is never sent again, the server's value settles it.
    LaunchedEffect(openId, chatsShown, serverProfile, connection) {
        if (connection == ConnectionNote.Online) {
            if (reasoningPending) sendReasoning(showReasoning, reasoningEpoch, tap = false)
            effort.read()
        }
        val epoch = reasoningEpoch
        val server = karga.chat.showReasoning() ?: return@LaunchedEffect
        // a tap came since the read began: its answer wins. Still unconfirmed, and the server elsewhere: the send owns it
        if (epoch != reasoningEpoch || (reasoningPending && server != showReasoning)) return@LaunchedEffect
        serverReasoning = server
        reasoningPending = false
        prefs.edit().putBoolean(KARGA_SHOW_REASONING_PENDING_KEY, false).apply()
        followReasoning(server)
    }
    LaunchedEffect(state.busy) { if (!state.busy) usage = karga.chat.contextUsage() }
    // the model Hermes is set to use: the top bar's title before a reply reports its own. A bot's model is that bot's own
    // (A12, karga-dev #27), so it is read for the bot on screen: when the connection is back, and again on every switch.
    var configuredModel by remember { mutableStateOf<String?>(null) }
    // the bot whose model was read; the top bar's name waits on a placeholder until the read for the bot on screen has
    // answered (or failed): never "Not shared" first, and never the model of the bot that was on screen before
    var modelReadFor by remember { mutableStateOf<String?>(null) }
    var modelRead by remember { mutableStateOf(false) }
    LaunchedEffect(connection, serverProfile) {
        if (connection == ConnectionNote.Online) {
            configuredModel = karga.chat.defaultModel()
            modelReadFor = serverProfile
            modelRead = true
        }
    }
    val botModel = configuredModel.takeIf { modelReadFor == serverProfile }
    val botModelRead = modelRead && modelReadFor == serverProfile
    // slash commands (F20): Hermes' catalog says which a chat may run; the palette's rows are its completions for the draft
    val catalog = remember { mutableStateOf<KargaSlashCatalog?>(null) }
    var commands by remember { mutableStateOf<List<KargaCommand>>(emptyList()) }
    // what a command answered (Hermes' own output), shown as the line above the composer
    var commandNotice by remember { mutableStateOf<String?>(null) }
    // the chat's goal (F20.04), read when the chat opens and followed while Hermes replies
    var goal by remember { mutableStateOf<KargaGoal?>(null) }
    LaunchedEffect(connection) {
        if (connection == ConnectionNote.Online) catalog.value = karga.chat.commandCatalog()
    }
    LaunchedEffect(state.draft) {
        if (!isSlashToken(state.draft)) {
            commands = emptyList()
        } else {
            // a catalog that has not arrived is asked for again here: without it the palette would offer what Hermes keeps for its terminal
            if (catalog.value == null) catalog.value = karga.chat.commandCatalog()
            val known = catalog.value
            commands = if (known == null) emptyList() else offeredCommands(karga.chat.commandsFor(state.draft), known, state.draft)
        }
    }
    LaunchedEffect(usage) { pressure = contextPressureOn(pressure, usage?.percent) }

    // put the keyboard away when a sheet opens from the top bar (onModel below)
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val openModel: () -> Unit = {
        // a sheet opened from the top bar must not open under the keyboard (found on the S9: the model
        // sheet behind the keys while the composer held focus)
        focusManager.clearFocus()
        keyboardController?.hide()
        modelProvider = null
        modelSheet = true
    }
    // commands sent from the composer, and the goal banner's Pause and Resume (F20)
    val runner = remember {
        KargaCommandRunner(
            chat = karga.chat,
            scope = scope,
            catalog = { catalog.value },
            onCatalog = { catalog.value = it },
            onOpenModel = { if (live) openModel() else demoAsk() },
            onNotice = { commandNotice = it },
            onGoal = { goal = it },
            onNewChat = {
                karga.chat.newChat()
                chatModel = null
            },
        )
    }
    LaunchedEffect(Unit) { runner.watchGoalLines() }
    // another chat on screen is another goal; a returning connection only reads the same one again
    LaunchedEffect(openId, chatsShown) { runner.forgetGoal() }
    LaunchedEffect(openId, chatsShown, connection) {
        if (connection == ConnectionNote.Online) runner.hydrate()
    }
    // Flow 36: a picture tapped in a reply opens in the viewer, a dialog over everything; Back returns to this chat
    // where it was
    val viewer = com.karga.android.ui.karga.chat.rememberKargaViewer()
    KargaChatScreen(
        state = if (showReasoning) state else state.copy(turns = state.turns.map { it.copy(reasoning = null) }),
        model = topBarModelLabel(chatModel ?: usage?.model, botModel, effort.wire)
            .takeUnless { it == com.karga.android.ui.karga.kit.KARGA_NOT_SHARED && !botModelRead }.orEmpty(),
        subtitle = statusLabel ?: topBarStatusLabel(connection),
        // K58: "Demo" is not a connection, so its dot is neutral rather than the online green
        statusDot = if (demo == null && !neutralDot) null else com.karga.android.theme.KargaTokenColors.iconSecondary,
        menuBadge = menuBadge,
        greeting = greeting ?: rememberKargaGreeting(),
        media = media,
        // files are claimed under the chat that is open (a chat opened from the list is its stored id)
        mediaSession = { openId ?: karga.chat.mediaSessionId() },
        mediaScope = mediaScope,
        onOpenPicture = viewer::show,
        dictationOn = dictationOn,
        onDraftChange = karga.chat::edit,
        onSend = {
            commandNotice = null
            val typed = state.draft.trim()
            // DG6 §27: with the palette open, a half-typed name is completed, exactly as a tap does; it never runs
            val whole = commands.any { commandKey(it.name) == commandKey(typed) }
            val fill = if (isSlashToken(state.draft) && !whole) fillCommandOnEnter(commands) else null
            when {
                fill != null -> karga.chat.edit(fill)
                // F20.03: a command sent from the composer runs as a command, on Hermes
                SlashCommands.looksLikeCommand(typed) && SlashCommands.parse(typed).name.isNotEmpty() -> runner.send(typed)
                else -> karga.chat.send()
            }
        },
        // a command's own output stands above the composer; an effort change leaves nothing in the transcript (K74).
        // karga-dev #21, #24: why a message came back to the composer is the state's own line (composerNote), shown there too
        localNotice = commandNotice,
        onEditQueued = karga.chat::takeBack,
        onEditUnsent = karga.chat::takeBackUnsent,
        onNewChat = {
            karga.chat.newChat()
            chatModel = null
        },
        onMenu = onMenu,
        onModel = if (live) openModel else demoAsk,
        onDictate = if (live) karga.host::micTapped else demoAsk,
        modifier = modifier,
        voice = ui.voice,
        takeNotice = ui.takeNotice,
        onVoiceCancel = karga.host::cancelRecording,
        onVoiceFinish = karga.host::finishRecording,
        micPermission = ui.micPermission,
        serverName = serverName,
        // F07.02: "While using the app" asks Android; "Don't allow" and Back only put the question away
        onMicAllow = { attachments.microphone() },
        onMicDeny = karga.host::microphonePermissionDeclined,
        onDictationChip = { review = true },
        // F09.01 → F09.05: Retry runs the clean-up again on the raw words
        onRetryRefinement = karga.chat::refine,
        // F08.02 / F08.05: Keep only closes the review; Use switches the draft and closes it, and the chip says which
        // version is there
        dictationReview = review,
        onUseOriginal = {
            karga.chat.useOriginal()
            review = false
        },
        onUseRefined = {
            karga.chat.useRefined()
            review = false
        },
        onKeepRefined = { review = false },
        onReviewClose = { review = false },
        // the demo shows the mic (its settings are not a server's), and a tap opens the sheet
        speech = if (live) speechForRoute(dictationOn, ui.speech) else KargaSpeech.Ready,
        onRetrySpeech = karga.host::retrySpeech,
        dictationSheet = ui.sheet,
        onDictationRetry = karga.host::retryTranscription,
        onDictationDiscard = karga.host::discardTranscription,
        // F09.03: the app's page in Android's settings; the notice stays under it, and a return looks at the mic again
        onOpenSettings = { context.openAppSettings() },
        onNotNow = karga.host::discardTranscription,
        onApproval = { karga.chat.answerApproval(it) },
        // BL-21: each action acts on the reply it stands under, old or new, and closes the sheet first. Retry sends that
        // turn's prompt again; Copy takes the reply as it reads; Branch from here copies the chat up to that reply into a
        // new one, opened over this (the demo asks, as it does for what would reach a server)
        onMessageAction = { action, turn ->
            messageSheetFor = null
            when (action) {
                // as the icon under the reply does: the reply as it reads
                KargaMessageAction.Copy -> {
                    clipboard.setText(AnnotatedString(MediaTags.render(turn.reply).trim()))
                    onToast(KargaRouteCopy.COPIED)
                }
                KargaMessageAction.Retry -> karga.chat.retry(turn)
                KargaMessageAction.BranchFromHere ->
                    if (live) {
                        val askedFor = karga.chat.shownChat()
                        scope.launch {
                            branches.branch(turn, askedFor, open = { karga.chat.openChat(it) }, say = onToast)
                        }
                    } else {
                        demoAsk()
                    }
                KargaMessageAction.SelectText -> selectTextFor = MediaTags.render(turn.reply).trim()
            }
        },
        onQuestionAnswer = { karga.chat.answerQuestion(it) },
        onAttachCamera = { if (live) attachments.camera() else demoAsk() },
        onAttachPhotos = { if (live) attachments.photos() else demoAsk() },
        onAttachFiles = { if (live) attachments.files() else demoAsk() },
        onAttachmentRemove = { karga.chat.removeAttachment(it) },
        connection = connection,
        commands = commands,
        contextBanner = if (pressure) usage?.percent?.let { KargaContextCopy.banner(it) } else null,
        // F20.04: the goal banner; Pause and Resume are Hermes' own /goal pause and /goal resume
        goal = goal,
        onGoalPause = { runner.goalPauseResume(paused = false) },
        onGoalResume = { runner.goalPauseResume(paused = true) },
        onContextDetails = { contextSheet = true },
        compressing = compressing,
        compressed = compressed != null,
        compressedBefore = compressed?.before?.let { formatTokens(it) },
        compressedAfter = compressed?.after?.let { formatTokens(it) },
        compressedTurns = compressed?.removed,
        // the saved toast is for a secret Hermes keeps (F13.01); a password is only sent for this session
        onSecretAnswer = { value, isPassword ->
            if (karga.chat.answerSecret(value) && value.isNotEmpty() && !isPassword) onToast(KargaSecretCopy.savedToast(serverName ?: "this server"))
        },
        onStop = { karga.chat.stop() },
        messageSheetFor = messageSheetFor,
        onMessageMore = { messageSheetFor = it },
        onMessageSheetClose = { messageSheetFor = null },
        // BL-22 (F10.03): the detail of the row tapped; Back, the scrim and a tapped notice close it alone. A copy puts
        // the block as shown on the clipboard and says so to accessibility alone: the sheet stays, no toast.
        // BL-66: a stored chat's row makes its detail here, by the tap, where before every call made one as the chat was read
        toolDetail = toolDetail,
        onToolOpen = { toolDetail = it.detail() },
        onToolDetailClose = { toolDetail = null },
        onCopyToolText = { text ->
            clipboard.setText(AnnotatedString(text))
            true
        },
        offersBranch = { turn -> demo != null || (turn.replyRow != null && karga.chat.branchesAtRows()) },
        onCopyText = { text ->
            clipboard.setText(AnnotatedString(text))
            onToast(KargaRouteCopy.COPIED)
        },
        toast = toast,
        onToastExpired = { onToast(null) },
        // BL-10: Retry opens the chat that could not be opened again; the controller marks it as the chat on screen
        openFailed = state.openFailed,
        onRetryOpen = { karga.chat.retryOpen() },
    )
    viewer.open?.let { opened ->
        // a dialog has a composition of its own: the viewer keeps its own decoded pages, let go when it closes
        if (media != null) com.karga.android.ui.karga.chat.KargaPictureViewerDialog(opened, media, mediaScope, onDismiss = viewer::close)
    }
    // BL-21 (F10.04): Select text, a page over the chat as the drawer's search is; Back closes it alone
    KargaPage(visible = selectTextFor != null) {
        BackHandler(onBack = { selectTextFor = null })
        KargaSelectTextPage(text = selectTextFor ?: pageText, onBack = { selectTextFor = null }, modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars))
    }
    if (contextSheet) {
        BackHandler(onBack = { contextSheet = false })
        KargaScrim(onDismiss = { contextSheet = false })
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            val current = usage
            KargaContextSheet(
                model = current?.model.orEmpty().ifBlank { KargaRouteCopy.NOT_SHARED },
                percent = current?.percent ?: 0,
                used = current?.used?.let { formatTokens(it) }.orEmpty(),
                limit = current?.max?.let { formatTokens(it) }.orEmpty(),
                rows = emptyList(),
                // BL-65: the sheet closes, the compressing row stands until the answer, and a second tap meanwhile is
                // not a second write. K58: the demo asks, as for anything that would reach a server
                onCompress = {
                    contextSheet = false
                    if (!live) return@KargaContextSheet demoAsk()
                    // a second tap meanwhile is not a second write
                    if (compressing) return@KargaContextSheet
                    val askedOn = chatKey
                    compressing = true
                    scope.launch {
                        val result = karga.chat.compressContext()
                        // the chat was left meanwhile: its answer lands on that chat's return, not on this screen
                        if (askedOn == (openId to chatsShown)) {
                            compressing = false
                            when (result) {
                                is ContextCompression.Done -> compressed = result
                                ContextCompression.Noop -> onToast(KargaContextCopy.NOTHING_TO_COMPRESS)
                                ContextCompression.Busy -> onToast(KargaContextCopy.BUSY)
                                is ContextCompression.Failed -> onToast(result.words ?: KargaContextCopy.COULD_NOT_COMPRESS)
                                ContextCompression.Unconfirmed -> onToast(KargaContextCopy.UNCONFIRMED)
                            }
                        }
                        usage = karga.chat.contextUsage()
                    }
                },
                onClose = { contextSheet = false },
            )
        }
    }
    KargaModelSheetHost(
        chat = karga.chat,
        prefs = prefs,
        open = modelSheet,
        onOpen = { modelSheet = it },
        menu = modelChoices,
        loading = modelsLoading,
        failed = modelsFailed,
        provider = modelProvider,
        onProvider = { modelProvider = it },
        chatModel = chatModel,
        onChatModel = { chatModel = it },
        usage = usage,
        configuredModel = botModel,
        // karga-dev #27: a bot's recent models are its own; the default bot keeps the list this phone had
        recentsBot = serverProfile.takeUnless { it == (defaultBot ?: serverProfile) },
        effort = effort,
        showReasoning = showReasoning,
        onToggleReasoning = toggleReasoning,
        onToast = onToast,
    )
}

/**
 * The model sheet (F18.02–F18.03): the providers Hermes reports, the models of the one opened, the chat's reasoning
 * level, and the reasoning switch. The model, reasoning and context state that the top bar also reads stays in
 * [KargaChatStage]; the sheet changes it through its callbacks, and the stage owns every answer the server gives
 * (DG6 §30: the sheet only requests).
 */
@Composable
private fun KargaModelSheetHost(
    chat: TypedChatController,
    prefs: android.content.SharedPreferences,
    /** The sheet is open over the chat. */
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    /** The server's providers and models; null until they are loaded. */
    menu: ModelChoices?,
    loading: Boolean,
    failed: Boolean,
    /** The provider whose models the sheet shows (null: the providers). */
    provider: String?,
    onProvider: (String?) -> Unit,
    /** The model picked for this chat; null until a pick. */
    chatModel: String?,
    onChatModel: (String?) -> Unit,
    usage: ContextUsage?,
    /** The model Hermes is set to use. */
    configuredModel: String?,
    /** The bot whose recent models the sheet offers: null is the default bot (karga-dev #27). */
    recentsBot: String?,
    /** The chat's reasoning level as the stage holds it (K74): the sheet shows it, a pick goes through it. */
    effort: KargaEffortState,
    /** The reasoning switch as the stage holds it: this phone's intent, which the server confirms. */
    showReasoning: Boolean,
    /** The switch was tapped; the stage keeps the intent and asks Hermes. */
    onToggleReasoning: () -> Unit,
    onToast: (String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // a switch on its way outlives the sheet: closing and reopening it mid-switch must not start a second one (the
    // 01:25 log, 2026-11-27: two switches two seconds apart while Hermes built the chat's agent for 23 s)
    var switching by remember { mutableStateOf<String?>(null) }
    // Hermes asked before switching (a large cached context, an expensive model): Desktop's confirm, Karga's dialog
    var confirmSwitch by remember { mutableStateOf<PendingModelSwitch?>(null) }
    val sheetOpen by androidx.compose.runtime.rememberUpdatedState(open)
    val startModelSwitch: (PendingModelSwitch, Boolean) -> Unit = { pick, confirmed ->
        if (switching == null) {
            switching = pick.model
            // K74: the chat's level travels with the switch, as Hermes' /model --reasoning carries it; without it Hermes
            // would derive the new model's reasoning from its config again and the chat would lose the level. A pick still
            // waiting counts: it was sent first, so Hermes would otherwise apply the switch over it with the older level.
            val level = com.karga.android.domain.ModelPicker.carriedEffort(effort.pending?.wire ?: effort.wire)
            val leaving = chatModel
            scope.launch {
                val result = chat.switchModel(pick.model, pick.slug, level, confirm = confirmed)
                switching = null
                onToast(
                    when (result) {
                        is ModelSwitch.Switched -> {
                            onChatModel(result.model)
                            // the model left behind is one tap away too
                            leaving?.let { name -> KargaModelMenu.recents(prefs, recentsBot).firstOrNull { it.name == name }?.let { KargaModelMenu.remember(prefs, recentsBot, it) } }
                            KargaModelMenu.remember(prefs, recentsBot, KargaRecentModel(result.model, pick.slug, pick.providerName))
                            // open, the check moving is the confirmation (V, 2026-11-26); closed mid-switch, or held
                            // until the running reply ends, it needs a word
                            when {
                                result.deferred -> KargaModelCopy.switchedDeferredToast(result.model)
                                !sheetOpen -> KargaModelCopy.switchedToast(result.model)
                                else -> null
                            }
                        }
                        is ModelSwitch.NeedsConfirmation -> {
                            confirmSwitch = pick.copy(message = result.message)
                            null
                        }
                        is ModelSwitch.Refused -> KargaModelCopy.switchFailedToast(pick.model, result.reason, result.detail)
                        // a model pick keeps its word when the answer is lost too: the top bar names the model in use again when the connection is back
                        ModelSwitch.Unconfirmed, null -> KargaModelCopy.SWITCH_FAILED
                    },
                )
                // no level travelled with the switch: Hermes derived the new model's own, and the top bar names it
                if (level == null && result is ModelSwitch.Switched && !result.deferred) effort.read()
            }
        }
    }
    if (open) {
        BackHandler(onBack = { onOpen(false) })
        KargaScrim(onDismiss = { onOpen(false) })
        // below the status bar, so a long sheet never runs under it
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.BottomCenter) {
            // the first level: the providers the server lists, as Telegram shows them; the second: the models of the one opened
            val providers = menu?.providers.orEmpty()
                .map { KargaProviderEntry(slug = it.slug, name = it.name, count = it.models.size, isCurrent = it.isCurrent, currentModel = menu?.current) }
            val opened = providers.firstOrNull { it.slug == provider }
            val openedModels = menu?.providers.orEmpty().firstOrNull { it.slug == opened?.slug }?.models.orEmpty()
                .take(KargaModelMenu.MODELS_PER_PROVIDER)
            val models = openedModels.map { KargaModel(name = it, detail = opened?.name.orEmpty()) }
            val inUse = chatModel ?: usage?.model?.takeIf { it.isNotBlank() } ?: configuredModel ?: menu?.current
            // the model in use and its provider
            val inUseSlug = menu?.rows?.firstOrNull { it.model == inUse }?.providerSlug ?: menu?.provider.orEmpty()
            val inUseProvider = menu?.rows?.firstOrNull { it.model == inUse }?.providerName ?: providers.firstOrNull { it.slug == inUseSlug }?.name
            var recentsVersion by remember { mutableStateOf(0) }
            val recents = remember(recentsVersion, inUse) { KargaModelMenu.recents(prefs, recentsBot).filterNot { it.name == inUse }.take(KargaModelMenu.RECENT_COUNT) }
            // this chat's model is known before the list arrives (the top bar names it), so the quick list never waits;
            // its provider's name comes from the list, or from this phone's recents until the list is in
            val storedRecents = remember(recentsVersion) { KargaModelMenu.recents(prefs, recentsBot) }
            val current = inUse?.takeIf { it.isNotBlank() }?.let { name ->
                val known = storedRecents.firstOrNull { it.name == name }
                KargaRecentModel(name, inUseSlug.ifBlank { known?.providerSlug.orEmpty() }, inUseProvider ?: known?.providerName.orEmpty())
            }
            var showProviders by remember { mutableStateOf(false) }
            val switchTo: (String, String, String) -> Unit = { model, slug, providerName ->
                startModelSwitch(PendingModelSwitch(model, slug, providerName), false)
            }
            KargaModelSheet(
                loading = loading,
                current = current,
                onOpenCurrent = { current?.providerSlug?.takeIf { it.isNotBlank() }?.let { onProvider(it) } ?: run { showProviders = true } },
                showProviders = showProviders,
                onShowProviders = { showProviders = it },
                recents = recents,
                onPickRecent = { switchTo(it.name, it.providerSlug, it.providerName) },
                switching = switching,
                models = models,
                providers = providers,
                openProvider = opened,
                onOpenProvider = { onProvider(it.slug) },
                onBackToProviders = { onProvider(null); showProviders = true },
                selected = models.firstOrNull { it.name == inUse },
                // K74: the level the server last reported, at once; the pick on its way; the sheet's own line
                effort = effort.level,
                effortPending = effort.pending,
                effortNotice = effort.notice,
                showReasoning = showReasoning,
                onSelect = { row -> switchTo(row.name, opened?.slug.orEmpty(), opened?.name.orEmpty()) },
                // the stage sends it and owns the answer (K74): the sheet stays open, the segment settles on the answer
                onEffort = { level -> effort.pick(level) },
                onToggleReasoning = onToggleReasoning,
                onClose = { onOpen(false) },
                notice = modelsNoticeFor(loading, failed, if (opened == null) providers.size else models.size),
            )
        }
    }
    // over the sheet: Hermes' question about the pick comes before anything else on screen
    confirmSwitch?.let { pick ->
        BackHandler(onBack = { confirmSwitch = null })
        KargaScrim(onDismiss = { confirmSwitch = null })
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            com.karga.android.ui.karga.kit.KargaDialog(
                title = KargaModelCopy.confirmSwitchTitle(pick.model),
                body = pick.message.ifBlank { KargaModelCopy.CONFIRM_SWITCH_BODY },
                confirmLabel = KargaModelCopy.SWITCH_ANYWAY,
                onConfirm = {
                    confirmSwitch = null
                    startModelSwitch(pick, true)
                },
                cancelLabel = KargaModelCopy.KEEP_CURRENT,
                onCancel = { confirmSwitch = null },
            )
        }
    }
}

/** A model the user picked, and Hermes' reason when it asked before switching (F18). */
internal data class PendingModelSwitch(val model: String, val slug: String, val providerName: String, val message: String = "")
