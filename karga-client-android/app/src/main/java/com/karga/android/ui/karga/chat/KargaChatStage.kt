package com.karga.android.ui.karga.chat

import android.Manifest
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.FileProvider
import com.karga.android.BuildConfig
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.SlashCommands
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.chat.ATTACH_FAILED_REASON
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ContextCompressed
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.karga.kit.KargaScrim
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

/** The starters on an empty chat. They fill the draft and never send. */
internal val KARGA_STARTERS = listOf(
    KargaSuggestion("Check my server", "disk, services, backups"),
    KargaSuggestion("Summarize my inbox", "since yesterday"),
    KargaSuggestion("Continue the NAS plan", "from Tuesday"),
    KargaSuggestion("What runs tonight?", "scheduled automations"),
)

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
 * Reads a picked or captured file: a file over the limit is refused without reading it; the rest are staged. The
 * camera writes to the app's cache, through the file provider the app already declares for agent media. The system
 * permission request's answer, not an assumed one, goes to the host (F07.02).
 */
@Composable
private fun rememberKargaAttachments(karga: KargaLiveChat): KargaAttachmentLaunchers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var captureUri by remember { mutableStateOf<Uri?>(null) }
    fun stageAttachment(uri: Uri, kind: KargaAttachKind) {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        var name = uri.lastPathSegment ?: "attachment"
        var declared = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(0)?.let { name = it }
                if (!cursor.isNull(1)) declared = cursor.getLong(1)
            }
        }
        val known = declared
        val shownName = name
        scope.launch {
            if (known > ATTACH_LIMIT_BYTES) {
                val size = attachmentSizeLabel(known)
                karga.chat.refuseAttachment(shownName, size, kind, KargaAttachCopy.tooLarge(size, attachmentSizeLabel(ATTACH_LIMIT_BYTES)))
                return@launch
            }
            val bytes = withContext(Dispatchers.IO) { resolver.openInputStream(uri)?.use { it.readBytes() } }
            if (bytes == null) {
                karga.chat.refuseAttachment(shownName, "", kind, ATTACH_FAILED_REASON)
            } else if (bytes.size > ATTACH_LIMIT_BYTES) {
                val size = attachmentSizeLabel(bytes.size.toLong())
                karga.chat.refuseAttachment(shownName, size, kind, KargaAttachCopy.tooLarge(size, attachmentSizeLabel(ATTACH_LIMIT_BYTES)))
            } else {
                karga.chat.addAttachment(shownName, attachmentSizeLabel(bytes.size.toLong()), kind, mime, bytes)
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
    /** The profile the chat's sessions bind to, named by the model sheet and its default dialog. */
    serverProfile: String,
    /** Files Hermes sends (`MEDIA:` tags), delivered through the server's media relay. */
    media: MediaDelivery?,
    mediaScope: CoroutineScope,
    /** The chat on screen (a chat opened from the list is its stored id); null on a new chat. */
    openId: String?,
    onOpenId: (String?) -> Unit,
    /** A word raised over the chat; the chat screen draws it. */
    toast: String?,
    onToast: (String?) -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    /** K58: the demo, when this chat has no server. Null for a paired server. */
    demo: DemoChat? = null,
    /** The status line in place of the connection's (the demo says "Demo"). */
    statusLabel: String? = null,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf(false) }
    var messageSheet by rememberSaveable { mutableStateOf(false) }
    // context (F21, DG6 section 28): counters are read when a reply ends; the banner follows the pressure rule
    var usage by remember { mutableStateOf<ContextUsage?>(null) }
    var pressure by remember { mutableStateOf(false) }
    var contextSheet by rememberSaveable { mutableStateOf(false) }
    // K58: the demo's compressed row belongs to the first conversation, compressed before it was reopened
    var compressed by remember(openId) {
        mutableStateOf<ContextCompressed?>(if (demo == null) null else demo.compressedFor(openId))
    }
    val attachments = rememberKargaAttachments(karga)
    // K58: in the demo, what would reach a server opens the call-to-action sheet instead; `live` is a paired server
    val live = demo == null
    val demoAsk: () -> Unit = demo?.ask ?: {}
    // Model and reasoning (F18.02-F18.03). The title opens the sheet; a pick changes this chat only.
    var modelSheet by rememberSaveable { mutableStateOf(false) }
    var modelChoices by remember { mutableStateOf<ModelChoices?>(null) }
    var chatModel by remember { mutableStateOf<String?>(null) }
    var effort by remember { mutableStateOf<KargaEffort?>(null) }
    val prefs = remember { context.getSharedPreferences(KARGA_CHAT_PREFS, android.content.Context.MODE_PRIVATE) }
    var effortWire by remember { mutableStateOf<String?>(null) }
    // "Show reasoning in chat" is this phone's intent for Hermes' display setting (Hermes streams reasoning only
    // while the setting is on). The intent is saved on the tap; the server confirms it. A tap that got no answer
    // is kept and sent again when the connection is back — never put back as if Hermes had refused it.
    var showReasoning by remember { mutableStateOf(prefs.getBoolean(KARGA_SHOW_REASONING_KEY, true)) }
    var reasoningPending by remember { mutableStateOf(prefs.getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, false)) }
    // the last value the server confirmed (a read, or a taken toggle); a refusal puts the switch back there
    var serverReasoning by remember { mutableStateOf<Boolean?>(null) }
    // counts the taps, so a read of the switch that began before a tap cannot overwrite it
    var reasoningEpoch by remember { mutableIntStateOf(0) }
    // the Telegram-style in-chat line confirming a reasoning-effort change (KargaModelCopy.effortSetLine)
    var effortLine by remember { mutableStateOf<String?>(null) }
    // the menu's load state, so the sheet can say why the list is not there (loading, failed, or no models)
    var modelsLoading by remember { mutableStateOf(false) }
    var modelsFailed by remember { mutableStateOf(false) }
    // the provider the menu is showing the models of (null: the providers)
    var modelProvider by remember { mutableStateOf<String?>(null) }
    // the reasoning level kept for each model on this phone (KargaModelMenu.effortKey), loaded from the preferences
    val effortMemory = remember {
        mutableStateMapOf<String, String>().apply { prefs.all.forEach { (k, v) -> if (v is String) put(k, v) } }
    }
    // the last effort pick sent with its model: kept while it is on its way, and after an answer that did not come
    var effortOutstanding by remember { mutableStateOf<EffortPick?>(null) }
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
    // Sends a picked effort with its model (the level travels with the model, as Hermes' /model takes it). A refusal
    // puts the level and the line back (a word only when a pick just asked); no answer keeps both, and the next
    // connection sends the pick again. A newer pick owns the level: an older answer does not touch it.
    fun sendEffort(pick: EffortPick, tap: Boolean) {
        effortOutstanding = pick
        scope.launch {
            val result = if (pick.model.isBlank()) null else karga.chat.switchModel(pick.model, pick.slug, pick.level.wire)
            if (result is ModelSwitch.Switched) {
                if (effortOutstanding == pick) effortOutstanding = null
                return@launch
            }
            if (result == ModelSwitch.Unconfirmed) return@launch
            if (effortOutstanding != pick) return@launch
            effortOutstanding = null
            val key = KargaModelMenu.effortKey(pick.slug, pick.model)
            if (pick.before == null) effortMemory.remove(key) else effortMemory[key] = pick.before
            prefs.edit().apply { if (pick.before == null) remove(key) else putString(key, pick.before) }.apply()
            effort = KargaEffort.fromWire(pick.before)
            // the line must not claim a change that did not happen
            effortLine = KargaModelCopy.effortRefused().line
            if (tap) onToast(KargaModelCopy.EFFORT_FAILED)
        }
    }
    LaunchedEffect(modelSheet) {
        if (modelSheet) {
            modelsLoading = true
            // bounded: a list that never comes back ends as "could not load", not as an endless "Loading models"
            val load = loadModelMenu(MODEL_MENU_TIMEOUT_MS) { karga.chat.modelChoices() }
            modelChoices = (load as? ModelMenuLoad.Loaded)?.choices
            modelsFailed = load is ModelMenuLoad.Failed
            modelsLoading = false
            effortWire = karga.chat.reasoningEffort()
            effort = KargaEffort.fromWire(effortWire)
        }
    }
    // a chat that is opened or started fresh shows its own model again
    LaunchedEffect(openId) {
        chatModel = null
        // an effort pick still on its way belonged to the chat that was left; the switch is Hermes' own setting and keeps its
        effortOutstanding = null
        // K58: the demo answers the context for the chat on screen, so it is told which one before the read
        demo?.showing(openId)
        usage = karga.chat.contextUsage()
        // the top bar names the effort
        effortWire = karga.chat.reasoningEffort()
    }
    // The reasoning switch follows the server: read when a chat opens and again whenever the connection is back.
    // A toggle that got no answer goes out once more first, so the switch catches up without being touched again.
    LaunchedEffect(openId, connection) {
        if (connection == ConnectionNote.Online) {
            if (reasoningPending) sendReasoning(showReasoning, reasoningEpoch, tap = false)
            effortOutstanding?.let { sendEffort(it, tap = false) }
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
    // the model Hermes is set to use: the top bar's title before a reply reports its own; re-read when the connection is back
    var configuredModel by remember { mutableStateOf<String?>(null) }
    // the top bar's name waits on a placeholder until the first read has answered (or failed): never "Not shared" first
    var modelRead by remember { mutableStateOf(false) }
    LaunchedEffect(connection) {
        if (connection == ConnectionNote.Online) {
            karga.chat.defaultModel()?.let { configuredModel = it }
            modelRead = true
        }
    }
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
                onOpenId(null)
                chatModel = null
            },
        )
    }
    LaunchedEffect(Unit) { runner.watchGoalLines() }
    // another chat on screen is another goal; a returning connection only reads the same one again
    LaunchedEffect(openId) { runner.forgetGoal() }
    LaunchedEffect(openId, connection) {
        if (connection == ConnectionNote.Online) runner.hydrate()
    }
    KargaChatScreen(
        state = if (showReasoning) state else state.copy(turns = state.turns.map { it.copy(reasoning = null) }),
        model = topBarModelLabel(chatModel ?: usage?.model, configuredModel, effortWire)
            .takeUnless { it == com.karga.android.ui.karga.kit.KARGA_NOT_SHARED && !modelRead }.orEmpty(),
        subtitle = statusLabel ?: topBarStatusLabel(connection),
        // K58: "Demo" is not a connection, so its dot is neutral rather than the online green
        statusDot = if (demo == null) null else com.karga.android.theme.KargaTokenColors.iconSecondary,
        suggestions = KARGA_STARTERS,
        media = media,
        // files are claimed under the chat that is open (a chat opened from the list is its stored id)
        mediaSession = { openId ?: karga.chat.mediaSessionId() },
        mediaScope = mediaScope,
        onOpenImage = { file ->
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW)
                        .setDataAndType(uri, "image/*")
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
            }
        },
        dictationOn = dictationOn,
        onDraftChange = karga.chat::edit,
        // the confirmation says "takes effect on your next message": once that message is sent, it has
        onSend = {
            effortLine = null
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
        localNotice = commandNotice ?: effortLine,
        localNoticeDetail = effortLine?.let { KargaModelCopy.EFFORT_TAKES_EFFECT },
        onNewChat = {
            karga.chat.newChat()
            onOpenId(null)
            chatModel = null
        },
        onMenu = onMenu,
        onModel = if (live) openModel else demoAsk,
        onSuggestion = { karga.chat.edit(it.title) },
        onAttach = {},
        onDictate = if (live) karga.host::micTapped else demoAsk,
        modifier = modifier,
        voice = ui.voice,
        takeNotice = ui.takeNotice,
        onVoiceCancel = karga.host::cancelRecording,
        onVoiceFinish = karga.host::finishRecording,
        micPermission = ui.micPermission,
        onMicAllow = { attachments.microphone() },
        onMicDeny = { karga.host.microphonePermissionAnswered(false) },
        onDictationChip = { review = true },
        // F09.01 → F09.05: Retry runs the clean-up again on the raw words
        onRetryRefinement = karga.chat::refine,
        dictationReview = review,
        onUseOriginal = karga.chat::useOriginal,
        onReviewClose = { review = false },
        // the demo shows the mic (its settings are not a server's), and a tap opens the sheet
        speech = if (live) speechForRoute(dictationOn, ui.speech) else KargaSpeech.Ready,
        onRetrySpeech = karga.host::retrySpeech,
        dictationSheet = ui.sheet,
        onDictationRetry = karga.host::retryTranscription,
        onDictationDiscard = karga.host::discardTranscription,
        onNotNow = karga.host::discardTranscription,
        onApproval = { karga.chat.answerApproval(it) },
        // Retry resends the latest prompt (F06.07). Copy, branch and the message sheet are not wired yet.
        onMessageAction = { action -> if (action == KargaMessageAction.Retry) karga.chat.retry() },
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
        compressedBefore = compressed?.before?.let { formatTokens(it) },
        compressedAfter = compressed?.after?.let { formatTokens(it) },
        compressedTurns = compressed?.turns ?: 0,
        // the saved toast is for a secret Hermes keeps (F13.01); a password is only sent for this session
        onSecretAnswer = { value, isPassword ->
            if (karga.chat.answerSecret(value) && value.isNotEmpty() && !isPassword) onToast(KargaSecretCopy.SAVED_TOAST)
        },
        onStop = { karga.chat.stop() },
        messageSheet = messageSheet,
        onMessageMore = { messageSheet = true },
        onMessageSheetClose = { messageSheet = false },
        onCopyText = { text ->
            clipboard.setText(AnnotatedString(text))
            onToast(KargaRouteCopy.COPIED)
        },
        toast = toast,
        onToastExpired = { onToast(null) },
    )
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
                onCompress = {
                    contextSheet = false
                    scope.launch {
                        karga.chat.compressContext()?.let { compressed = it }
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
        configuredModel = configuredModel,
        effort = effort,
        onEffort = { effort = it },
        onEffortWire = { effortWire = it },
        effortMemory = effortMemory,
        showReasoning = showReasoning,
        onToggleReasoning = toggleReasoning,
        onSendEffort = { sendEffort(it, tap = true) },
        onEffortLine = { effortLine = it },
        onToast = onToast,
    )
}

