package com.karga.android.debug

import androidx.compose.runtime.Composable
import com.karga.android.pairing.Refusal
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TurnReasoning
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.KargaWelcomeScreen
import com.karga.android.ui.karga.chat.KargaApprovalScope
import com.karga.android.ui.karga.chat.KargaApprovalState
import com.karga.android.ui.karga.chat.KargaDictationSheet
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaSpeech
import com.karga.android.ui.karga.chat.KargaSuggestion
import com.karga.android.ui.karga.chat.KargaVoiceState
import com.karga.android.ui.karga.pairing.CameraFeed
import com.karga.android.ui.karga.pairing.KargaCameraBlockedScreen
import com.karga.android.ui.karga.pairing.KargaConfirmScreen
import com.karga.android.ui.karga.pairing.KargaRefusalScreen
import com.karga.android.ui.karga.pairing.KargaScanScreen
import com.karga.android.ui.karga.pairing.KargaExpiredScreen
import com.karga.android.ui.karga.pairing.KargaPairedScreen
import com.karga.android.ui.karga.pairing.KargaPasteError
import com.karga.android.ui.karga.pairing.KargaPasteLinkScreen
import com.karga.android.ui.karga.pairing.KargaPermissionScreen
import com.karga.android.ui.karga.pairing.KargaUnreachableScreen
import com.karga.android.ui.onboarding.SplashScreen

/** One state from the approved Figma frames, with fixed sample data. Debug builds only. */
internal class DebugState(val group: String, val name: String, val render: @Composable () -> Unit)

private const val QUESTION = "Why did the nightly backup fail?"
private const val ANSWER = "The disk is 98% full, so the nightly job stopped.\n\nFree space by pruning the oldest snapshots first."
private const val PROMPT = "Check why the nightly backup failed and tell me how much space we can free."
private const val RAW = "uh check why the the nightly backup failed and uh tell me how much space we can free"
private const val APPENDED = "Check the nightly backup. Also check the photo sync job."
private const val APPENDED_RAW = "uh check the nightly backup also the photo sync job"

private val suggestions = listOf(
    KargaSuggestion("Check my server", "disk, services, backups"),
    KargaSuggestion("Summarize my inbox", "since yesterday"),
    KargaSuggestion("Continue the NAS plan", "from Tuesday"),
    KargaSuggestion("What runs tonight?", "scheduled automations"),
)
private val reasoning = TurnReasoning("Thought for 6s", "The job log ends with \"No space left on device\". Check disk usage first, then list old snapshots before proposing deletion.")
private val readLog = ToolCall(
    ToolCall.Kind.File, "Read log", "/var/log/backup/nightly.log", running = false,
    detail = ToolDetail("Read log", "file · 0.1 s", "path", "/var/log/backup/nightly.log", "No space left on device"),
)
private val df = ToolCall(
    ToolCall.Kind.Terminal, "Ran command", "df -h /var/backups", running = false,
    detail = ToolDetail(
        "Ran command", "terminal · 1.4 s · exit 0", "bash", "df -h /var/backups",
        "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%",
    ),
)
private val runningDf = ToolCall(ToolCall.Kind.Terminal, "Running command", "df -h /var/backups", running = true)
/** F10.07: redacted values stay redacted as drawn; copy takes exactly this text. */
private val redactedDetail = ToolDetail(
    "Checked backup status", "request · completed", "request",
    "GET /backup/status\nAuthorization: [redacted]",
    "Status: available\nAccount: [redacted]",
)
private val refined = PromptSource.Dictated(RAW, PROMPT, DictationCleanup.Refined)
private val original = PromptSource.Dictated(RAW, PROMPT, DictationCleanup.Original)