/** An effort pick on its way (F18.02): the level, the model it travels with, and the level it puts back on a refusal. */
private data class EffortPick(val model: String, val slug: String, val level: KargaEffort, val before: String?)

/**
 * The model sheet (F18.02–F18.03): the providers Hermes reports, the models of the one opened, the reasoning level
 * kept for the model in use, and the reasoning switch. The model, reasoning and context state that the top bar also
 * reads stays in [KargaChatStage]; the sheet changes it through its callbacks, and the stage owns every answer the
 * server gives (DG6 §30: the sheet only requests).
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
    effort: KargaEffort?,
    onEffort: (KargaEffort?) -> Unit,
    onEffortWire: (String?) -> Unit,
    /** The reasoning level kept for each model on this phone (KargaModelMenu.effortKey). */
    effortMemory: SnapshotStateMap<String, String>,
    /** The reasoning switch as the stage holds it: this phone's intent, which the server confirms. */
    showReasoning: Boolean,
    /** The switch was tapped; the stage keeps the intent and asks Hermes. */
    onToggleReasoning: () -> Unit,
    /** A picked effort with its model, sent by the stage: it owns the answer (taken, refused, or none). */
    onSendEffort: (EffortPick) -> Unit,
    /** The Telegram-style in-chat line confirming a reasoning-effort change (KargaModelCopy.effortSetLine). */
    onEffortLine: (String?) -> Unit,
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
            // the model's own reasoning level travels with the switch, so the next reply uses it
            val level = KargaModelMenu.effortFor(effortMemory, pick.slug, pick.model)
            val leaving = chatModel
            scope.launch {
                val result = chat.switchModel(pick.model, pick.slug, level, confirm = confirmed)
                switching = null
                onToast(
                    when (result) {
                        is ModelSwitch.Switched -> {
                            onChatModel(result.model)
                            // the model left behind is one tap away too
                            leaving?.let { name -> KargaModelMenu.recents(prefs).firstOrNull { it.name == name }?.let { KargaModelMenu.remember(prefs, it) } }
                            KargaModelMenu.remember(prefs, KargaRecentModel(result.model, pick.slug, pick.providerName))
                            // open, the check moving is the confirmation (V, 2026-11-26); closed mid-switch, or held
                            // until the running reply ends, it needs a word
                            if (result.deferred || !sheetOpen) KargaModelCopy.switchedToast(result.model) else null
                        }
                        is ModelSwitch.NeedsConfirmation -> {
                            confirmSwitch = pick.copy(message = result.message)
                            null
                        }
                        // a model pick keeps its word when the answer is lost too: the top bar names the model in use again when the connection is back
                        ModelSwitch.Unconfirmed, null -> KargaModelCopy.SWITCH_FAILED
                    },
                )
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
            // the model in use and its provider; the reasoning level shown is the one kept for that model
            val inUseSlug = menu?.rows?.firstOrNull { it.model == inUse }?.providerSlug ?: menu?.provider.orEmpty()
            val shownEffort = KargaEffort.fromWire(KargaModelMenu.effortFor(effortMemory, inUseSlug, inUse.orEmpty())) ?: effort
            val inUseProvider = menu?.rows?.firstOrNull { it.model == inUse }?.providerName ?: providers.firstOrNull { it.slug == inUseSlug }?.name
            var recentsVersion by remember { mutableStateOf(0) }
            val recents = remember(recentsVersion, inUse) { KargaModelMenu.recents(prefs).filterNot { it.name == inUse }.take(KargaModelMenu.RECENT_COUNT) }
            // this chat's model is known before the list arrives (the top bar names it), so the quick list never waits;
            // its provider's name comes from the list, or from this phone's recents until the list is in
            val storedRecents = remember(recentsVersion) { KargaModelMenu.recents(prefs) }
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
                effort = shownEffort,
                showReasoning = showReasoning,
                onSelect = { row -> switchTo(row.name, opened?.slug.orEmpty(), opened?.name.orEmpty()) },
                onEffort = { level ->
                    // the level is kept for the model in use and sent with it; a refused switch puts the old level back
                    val model = inUse.orEmpty()
                    val key = KargaModelMenu.effortKey(inUseSlug, model)
                    val before = KargaModelMenu.effortFor(effortMemory, inUseSlug, model)
                    effortMemory[key] = level.wire
                    prefs.edit().putString(key, level.wire).apply()
                    onEffort(level)
                    onEffortWire(level.wire)
                    // Telegram's shape: the sheet closes at once and the transcript carries the confirmation.
                    val pick = KargaModelCopy.effortPicked(level.wire)
                    onOpen(pick.sheetOpen)
                    onEffortLine(pick.line)
                    // the stage sends it and owns the answer: a refusal puts the level and the line back, no answer keeps both
                    onSendEffort(EffortPick(model, inUseSlug, level, before))
                },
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