/** The chat surface with fixed state, so each frame can be shown without a server. */
private fun chat(
    state: TypedChatState,
    dictationOn: Boolean = true,
    voice: KargaVoiceState = KargaVoiceState.Idle,
    review: Boolean = false,
    sheet: KargaDictationSheet? = null,
    speech: KargaSpeech = KargaSpeech.Ready,
    toolDetail: ToolDetail? = null,
    /** F10.04: the message actions sheet, open for the last reply. */
    messageSheet: Boolean = false,
    toast: String? = null,
    micPermission: Boolean = false,
    suggestionList: List<KargaSuggestion> = emptyList(),
    // the frames say "Good evening" (F05.03): fixed here, so a capture does not change with the hour it is taken in
    greeting: String = "Good evening",
): @Composable () -> Unit = {
    KargaChatScreen(
        state = state, model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = suggestionList, greeting = greeting,
        dictationOn = dictationOn, onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = {},
        onSuggestion = {}, onAttach = {}, onDictate = {},
        voice = voice, dictationReview = review, dictationSheet = sheet, speech = speech,
        toolDetail = toolDetail, messageSheetFor = state.turns.lastOrNull().takeIf { messageSheet }, toast = toast,
        micPermission = micPermission, serverName = "studio",
    )
}

internal fun karga_states(): List<DebugState> = listOf(
    // The one state a paired phone never reaches on its own: the first-run splash.
    DebugState("First run F00", "F00.01 splash", { SplashScreen(onDone = {}) }),
    DebugState("Chat F05–F06", "F05.03 home, dictation off", chat(TypedChatState(), dictationOn = false, suggestionList = suggestions)),
    DebugState("Chat F05–F06", "F06.01 home, dictation on", chat(TypedChatState(), suggestionList = suggestions)),
    DebugState("Chat F05–F06", "F06.02 typing", chat(TypedChatState(draft = PROMPT))),
    DebugState("Chat F05–F06", "F06.03 thinking", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, status = TypedChatTurn.Status.Sending))))),
    DebugState("Chat F05–F06", "F06.04 working", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, status = TypedChatTurn.Status.Sending, reasoning = TurnReasoning("Thinking"), tools = listOf(readLog, runningDf)))))),
    DebugState("Chat F05–F06", "F06.05 streaming", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = "The disk is 98% full, so the nightly job", status = TypedChatTurn.Status.Sending))))),
    DebugState("Chat F05–F06", "F06.06 done", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = ANSWER, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df))))))
    ,
    DebugState("Chat F05–F06", "F06.07 reply interrupted", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = "The backup stopped at 03:12: the disk was full. /var/backups is at 98%", status = TypedChatTurn.Status.Interrupted, reasoning = reasoning, tools = listOf(readLog, df)))))),
    DebugState("Voice F07", "F07.02 microphone permission", chat(TypedChatState(), micPermission = true)),
    DebugState("Voice F07", "F07.03 recording", chat(TypedChatState(), voice = KargaVoiceState.Recording("0:07"))),
    DebugState("Voice F07", "F07.04 transcribing", chat(TypedChatState(), voice = KargaVoiceState.Transcribing)),
    DebugState("Voice F07", "F07.05 draft, refined", chat(TypedChatState(draft = PROMPT, draftSource = refined))),
    DebugState("Voice F07", "F07.06 sent, dictated", chat(TypedChatState(turns = listOf(TypedChatTurn(PROMPT, status = TypedChatTurn.Status.Sending, source = refined))))),
    DebugState("Voice F07", "F07.07 append to typed text", chat(TypedChatState(draft = APPENDED, draftSource = PromptSource.Dictated(APPENDED_RAW, APPENDED, DictationCleanup.Refined, typedPrefix = "Check the nightly backup. ")))),
    DebugState("Dictation F08", "F08.02 review, refined", chat(TypedChatState(draft = PROMPT, draftSource = refined), review = true)),
    DebugState("Dictation F08", "F08.03 original chip", chat(TypedChatState(draft = RAW, draftSource = original))),
    DebugState("Dictation F08", "F08.04 sent, original", chat(TypedChatState(turns = listOf(TypedChatTurn(RAW, status = TypedChatTurn.Status.Sending, source = original))))),
    DebugState("Dictation F08", "F08.05 review from original", chat(TypedChatState(draft = RAW, draftSource = original), review = true)),
    DebugState("Trouble F09", "F09.01 not refined", chat(TypedChatState(draft = RAW, draftSource = PromptSource.Dictated(RAW, null, DictationCleanup.NotRefined)))),
    DebugState("Trouble F09", "F09.02 transcription failed", chat(TypedChatState(), voice = KargaVoiceState.Transcribing, sheet = KargaDictationSheet.TranscriptionFailed)),
    DebugState("Trouble F09", "F09.03 microphone off", chat(TypedChatState(), sheet = KargaDictationSheet.MicDenied)),
    DebugState("Trouble F09", "F09.04 speech unavailable", chat(TypedChatState(), speech = KargaSpeech.Unavailable)),
    DebugState("Trouble F09", "F09.05 refining", chat(TypedChatState(draft = RAW, draftSource = PromptSource.Dictated(RAW, null, DictationCleanup.Refining)))),
    DebugState("Trouble F09", "F09.06 checking speech", chat(TypedChatState(), speech = KargaSpeech.Checking)),
    DebugState("Agent F10", "F10.01 working", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, status = TypedChatTurn.Status.Sending, reasoning = TurnReasoning("Thinking"), tools = listOf(readLog, runningDf)))))),
    DebugState("Agent F10", "F10.02 reasoning (tap to open)", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df)))))),
    DebugState("Agent F10", "F10.03 tool detail", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = ANSWER, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df)))), toolDetail = df.detail)),
    DebugState("Agent F10", "F10.07 redacted tool detail", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = ANSWER, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df)))), toolDetail = redactedDetail)),
    DebugState("Agent F10", "F10.04 message actions", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = ANSWER, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df)))), messageSheet = true)),
    DebugState("Agent F10", "F10.05 copied toast", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = ANSWER, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df)))), toast = "Copied")),
    DebugState("Agent F10", "F10.06 branched toast", chat(TypedChatState(turns = listOf(TypedChatTurn(QUESTION, reply = ANSWER, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df)))), toast = "New chat started from this reply")),
    DebugState("Agent F11", "F11.01 approval needed", { ApprovalFlowScene(state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true) }),
    DebugState("Agent F11", "F11.02 more approval options", { ApprovalFlowScene(state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true, overlay = ApprovalOverlay.Options) }),
    DebugState("Agent F11", "F11.03 always allow confirm", { ApprovalFlowScene(state = KargaApprovalState.Pending, tool = KargaToolStatus.Waiting, cardFirst = false, busy = true, overlay = ApprovalOverlay.AlwaysDialog) }),
    DebugState("Agent F11", "F11.04 always allowed, running", { ApprovalFlowScene(state = KargaApprovalState.Allowed(KargaApprovalScope.Always, "studio"), tool = KargaToolStatus.Running, cardFirst = true, busy = true) }),
    DebugState("Agent F11", "F11.05 done", { ApprovalFlowScene(state = KargaApprovalState.Allowed(KargaApprovalScope.Always, "studio"), tool = KargaToolStatus.Done, cardFirst = true, busy = false, replyDone = true) }),
    DebugState("Agent F14", "F14.01 typing while busy", { BusyFlowScene(BusyFrame.Typing) }),
    DebugState("Agent F14", "F14.02 busy mode sheet", { BusyFlowScene(BusyFrame.ModeSheet) }),
    DebugState("Agent F14", "F14.03 queued message", { BusyFlowScene(BusyFrame.Queued) }),
    DebugState("Agent F14", "F14.04 stopped turn", { BusyFlowScene(BusyFrame.Stopped) }),
    DebugState("Agent F14", "F14.05 queue draft", { BusyFlowScene(BusyFrame.QueueDraft) }),
    DebugState("Agent F14", "F14.06 interrupt draft", { BusyFlowScene(BusyFrame.InterruptDraft) }),
    DebugState("Agent F13", "F13.01 secret requested", { SecretFlowScene(SecretFrame.Secret) }),
    DebugState("Agent F13", "F13.02 secret saved", { SecretFlowScene(SecretFrame.Saved) }),
    DebugState("Agent F13", "F13.03 sudo password", { SecretFlowScene(SecretFrame.Sudo) }),
    DebugState("Agent F15", "F15.01 started in the background", { BackgroundFlowScene(BackgroundFrame.Start) }),
    DebugState("Agent F15", "F15.02 tasks", { BackgroundFlowScene(BackgroundFrame.Tasks) }),
    DebugState("Agent F15", "F15.03 task detail", { BackgroundFlowScene(BackgroundFrame.Detail) }),
    DebugState("Agent F15", "F15.03 task finished", { BackgroundFlowScene(BackgroundFrame.DetailFinished) }),
    DebugState("Agent F15", "F15.03 task stopped", { BackgroundFlowScene(BackgroundFrame.DetailStopped) }),
    DebugState("Agent F15", "F15.05 result", { BackgroundFlowScene(BackgroundFrame.Result) }),
    DebugState("Agent F19", "F19.01 empty chat", { AttachFlowScene(AttachFrame.Home) }),
    DebugState("Agent F19", "F19.02 attach menu", { AttachFlowScene(AttachFrame.Sheet) }),
    DebugState("Agent F19", "F19.03 uploading", { AttachFlowScene(AttachFrame.Uploading) }),
    DebugState("Agent F19", "F19.04 ready", { AttachFlowScene(AttachFrame.Ready) }),
    DebugState("Agent F19", "F19.05 sent", { AttachFlowScene(AttachFrame.Sent) }),
    DebugState("Agent F19", "F19.06 upload failed", { AttachFlowScene(AttachFrame.Failed) }),
    DebugState("Agent F20", "F20.01 slash palette", { SlashFlowScene(SlashFrame.Palette) }),
    DebugState("Agent F20", "F20.02 palette filtered", { SlashFlowScene(SlashFrame.Filtered) }),
    DebugState("Agent F20", "F20.03 goal typed", { SlashFlowScene(SlashFrame.GoalTyped) }),
    DebugState("Agent F20", "F20.04 goal active", { SlashFlowScene(SlashFrame.GoalActive) }),
    // not a frame: the first live run's long goal, to see the banner grow on a device
    DebugState("Agent F20", "F20.04 goal long title (live)", { SlashFlowScene(SlashFrame.GoalLong) }),
    DebugState("Agent F21", "F21.01 context near the limit", { ContextFlowScene(ContextFrame.Tight) }),
    DebugState("Agent F21", "F21.02 context sheet", { ContextFlowScene(ContextFrame.Sheet) }),
    DebugState("Agent F21", "F21.03 compressing", { ContextFlowScene(ContextFrame.Compressing) }),
    DebugState("Agent F21", "F21.04 compressed", { ContextFlowScene(ContextFrame.Compressed) }),
    DebugState("Agent F22", "F22.01 automations", { AutomationFlowScene(AutomationFrame.List) }),
    DebugState("Agent F22", "F22.02 automation detail", { AutomationFlowScene(AutomationFrame.Detail) }),
    DebugState("Agent F22", "F22.03 task", { AutomationFlowScene(AutomationFrame.Task) }),
    DebugState("Agent F22", "F22.04 schedule-weekly", { AutomationFlowScene(AutomationFrame.ScheduleWeekly) }),
    DebugState("Agent F22", "F22.05 time-picker", { AutomationFlowScene(AutomationFrame.TimePicker) }),
    DebugState("Agent F22", "F22.06 schedule-interval", { AutomationFlowScene(AutomationFrame.ScheduleInterval) }),
    DebugState("Agent F22", "F22.07 schedule-once", { AutomationFlowScene(AutomationFrame.ScheduleOnce) }),
    DebugState("Agent F22", "F22.08 date-picker", { AutomationFlowScene(AutomationFrame.DatePicker) }),
    DebugState("Agent F22", "F22.09 review", { AutomationFlowScene(AutomationFrame.Review) }),
    DebugState("Agent F22", "F22.10 schedule-check-failed", { AutomationFlowScene(AutomationFrame.ReviewFailed) }),
    DebugState("Agent F22", "F22.11 save-unconfirmed", { AutomationFlowScene(AutomationFrame.ReviewUnconfirmed) }),
    DebugState("Agent F23", "F23.01 skills", { CapabilityScene(CapabilityTab.Skills) }),
    DebugState("Agent F23", "F23.02 tools", { CapabilityScene(CapabilityTab.Tools) }),
    DebugState("Agent F23", "F23.03 MCP servers", { CapabilityScene(CapabilityTab.Mcp) }),
    DebugState("Agent F23", "F23.04 memory", { CapabilityScene(CapabilityTab.Memory) }),
    DebugState("Agent F24", "F24.01 drawer to settings", { ChatsFlowScene(ChatsFrame.Drawer) }),
    DebugState("Agent F24", "F24.02 settings", { SettingsFlowScene(SettingsFrame.Settings) }),
    DebugState("Agent F24", "F24.03 approval mode", { SettingsFlowScene(SettingsFrame.Approvals) }),
    DebugState("Agent F24", "F24.04 theme", { SettingsFlowScene(SettingsFrame.Theme) }),
    DebugState("Setup F25", "F25.01 dictation off", { SetupFlowScene(SetupFrame.DictationOff) }),
    DebugState("Setup F25", "F25.02 how to set up dictation", { SetupFlowScene(SetupFrame.HowTo) }),
    DebugState("Setup F25", "F25.03 dictation ready", { SetupFlowScene(SetupFrame.DictationReady) }),
    DebugState("Setup F25", "F25.04 mic appears", { SetupFlowScene(SetupFrame.MicAppears) }),
    DebugState("Connection F26", "F26.01 reconnecting", { SetupFlowScene(SetupFrame.Reconnecting) }),
    DebugState("Connection F26", "F26.02 offline", { SetupFlowScene(SetupFrame.Offline) }),
    DebugState("Connection F26", "F26.03 Hermes not running", { SetupFlowScene(SetupFrame.HermesDown) }),
    DebugState("Connection F26", "F26.04 back online", { SetupFlowScene(SetupFrame.BackOnline) }),
    DebugState("Servers F27", "F27.01 servers", { SetupFlowScene(SetupFrame.Servers) }),
    DebugState("Servers F27", "F27.02 server detail", { SetupFlowScene(SetupFrame.ServerDetail) }),
    DebugState("Servers F27", "F27.03 unpair", { SetupFlowScene(SetupFrame.Unpair) }),
    DebugState("Servers F27", "F27.04 switch server", { SetupFlowScene(SetupFrame.SwitchServer) }),
    DebugState("Data F28", "F28.01 table in chat", { DataFlowScene(DataFrame.TableInChat) }),
    DebugState("Data F28", "reply table, wide and long", { DataFlowScene(DataFrame.ReplyTableWide) }),
    DebugState("Data F28", "F28.02 server inventory", { DataFlowScene(DataFrame.Inventory) }),
    DebugState("Data F28", "F28.03 retention columns", { DataFlowScene(DataFrame.Retention) }),
    DebugState("Data F29", "F29.01 storage breakdown", { DataFlowScene(DataFrame.Breakdown) }),
    DebugState("Data F29", "F29.02 weekly trend", { DataFlowScene(DataFrame.Trend) }),
    DebugState("Data F29", "F29.03 daily values", { DataFlowScene(DataFrame.Daily) }),
    DebugState("Agent F17", "F17.01 chat", { ChatsFlowScene(ChatsFrame.Chat) }),
    DebugState("Agent F17", "F17.02 drawer", { ChatsFlowScene(ChatsFrame.Drawer) }),
    DebugState("Agent F17", "F17.03 search", { ChatsFlowScene(ChatsFrame.Search) }),
    DebugState("Agent F17", "F17.04 chat actions", { ChatsFlowScene(ChatsFrame.Actions) }),
    DebugState("Agent F17", "F17.05 delete chat", { ChatsFlowScene(ChatsFrame.Delete) }),
    DebugState("Agent F18", "F18.01 chat, Sonnet 4.5", { ModelFlowScene(ModelFrame.Chat) }),
    DebugState("Agent F18", "F18.02 model sheet", { ModelFlowScene(ModelFrame.Sheet) }),
    // not a frame: the sheet in the moment before its reads are back (K56)
    DebugState("Agent F18", "F18.02 model sheet, footer reading", { ModelFlowScene(ModelFrame.SheetReading) }),
    DebugState("Agent F18", "F18.03 switched to Opus 4.1", { ModelFlowScene(ModelFrame.Switched) }),
    DebugState("Agent F18", "F18.05 set as default for new chats", { ModelFlowScene(ModelFrame.DefaultSheet) }),
    DebugState("Agent F18", "F18.06 make this your default", { ModelFlowScene(ModelFrame.DefaultDialog) }),
    DebugState("Agent F18", "F18.07 default saved", { ModelFlowScene(ModelFrame.DefaultSaved) }),
    DebugState("Agent F12", "F12.01 clarify, no choice yet", { ClarifyFlowScene(ClarifyFrame.Unselected) }),
    DebugState("Agent F12", "F12.01 clarify question", { ClarifyFlowScene(ClarifyFrame.Question) }),
    DebugState("Agent F12", "F12.02 own answer", { ClarifyFlowScene(ClarifyFrame.OwnAnswer) }),
    DebugState("Agent F12", "F12.03 answered", { ClarifyFlowScene(ClarifyFrame.Answered) }),
    DebugState("Pairing F01–F04", "F01.01 welcome", { KargaWelcomeScreen(onScanCode = {}, onPasteLink = {}) }),
    DebugState("Pairing F01–F04", "F01.02 camera permission", { KargaPermissionScreen(onAllow = {}, onDeny = {}) }),
    DebugState("Pairing F01–F04", "F01.04 confirm", {
        // The frames' own sample address, as the design shows it; never a real server's.
        KargaConfirmScreen(
            serverName = "studio", address = "100.64.0.9:8904", profile = null, dictation = null, expiresIn = null,
            deviceName = "phone-test", onDeviceName = {}, onPair = {}, onCancel = {},
        )
    }),
    DebugState("Pairing F01–F04", "F01.06 paired, dictation unknown", { KargaPairedScreen(serverName = "studio", profile = null, dictation = null, model = null, device = "phone-test", onStart = {}) }),
    DebugState("Pairing F01–F04", "F05.02 paired, no dictation", { KargaPairedScreen(serverName = "studio", profile = null, dictation = null, model = null, device = "phone-test", onStart = {}, dictationReady = false) }),
    DebugState("Pairing F01–F04", "F02.02 paste a link", { KargaPasteLinkScreen(value = "", onValueChange = {}, onBack = {}, onContinue = {}) }),
    DebugState("Pairing F01–F04", "F02.05 link malformed", { KargaPasteLinkScreen(value = "studio:8904", onValueChange = {}, onBack = {}, onContinue = {}, error = KargaPasteError.Malformed) }),
    DebugState("Pairing F01–F04", "F02.06 link used or expired", { KargaPasteLinkScreen(value = "karga-pair://studio:8904/phone/…?v=1", onValueChange = {}, onBack = {}, onContinue = {}, error = KargaPasteError.UsedOrExpired) }),
    DebugState("Pairing F01–F04", "F03.02 code expired", { KargaExpiredScreen(serverName = "studio", onScanAgain = {}, onPasteLink = {}) }),
    DebugState("Pairing F01–F04", "F04.03 server unreachable", { KargaUnreachableScreen(serverName = "studio", onTryAgain = {}, onOpenTailscale = {}) }),
    DebugState("Pairing F01–F04", "F01.08 camera starting", { KargaScanScreen(onClose = {}, onPasteLink = {}, feed = CameraFeed.STARTING) }),
    DebugState("Pairing F01–F04", "F01.09 no camera feed", { KargaScanScreen(onClose = {}, onPasteLink = {}, feed = CameraFeed.NO_FEED) }),
    DebugState("Pairing F01–F04", "F01.10 camera access off", { KargaCameraBlockedScreen(onClose = {}, onScanAgain = {}, onPasteLink = {}) }),
    DebugState("Pairing F01–F04", "F04.06 phone key not verified", { KargaRefusalScreen(reason = Refusal.SignatureRejected, onTryAgain = {}) }),
    DebugState("Pairing F01–F04", "F04.07 code no longer active", { KargaRefusalScreen(reason = Refusal.NoSession, onTryAgain = {}) }),
    DebugState("Pairing F01–F04", "F04.08 pairing request refused", { KargaRefusalScreen(reason = Refusal.BadRequest, onTryAgain = {}) }),
    DebugState("Pairing F01–F04", "F04.09 too many attempts", { KargaRefusalScreen(reason = Refusal.RateLimited, onTryAgain = {}) }),
)
