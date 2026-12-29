package com.karga.android.ui.chat

import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.shownReady
import com.karga.android.ui.karga.kit.kargaPopIn
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.key
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.chat.KargaAlwaysAllowDialog
import com.karga.android.ui.karga.chat.KargaAttachSheet
import com.karga.android.ui.karga.chat.KargaCompressedRow
import com.karga.android.ui.karga.chat.KargaCompressingRow
import com.karga.android.ui.karga.chat.KargaConnectionCopy
import com.karga.android.ui.karga.chat.connectionNoticeText
import com.karga.android.ui.karga.chat.KargaGoal
import com.karga.android.ui.karga.chat.KargaGoalCopy
import com.karga.android.ui.karga.chat.KargaNoticeBanner
import com.karga.android.ui.karga.chat.KargaNoticeTone
import com.karga.android.ui.karga.chat.KargaCommand
import com.karga.android.ui.karga.chat.KargaCommandPalette
import com.karga.android.ui.karga.chat.KargaContextCopy
import com.karga.android.ui.karga.chat.KargaAttachmentStrip
import com.karga.android.ui.karga.chat.KargaSentAttachment
import com.karga.android.ui.karga.chat.KargaApprovalCard
import com.karga.android.ui.karga.chat.KargaApprovalOptionsSheet
import com.karga.android.ui.karga.chat.KargaSecretCopy
import com.karga.android.ui.karga.chat.KargaSecretSheet
import com.karga.android.ui.karga.chat.KargaClarifyAnswered
import com.karga.android.ui.karga.chat.KargaClarifyCard
import com.karga.android.ui.karga.chat.KargaClarifySelection
import com.karga.android.ui.karga.chat.KargaApprovalScope
import com.karga.android.ui.karga.chat.KargaApprovalState
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaChatCopy
import com.karga.android.ui.karga.chat.KargaMessageAction
import com.karga.android.ui.karga.chat.KargaMessageSheet
import com.karga.android.ui.karga.chat.KargaToast
import com.karga.android.ui.karga.chat.KargaWarningBanner
import com.karga.android.ui.karga.chat.KargaToolDetailSheet
import com.karga.android.ui.karga.chat.KargaDictationChip
import com.karga.android.ui.karga.chat.KargaChatEmpty
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaVoiceComposer
import com.karga.android.ui.karga.chat.KargaVoiceState
import com.karga.android.ui.karga.kit.KargaCanvas
import com.karga.android.ui.karga.kit.KargaPermissionOverlay
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.rememberKargaMetrics
import com.karga.android.ui.karga.chat.KargaDictationReview
import com.karga.android.ui.karga.chat.KargaChipTone
import com.karga.android.ui.karga.chat.KargaDictationSheet
import com.karga.android.ui.karga.chat.KargaDictationTroubleSheet
import com.karga.android.ui.karga.chat.KargaSpeechBanner
import com.karga.android.ui.karga.chat.KargaSpeech
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaReviewNotice
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.chat.KargaClarifyCopy

/** Copy for states the Figma does not draw yet (see docs/design/karga-android-design-requests.md). */
internal object KargaChatStateCopy {
    const val INTERRUPTED = "Reply interrupted. Your message is still here."

    /** The plain account for a failed turn Hermes wrote no reason for (karga-dev #13). */
    const val FAILED = "Reply failed. Your message is still here."

    /**
     * What a failed turn's banner says: Hermes' own account when it sent one (its `error` copy: a title, a
     * `Details:` line with the provider's words, a next step), else [FAILED]. The banner has a Retry button, so the
     * next step Hermes writes for the terminal (`/retry`, `/model`) is not repeated: the lines that name it go.
     */
    fun failed(reason: String?): String {
        val kept = reason?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() && !it.terminalHint() }?.joinToString("\n")
        return kept?.takeIf { it.isNotEmpty() } ?: FAILED
    }

    // Hermes' turn_error_text: "Send /retry, or switch with /model.", "Wait a moment, then /retry.", "Run /compress, then /retry."
    private fun String.terminalHint(): Boolean =
        contains("/retry") || contains("/model") || contains("/compress") || contains("/new")
}

/**
 * The chat surface on the approved Figma frames (F05.03 home, F06.06 done). Data arrives as
 * [state] and callbacks; nothing here talks to a server. [dictationOn] decides the composer's
 * primary action: the mic (F06) or the send arrow (F05).
 */
@Composable
internal fun KargaChatScreen(
    state: TypedChatState,
    model: String,
    subtitle: String,
    /** The status dot's colour when it is not the connection's (K58: the demo says "Demo" over a neutral dot). */
    statusDot: Color? = null,
    /** F39.01: another bot needs you — an 8 dp warning badge on the menu button. */
    menuBadge: Boolean = false,
    dictationOn: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onNewChat: () -> Unit,
    onMenu: () -> Unit,
    onModel: (() -> Unit)?,
    onDictate: () -> Unit,
    modifier: Modifier = Modifier,
    onStop: () -> Unit,
    /** Voice in progress (F07.03 recording, F07.04 transcribing) replaces the composer. */
    voice: KargaVoiceState = KargaVoiceState.Idle,
    /** F32.02 / F32.03: the banner above the composer for a take recorded through a lost connection. */
    takeNotice: com.karga.android.ui.karga.chat.KargaTakeNotice? = null,
    /** Files and pictures Hermes sends (`MEDIA:` tags): the delivery engine, the session they are claimed under, the viewer (Flow 36). */
    media: com.karga.android.domain.MediaDelivery? = null,
    mediaSession: suspend () -> String?,
    /** Where downloads run: the app's scope, so a card scrolled away never stalls one. */
    mediaScope: kotlinx.coroutines.CoroutineScope = kotlinx.coroutines.GlobalScope,
    /** What decodes the reply's pictures, off the main thread; the chat keeps what it decoded. */
    pictureDecoder: com.karga.android.ui.karga.chat.PictureDecoder = com.karga.android.ui.karga.chat.rememberChatPictureDecoder(),
    /** A picture in a reply was tapped: the reply's pictures, in the order of their tags, and the one tapped. */
    onOpenPicture: (sessionId: String, pictures: List<String>, index: Int) -> Unit,
    onVoiceCancel: () -> Unit,
    onVoiceFinish: () -> Unit,
    /** Microphone permission request over the chat (F07.02). */
    micPermission: Boolean = false,
    serverName: String? = null,
    onMicAllow: () -> Unit,
    onMicDeny: () -> Unit,
    /** Opens the review sheet from the refined dictation chip (F08.01 → F08.02). */
    onDictationChip: (() -> Unit)? = null,
    /** The review sheet over the chat (F08.02). The caller opens it from [onDictationChip]. */
    dictationReview: Boolean = false,
    onUseOriginal: () -> Unit,
    onKeepRefined: () -> Unit,
    onReviewClose: () -> Unit,
    /**
     * An app-local line shown after the newest turn: a slash command's own output as Hermes answered it (F20.03).
     * Not a server message: never sent, never replayed. An effort change leaves nothing here (K74).
     */
    localNotice: String? = null,
    localNoticeDetail: String? = null,
    /** Cleanup failed on the dictated draft; the warning chip retries (F09.01). */
    onRetryRefinement: () -> Unit,
    /** Speech availability: the banner shows and the composer has no mic until it is confirmed ready (F09.04, F09.06). */
    speech: KargaSpeech = KargaSpeech.Ready,
    onRetrySpeech: () -> Unit,
    /** "Use refined" from the review opened on an original draft (F08.05). */
    onUseRefined: () -> Unit,
    /** The dictation notice sheet over the chat: transcription failed (F09.02) or mic off (F09.03). */
    dictationSheet: KargaDictationSheet? = null,
    onDictationRetry: () -> Unit,
    onDictationDiscard: () -> Unit,
    onOpenSettings: () -> Unit,
    onNotNow: () -> Unit,
    /** The empty chat's greeting for the time of day. The live chat reads the clock; the frames and their captures pass the frame's own line. */
    greeting: String = com.karga.android.ui.karga.chat.rememberKargaGreeting(),
    /** The tool detail sheet over the chat (F10.03), opened from a tool row that has a detail. */
    toolDetail: ToolDetail? = null,
    onToolOpen: (ToolCall) -> Unit,
    onToolDetailClose: () -> Unit,
    /** The message actions sheet (F10.04), open for the reply [messageSheetFor]; null: none is open. */
    messageSheetFor: TypedChatTurn? = null,
    /** BL-21: More under the reply [TypedChatTurn] it stands under; the caller opens the sheet for that turn. */
    onMessageMore: (TypedChatTurn) -> Unit,
    /** BL-21: an action under the reply it stands on, old or new; the caller performs it on that turn. */
    onMessageAction: (KargaMessageAction, TypedChatTurn) -> Unit,
    onMessageSheetClose: () -> Unit,
    /**
     * BL-21: whether Branch from here is offered under [TypedChatTurn]: on a wire that branches at a reply's row, under a
     * reply that has one; in the demo, under any (the tap asks). Where it is not, neither the icon nor the sheet's row is drawn.
     */
    offersBranch: (TypedChatTurn) -> Boolean,
    /** Copy from a reply, as it reads. The caller copies the text and sets the toast. */
    onCopyText: (String) -> Unit,
    /** The user's answer to the approval asked on a turn (F11.01): once, for the session, always, or deny. */
    onApproval: (TurnApprovalAnswer) -> Unit,
    /** The user's answer to the question Hermes asked on a turn (F12). An empty answer skips it. */
    onQuestionAnswer: (String) -> Unit,
    /** The value for a secret or password Hermes asked for (F13), and whether it was a password. Empty declines. */
    onSecretAnswer: (String, Boolean) -> Unit,
    /** The attach sheet's three sources (F19.01); the caller opens the picker or the camera. The sheet is the screen's own. */
    onAttachCamera: () -> Unit,
    onAttachPhotos: () -> Unit,
    onAttachFiles: () -> Unit,
    /** Removes a staged attachment from the draft (F19.04). */
    onAttachmentRemove: (Int) -> Unit,
    /** karga-dev #24, #21 (F44.06): Edit on a waiting message puts it back in the composer, its pictures to the strip. */
    onEditQueued: (Int) -> Unit,
    /** BL-11 (F44, W8): Edit on the message that waits for the connection puts it back in the composer; nothing goes out for it then. */
    onEditUnsent: () -> Unit,
    /** The connection as the chat shows it (todo #134): a notice above the composer while it is not online. */
    connection: ConnectionNote = ConnectionNote.Online,
    /** The context banner text when the chat is near its limit (F21, DG6 section 28); null hides it. */
    contextBanner: String? = null,
    onContextDetails: () -> Unit,
    /**
     * The chat's goal as Hermes reports it (F20.04); null hides the banner. Pause and Resume run Hermes' own
     * `/goal pause` and `/goal resume`.
     */
    goal: KargaGoal? = null,
    onGoalPause: () -> Unit,
    onGoalResume: () -> Unit,
    /**
     * BL-65: the compression of the chat on screen. [compressing]: the row that stands where the compressed row will
     * (F21.03) until the answer. The compressed row (F21.04) shows what is known: token counts before and after where
     * both are, the turns summarized where the server said so.
     */
    compressing: Boolean = false,
    /** The compressed row is on screen: a compression of this chat ended Done. */
    compressed: Boolean = false,
    compressedBefore: String? = null,
    compressedAfter: String? = null,
    compressedTurns: Int? = null,
    /** Slash commands for a draft that is one slash token (F20.01); tapping one fills the composer, never sends. */
    commands: List<KargaCommand> = emptyList(),
    /**
     * Copy from a tool block inside the tool detail sheet (F10.03). The caller copies the displayed text and
     * returns true on success. No toast: the sheet stays open and announces "Copied" (design requests, section 17).
     */
    onCopyToolText: (String) -> Boolean,
    /** A transient confirmation above the composer (F10.05, F10.06). It clears itself after 4 s. */
    toast: String? = null,
    onToastExpired: () -> Unit,
    /** BL-10: a stored chat could not be opened: the chat before stays on screen, a banner above the composer says so, and its Retry opens the chat again. */
    openFailed: Boolean = false,
    onRetryOpen: () -> Unit,
) {
    val metrics = rememberKargaMetrics()
    // open reasoning rows, keyed by turn index, so an open row stays open while the list scrolls
    val expandedReasoning = remember { mutableStateMapOf<Int, Boolean>() }
    // the question card's selection and own-answer text, by request id, so they survive recomposition
    val clarifySelection = remember { mutableStateMapOf<String, KargaClarifySelection>() }
    val clarifyOther = remember { mutableStateMapOf<String, String>() }
    // the approval's More sheet (F11.02) and the always-allow confirmation (F11.03), over the chat
    var approvalSheet by remember { mutableStateOf(false) }
    var alwaysAsk by remember { mutableStateOf(false) }
    // the secret sheet's typed value by request id, and whether the value is shown (F13)
    val secretText = remember { mutableStateMapOf<String, String>() }
    var secretRevealed by remember { mutableStateOf(false) }
    // the attach sheet opened from the composer's + (F19.01)
    var attachSheet by remember { mutableStateOf(false) }
    // F33: how many lines the draft wraps to in the composer, and whether it is open full screen
    var draftLines by remember { mutableStateOf(0) }
    var editingDraft by remember { mutableStateOf(false) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    Box(modifier.fillMaxSize()) {
    Column(
        Modifier
            .fillMaxSize()
            .background(KargaTokenColors.canvas)
            .windowInsetsPadding(WindowInsets.systemBars)
            // edge-to-edge with adjustResize: the composer must lift above the keyboard (todo #38)
            .imePadding(),
    ) {
        KargaChatTopBar(model = model, subtitle = subtitle, connection = connection, statusDot = statusDot, menuBadge = menuBadge, onMenu = onMenu, onModel = onModel, onNewChat = onNewChat)
        // K72: under the full-width top bar, everything reads in one column: the window's width on a phone, the
        // reading width, centred, on a wider window
        KargaReadingColumn {
            val rowModifier = Modifier.padding(start = metrics.gutter(16.dp), end = metrics.gutter(16.dp))
            if (compressing) {
                KargaCompressingRow(modifier = rowModifier)
            } else if (compressed) {
                KargaCompressedRow(before = compressedBefore, after = compressedAfter, turns = compressedTurns, modifier = rowModifier)
            }
            if (state.turns.isEmpty() && state.loadingChat) {
                Column(Modifier.fillMaxWidth().weight(1f)) {
                    // a stored chat on its way: the shape of a conversation, breathing, until its turns arrive
                    com.karga.android.ui.karga.chat.KargaChatSkeleton(Modifier.fillMaxWidth().weight(1f).padding(horizontal = metrics.gutter(16.dp)))
                    // BL-10: what was sent meanwhile waits here, as under a running reply
                    KargaWaitingWhileLoading(state.waiting, metrics::gutter, onEditQueued)
                    // the composer's line is shown here as on an empty chat (a shared file that waits, a send held for an upload)
                    KargaUnderLastTurn(localNotice, localNoticeDetail, state.composerNote, Modifier.padding(horizontal = metrics.gutter(16.dp)))
                }
            } else if (state.turns.isEmpty()) {
                Column(Modifier.fillMaxWidth().weight(1f)) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        // F05.04 / F06.02: the starters are replaced by the typed draft
                        KargaChatEmpty(greeting = greeting)
                    }
                    // a command's answer on a chat without turns (F20), or a line about the composer, is shown where the transcript shows it
                    KargaUnderLastTurn(localNotice, localNoticeDetail, state.composerNote, Modifier.padding(horizontal = metrics.gutter(16.dp)))
                }
            } else {
                // the stored session files are claimed under; looked up again as the chat moves on
                var mediaSessionNow by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(state.turns.size, state.busy) { mediaSessionNow = mediaSession() }
                // F31: the list follows a reply only while the reader is at its newest line
                val follow = com.karga.android.ui.karga.chat.rememberKargaChatFollow()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = metrics.gutter(16.dp)),
                    state = follow.list,
                    reverseLayout = true,
                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Bottom),
                ) {
                    // newest-at-bottom: this item is drawn beneath the last turn (reverseLayout)
                    if (localNotice != null || state.composerNote != null) {
                        item(key = "local-notice") { KargaUnderLastTurn(localNotice, localNoticeDetail, state.composerNote, Modifier.fillMaxWidth()) }
                    }
                    // karga-dev #24, #21: messages typed while a reply ran wait here, newest at the bottom, and go as the next turn.
                    // BL-11: behind a message that waits for the connection they say that, not "Queued"
                    state.waiting.asReversed().forEachIndexed { position, message ->
                        val index = state.waiting.lastIndex - position
                        item(key = "waiting-${state.turns.size}-$index") {
                            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                // what was staged with it sits on the user's side, above the text, as for a sent message (F19.05)
                                message.staged.filter { it.attachment.state == KargaAttachState.Ready }.forEach { KargaSentAttachment(it.attachment) }
                                KargaUserMessage(message.text, waits = true, line = if (state.unsent) KargaChatCopy.NOT_SENT_LINE else KargaChatCopy.QUEUED_LINE, onEdit = { onEditQueued(index) })
                            }
                        }
                    }
                    itemsIndexed(state.turns.asReversed()) { position, turn ->
                        val index = state.turns.lastIndex - position
                        // BL-11 (F44, W8): the message that waits for the connection is the waiting bubble, with its own line and
                        // Edit: no Thinking under it, no working line, nothing else of a turn
                        if (index == state.turns.lastIndex && turn.unsent) {
                            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                turn.attachments.forEach { KargaSentAttachment(it) }
                                if (turn.prompt.isNotBlank()) KargaUserMessage(turn.prompt, waits = true, line = KargaChatCopy.NOT_SENT_LINE, onEdit = onEditUnsent)
                            }
                            return@itemsIndexed
                        }
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            // F19.05: the files sent with this message sit on the user's side, above the text
                            turn.attachments.forEach { KargaSentAttachment(it) }
                            // BL-04: a turn whose prompt the phone does not know (a chat that runs with no turn named, a turn
                            // the bot started on its own before any message, another device's turn before the server says
                            // whose it is) draws no empty bubble: the row waits for its prompt
                            if (turn.prompt.isNotBlank()) KargaUserMessage(turn.prompt, provenance = turn.source.provenance())
                            turn.reasoning?.let { reasoning ->
                                val open = expandedReasoning[index] == true
                                KargaReasoningRow(
                                    // the frame's open row reads "Thinking"; closed, it keeps the timing ("Thought for 6s")
                                    summary = if (open) TurnReasoningCopy.THINKING else reasoning.label,
                                    detail = reasoning.detail,
                                    expanded = open,
                                    onToggle = { expandedReasoning[index] = !open },
                                )
                            }
                            val toolRow: @Composable (ToolCall) -> Unit = { tool ->
                                KargaToolRow(
                                    icon = if (tool.kind == ToolCall.Kind.File) R.drawable.karga_chat_tool else R.drawable.karga_chat_terminal,
                                    title = tool.title,
                                    target = tool.target,
                                    status = when {
                                        tool.stopped -> KargaToolStatus.Stopped
                                        tool.running -> KargaToolStatus.Running
                                        else -> KargaToolStatus.Done
                                    },
                                    onClick = if (tool.opensDetail) ({ onToolOpen(tool) }) else null,
                                )
                            }
                            if (turn.timeline.isEmpty()) {
                                // a turn from history: no record of when things happened
                                turn.tools.forEach { toolRow(it) }
                                turn.notices.forEach { KargaReviewNotice(text = it) }
                                // karga-dev #24: one typed while the bot waits on the person says it is not sent yet
                                turn.steers.forEach { KargaUserMessage(it, waits = turn.waitingOnPerson) }
                            } else {
                                // in the order they happened: the reply up to each tool or steer, then that tool or steer
                                var shown = 0
                                turn.timeline.forEach { mark ->
                                    val at = mark.at.coerceIn(shown, turn.reply.length)
                                    val before = com.karga.android.domain.MediaTags.render(turn.reply.substring(shown, at))
                                        .split("\n\n").filter { it.isNotBlank() }
                                    if (before.isNotEmpty()) {
                                        KargaAssistantMessage(paragraphs = before, onCopy = {}, onRetry = {}, onBranch = {}, onMore = {}, showActions = false)
                                    }
                                    shown = at
                                    mark.toolId?.let { id -> turn.tools.firstOrNull { it.id == id }?.let { toolRow(it) } }
                                    mark.steer?.let { i -> turn.steers.getOrNull(i)?.let { KargaUserMessage(it, waits = turn.waitingOnPerson) } }
                                }
                                turn.notices.forEach { KargaReviewNotice(text = it) }
                            }
                            // F12.01: a question waits on the turn that asked it; the answer goes back to Hermes
                            turn.question?.let { question ->
                                val answered = question.answer
                                if (answered == null) {
                                    // per question, not per request: a set shares one request id, and the first answer must not
                                    // select an option on the second (found on the S9: a crash on a question with no options)
                                    val selection = clarifySelection[question.key]
                                    val otherText = clarifyOther[question.key].orEmpty()
                                    KargaClarifyCard(
                                        question = question.question,
                                        options = question.options,
                                        selection = selection,
                                        otherText = otherText,
                                        onSelect = { clarifySelection[question.key] = it },
                                        onOtherText = { clarifyOther[question.key] = it },
                                        progress = KargaClarifyCopy.progress(question.position, question.total),
                                        onSkip = { onQuestionAnswer("") },
                                        onConfirm = {
                                            onQuestionAnswer(
                                                when (selection) {
                                                    is KargaClarifySelection.Option -> question.options[selection.index]
                                                    KargaClarifySelection.Other -> otherText.trim()
                                                    null -> ""
                                                },
                                            )
                                        },
                                    )
                                } else {
                                    KargaClarifyAnswered(question = question.question, answer = answered,
                                        progress = KargaClarifyCopy.progress(question.position, question.total),
                                    )
                                }
                            }
                            // F11.01: an approval waits on the turn that asked for it; the answer is sent back to Hermes
                            turn.approval?.let { approval ->
                                KargaApprovalCard(
                                    command = approval.command,
                                    reason = approval.reason,
                                    state = when (approval.answered) {
                                        null -> KargaApprovalState.Pending
                                        TurnApprovalAnswer.Deny -> KargaApprovalState.Rejected
                                        TurnApprovalAnswer.Once -> KargaApprovalState.Allowed(KargaApprovalScope.Once, serverName ?: "this server")
                                        TurnApprovalAnswer.Session -> KargaApprovalState.Allowed(KargaApprovalScope.Session, serverName ?: "this server")
                                        TurnApprovalAnswer.Always -> KargaApprovalState.Allowed(KargaApprovalScope.Always, serverName ?: "this server")
                                    },
                                    onCopy = { onCopyText(approval.command) },
                                    onRun = { onApproval(TurnApprovalAnswer.Once) },
                                    onReject = { onApproval(TurnApprovalAnswer.Deny) },
                                    onMore = { approvalSheet = true },
                                )
                            }
                            // with a timeline, the text before the last tool or steer is already shown above
                            val tail = if (turn.timeline.isEmpty()) turn.reply
                                else turn.reply.substring(turn.timeline.last().at.coerceIn(0, turn.reply.length))
                            if (turn.reply.isNotEmpty() && (tail.isNotBlank() || turn.status == TypedChatTurn.Status.Complete)) {
                                // F06.05 streaming: prose only, actions appear once the reply is complete. Files and pictures
                                // Hermes sends (`MEDIA:` tags, as Telegram and Desktop deliver them) leave the prose and render
                                // under it, claimed through the server's media relay (Flow 36)
                                KargaReplyTail(
                                    tail = tail, sessionId = mediaSessionNow, delivery = media, scope = mediaScope, decoder = pictureDecoder,
                                    complete = turn.status == TypedChatTurn.Status.Complete,
                                    // BL-21: the reply as it reads, without the tags of what it sends nor the blank lines they leave
                                    onCopy = { onCopyText(com.karga.android.domain.MediaTags.render(turn.reply).trim()) },
                                    onRetry = { onMessageAction(KargaMessageAction.Retry, turn) },
                                    onBranch = { onMessageAction(KargaMessageAction.BranchFromHere, turn) },
                                    onMore = { onMessageMore(turn) },
                                    branch = offersBranch(turn),
                                    retry = turn.prompt.isNotBlank(),
                                    onOpenPicture = onOpenPicture,
                                )
                            }
                            // the agent is still on this turn: said at its end through every quiet stretch (before the first
                            // token, between tools, after a pause in the text), not only before the first token
                            if (turn.status == TypedChatTurn.Status.Sending) {
                                var streaming by remember { mutableStateOf(false) }
                                // reasoning arriving counts as streaming too: its row already says so
                                val arrived = turn.reply.length + (turn.reasoning?.detail?.length ?: 0)
                                LaunchedEffect(arrived) {
                                    streaming = arrived > 0
                                    kotlinx.coroutines.delay(WORKING_QUIET_MS)
                                    streaming = false
                                }
                                val toolRunning = turn.tools.any { it.running && !it.stopped }
                                // a secret the bot waits for counts too (karga #22): the line does not read "Thinking" while it waits on the person
                                val waitingOnPerson = turn.waitingOnPerson
                                // Hermes' own line about waiting on its provider (karga-dev #13): a rate-limit retry, a reconnect, a
                                // fallback model. In place of "Thinking", so a minute of retries is never an anonymous shimmer.
                                val waiting = turn.waiting
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = !streaming && !toolRunning && !waitingOnPerson,
                                    enter = androidx.compose.animation.fadeIn(com.karga.android.ui.karga.kit.KargaMotion.fade()),
                                    exit = androidx.compose.animation.fadeOut(com.karga.android.ui.karga.kit.KargaMotion.fade()),
                                ) {
                                    if (waiting != null) {
                                        com.karga.android.ui.karga.chat.KargaWaitingLine(text = waiting)
                                    } else {
                                        com.karga.android.ui.karga.chat.KargaWorkingLine()
                                    }
                                }
                            }
                            // F06.07: the partial reply stays above; the banner says the message is still here and offers Retry
                            if (turn.status == TypedChatTurn.Status.Interrupted) {
                                KargaWarningBanner(
                                    text = KargaChatStateCopy.INTERRUPTED,
                                    actionLabel = KargaChatCopy.RETRY.takeIf { turn.prompt.isNotBlank() },
                                    // BL-21: the turn the banner stands under, old or new
                                    onAction = { onMessageAction(KargaMessageAction.Retry, turn) },
                                )
                            }
                            // karga-dev #13: a turn Hermes ended with an error is not the user's Stop. Hermes' own account of
                            // what went wrong, in the danger tone, with Retry; a turn it wrote no reason for gets a plain one.
                            if (turn.status == TypedChatTurn.Status.Failed) {
                                KargaWarningBanner(
                                    text = KargaChatStateCopy.failed(turn.failure),
                                    actionLabel = KargaChatCopy.RETRY.takeIf { turn.prompt.isNotBlank() },
                                    onAction = { onMessageAction(KargaMessageAction.Retry, turn) },
                                    tone = com.karga.android.ui.karga.chat.Tone.Danger,
                                )
                            }
                        }
                    }
                }
                com.karga.android.ui.karga.chat.KargaJumpToLatestOverlay(follow = follow, replying = state.busy, modifier = Modifier.align(Alignment.BottomCenter))
                }
            }
                // the toast and the banners are their own composable, so that this screen stays a method ART can compile
                KargaAboveComposer(
                    toast = toast,
                    onToastExpired = onToastExpired,
                    openFailed = openFailed,
                    onRetryOpen = onRetryOpen,
                    commands = commands,
                    onDraftChange = onDraftChange,
                    connection = connection,
                    goal = goal,
                    onGoalPause = onGoalPause,
                    onGoalResume = onGoalResume,
                    contextBanner = contextBanner,
                    onContextDetails = onContextDetails,
                    voice = voice,
                    gutter = metrics::gutter,
                    takeNotice = takeNotice,
                    expandDraft = if (voice == KargaVoiceState.Idle && com.karga.android.ui.karga.chat.offersExpandDraft(draftLines)) {
                        { focus.clearFocus(); editingDraft = true }
                    } else null,
                )
                // F07.05 / F08.01 / F08.03 / F09.01 / F09.05: the chip sits above the composer while a dictated draft is open.
                // F09.04 / F09.06: the speech banner takes the same slot while speech is not confirmed ready.
                val dictated = state.draftSource as? PromptSource.Dictated
                if (voice == KargaVoiceState.Idle && !speech.shownReady) {
                    Row(Modifier.fillMaxWidth().padding(start = metrics.gutter(16.dp), end = metrics.gutter(16.dp), top = 4.dp)) {
                        KargaSpeechBanner(serverName = serverName, speech = speech, onRetry = onRetrySpeech)
                    }
                } else if (voice == KargaVoiceState.Idle && dictated != null && state.draft.isNotBlank() &&
                    // with clean-up off there is one version only: nothing to compare, so no chip
                    !(dictated.cleanup == DictationCleanup.Original && dictated.refinedText == null)
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = metrics.gutter(16.dp), end = metrics.gutter(16.dp), top = 4.dp)) {
                        // each new state pops in (DESIGN.md Motion: dictation chip)
                        key(dictated.cleanup) {
                            val pop = Modifier.kargaPopIn()
                            when (dictated.cleanup) {
                                DictationCleanup.Refined -> KargaDictationChip(KargaChatCopy.REFINED, KargaChipTone.Refined, pop, onClick = onDictationChip)
                                DictationCleanup.Original -> KargaDictationChip(KargaChatCopy.ORIGINAL, KargaChipTone.Original, pop, onClick = onDictationChip)
                                DictationCleanup.NotRefined -> KargaDictationChip(KargaChatCopy.NOT_REFINED_RETRY, KargaChipTone.Warning, pop, onClick = onRetryRefinement)
                                DictationCleanup.Refining -> KargaDictationChip(KargaChatCopy.REFINING, KargaChipTone.Refining, pop)
                            }
                        }
                    }
                }
                // F19.03-F19.06: what is staged for the next prompt, above the composer
                if (voice == KargaVoiceState.Idle) {
                    state.staged.forEach { item ->
                        KargaAttachmentStrip(
                            attachment = item.attachment,
                            onRemove = { onAttachmentRemove(item.id) },
                            modifier = Modifier.padding(start = metrics.gutter(16.dp), end = metrics.gutter(16.dp), top = 4.dp),
                        )
                    }
                }
                // idle <-> voice: a crossfade with a slight rise (DESIGN.md Motion: composer mode change)
                androidx.compose.animation.AnimatedContent(
                    targetState = voice == KargaVoiceState.Idle,
                    transitionSpec = {
                        (androidx.compose.animation.fadeIn(com.karga.android.ui.karga.kit.KargaMotion.fade()) +
                            androidx.compose.animation.slideInVertically(com.karga.android.ui.karga.kit.KargaMotion.fade()) { it / 6 })
                            .togetherWith(androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(com.karga.android.ui.karga.kit.KargaMotion.MICRO_MS)))
                    },
                    label = "karga-composer-mode",
                ) { idle ->
                if (idle) {
                    KargaComposer(
                        value = state.draft,
                        onValueChange = onDraftChange,
                        dictationOn = dictationOn && speech.shownReady,
                        onSend = onSend,
                        onDictate = onDictate,
                        onAttach = {
                            // the keyboard would cover the sheet, so focus leaves the field first
                            focus.clearFocus()
                            attachSheet = true
                        },
                        // BL-11: nothing runs that Stop could stop while the message waits for the connection
                        busy = state.busy && !state.unsent,
                        onStop = onStop,
                        onLineCount = { draftLines = it },
                    )
                } else {
                    KargaVoiceComposer(state = voice, onCancel = onVoiceCancel, onFinish = onVoiceFinish)
                }
                }
            }
        }
        // F08.02 / F08.05: the review sheet over the scrim. Only a dictated part with a refined text has two versions.
        val review = state.draftSource as? PromptSource.Dictated
        if (dictationReview && review != null && review.refinedText != null) {
            val fromRefined = review.cleanup != DictationCleanup.Original
            BackHandler(onBack = onReviewClose)
            KargaScrim(onDismiss = onReviewClose)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaDictationReview(
                    refined = review.refinedText,
                    original = review.original,
                    fromRefined = fromRefined,
                    serverName = serverName,
                    onSwitch = if (fromRefined) onUseOriginal else onUseRefined,
                    onKeep = onKeepRefined,
                    onClose = onReviewClose,
                )
            }
        }
        // F09.02 / F09.03: the notice sheet over the scrim
        if (dictationSheet != null) {
            // the transcription notice keeps the composer inactive until Retry or Discard, so Back and the scrim do nothing;
            // the mic-off notice closes with Not now
            if (dictationSheet == KargaDictationSheet.MicDenied) BackHandler(onBack = onNotNow)
            KargaScrim()
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaDictationTroubleSheet(
                    sheet = dictationSheet,
                    serverName = serverName,
                    onRetry = onDictationRetry,
                    onDiscard = onDictationDiscard,
                    onOpenSettings = onOpenSettings,
                    onNotNow = onNotNow,
                )
            }
        }
        // F10.03: the tool detail sheet over the scrim
        if (toolDetail != null) {
            BackHandler(onBack = onToolDetailClose)
            KargaScrim(onDismiss = onToolDetailClose)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaToolDetailSheet(detail = toolDetail, onCopy = onCopyToolText, onClose = onToolDetailClose)
            }
        }
        // F10.04: the message actions sheet over the scrim
        val sheetFor = messageSheetFor
        if (sheetFor != null) {
            BackHandler(onBack = onMessageSheetClose)
            KargaScrim(onDismiss = onMessageSheetClose)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaMessageSheet(turn = sheetFor, canBranch = offersBranch(sheetFor), onAction = onMessageAction, onClose = onMessageSheetClose)
            }
        }
        // F11.02-F11.03: the More sheet offers Allow for this session and Always allow; Always asks first. Reject with
        // a reason is not offered (DG6 section 18: no supported route).
        val pendingCommand = state.turns.lastOrNull()?.approval?.takeIf { it.answered == null }?.command
        if (approvalSheet && pendingCommand != null) {
            BackHandler(onBack = { approvalSheet = false })
            KargaScrim(onDismiss = { approvalSheet = false })
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaApprovalOptionsSheet(
                    host = serverName ?: "this server",
                    onAllowSession = {
                        approvalSheet = false
                        onApproval(TurnApprovalAnswer.Session)
                    },
                    onAlwaysAllow = {
                        approvalSheet = false
                        alwaysAsk = true
                    },
                    onClose = { approvalSheet = false },
                )
            }
        }
        if (alwaysAsk && pendingCommand != null) {
            BackHandler(onBack = { alwaysAsk = false })
            KargaScrim(onDismiss = { alwaysAsk = false })
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                KargaAlwaysAllowDialog(
                    command = pendingCommand,
                    host = serverName ?: "this server",
                    onConfirm = {
                        alwaysAsk = false
                        onApproval(TurnApprovalAnswer.Always)
                    },
                    onCancel = { alwaysAsk = false },
                )
            }
        }
        // F19.01: the attach sheet over the chat
        if (attachSheet) {
            BackHandler(onBack = { attachSheet = false })
            KargaScrim(onDismiss = { attachSheet = false })
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaAttachSheet(
                    onCamera = {
                        attachSheet = false
                        onAttachCamera()
                    },
                    onPhotos = {
                        attachSheet = false
                        onAttachPhotos()
                    },
                    onFiles = {
                        attachSheet = false
                        onAttachFiles()
                    },
                    onClose = { attachSheet = false },
                )
            }
        }
        // F13: a secret or password Hermes asked for. It stays until Save or Send, or Skip (its Close too, DG6 §20: close cancels as skip does); Back and a tap outside do nothing.
        val pendingSecret = state.turns.lastOrNull()?.secret
        if (pendingSecret != null) {
            val isPassword = pendingSecret.kind == TurnSecretKind.Sudo
            val typed = secretText[pendingSecret.requestId].orEmpty()
            BackHandler(onBack = {})
            KargaScrim()
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaSecretSheet(
                    // K72: the sheet is as wide as the reading column on a wide window, as the card it answers is
                    modifier = Modifier.widthIn(max = KargaCanvas.READING),
                    title = if (isPassword) KargaSecretCopy.PASSWORD_TITLE else KargaSecretCopy.SECRET_TITLE,
                    subtitle = if (isPassword) pendingSecret.detail.ifBlank { KargaSecretCopy.PASSWORD_SUBTITLE } else pendingSecret.detail,
                    label = if (isPassword) KargaSecretCopy.PASSWORD else KargaSecretCopy.VALUE,
                    value = typed,
                    revealed = secretRevealed,
                    helper = (serverName ?: "this server").let { if (isPassword) KargaSecretCopy.passwordHelper(it) else KargaSecretCopy.secretHelper(it) },
                    primaryLabel = if (isPassword) KargaSecretCopy.SEND else KargaSecretCopy.SAVE,
                    onValueChange = { secretText[pendingSecret.requestId] = it },
                    onToggleReveal = { secretRevealed = !secretRevealed },
                    onPrimary = { onSecretAnswer(typed, isPassword) },
                    onSkip = { onSecretAnswer("", isPassword) },
                    onClose = { onSecretAnswer("", isPassword) },
                    // DG6 §20: the value is masked again whenever the app leaves the screen
                    onRemask = { secretRevealed = false },
                )
            }
        }
        if (micPermission) {
            // BL-23: Back is "Don't allow": the question goes away, and nothing else shows
            BackHandler(onBack = onMicDeny)
            KargaPermissionOverlay(
                title = KargaVoiceScreenCopy.MIC_TITLE,
                body = KargaVoiceScreenCopy.MIC_BODY.format(serverName ?: "this server"),
                onAllow = onMicAllow,
                onDeny = onMicDeny,
                topOffset = 340.dp,
                base = {},
            )
        }
        // F33.02: the draft full screen, over everything. Back keeps every edit and sends nothing (F33.03).
        if (editingDraft) {
            com.karga.android.ui.karga.chat.KargaDraftEditor(
                value = state.draft,
                onValueChange = onDraftChange,
                canSend = state.canSend || (state.busy && state.draft.isNotBlank()),
                onSend = {
                    editingDraft = false
                    onSend()
                },
                onBack = { editingDraft = false },
                dictationOn = dictationOn && speech.shownReady,
                onDictate = onDictate,
                voice = voice,
                onVoiceCancel = onVoiceCancel,
                onVoiceFinish = onVoiceFinish,
                takeNotice = takeNotice,
            )
        }
    }
}

/** Provenance line for a user turn; typed turns show none. Raw dictation wording is not drawn yet. */
private fun PromptSource.provenance(): String? = when (this) {
    PromptSource.Typed -> null
    // a draft whose cleanup failed is sent as the original: the text is raw, and is never labelled refined
    is PromptSource.Dictated -> if (cleanup == DictationCleanup.Refined) KargaChatCopy.DICTATED_REFINED else KargaChatCopy.DICTATED_ORIGINAL
}

/**
 * The end of a reply, as a whole turn shows it: its prose, then what it sends once the reply is complete, then the
 * action row, which sits below the pictures (Flow 36, A3). A streaming tail may hold half a tag, so until the reply
 * is complete nothing is claimed and no row is drawn. Its own composable, so [KargaChatScreen] stays a method ART can
 * compile (`scripts/qa-karga-dex.py`).
 */
@Composable
private fun KargaReplyTail(
    tail: String,
    sessionId: String?,
    delivery: com.karga.android.domain.MediaDelivery?,
    scope: kotlinx.coroutines.CoroutineScope,
    decoder: com.karga.android.ui.karga.chat.PictureDecoder,
    complete: Boolean,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onBranch: () -> Unit,
    /** BL-21: whether the Branch icon is drawn under this reply. */
    branch: Boolean,
    /** BL-14: whether the Retry icon is: a turn the bot began by itself has no message to send again. */
    retry: Boolean,
    onMore: () -> Unit,
    onOpenPicture: (String, List<String>, Int) -> Unit,
) {
    val prose = remember(tail) { com.karga.android.ui.karga.chat.replyTrace("KargaMediaTags") { com.karga.android.domain.MediaTags.render(tail) } }
    com.karga.android.ui.karga.chat.KargaAssistantMessage(
        paragraphs = prose.split("\n\n").filter { it.isNotBlank() },
        onCopy = onCopy,
        onRetry = onRetry,
        onBranch = onBranch,
        onMore = onMore,
        showActions = complete,
        branch = branch,
        retry = retry,
        // a streaming tail may hold half a tag: files and pictures appear once the reply is complete
        mediaBlocks = if (sessionId != null && delivery != null && complete) {
            { com.karga.android.ui.karga.chat.KargaReplyFiles(tail, sessionId, delivery, scope, decoder) { pictures, index -> onOpenPicture(sessionId, pictures, index) } }
        } else {
            null
        },
    )
}

/**
 * The chat's reading column (K72): on a phone it is the window's width, exactly as before; on a window wider than
 * [KargaCanvas.READING] it is one column of that width, centred under the top bar that spans the window. The list,
 * the tool rows and cards, the banners and the composer all read inside it.
 */
@Composable
private fun KargaReadingColumn(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = KargaCanvas.READING).fillMaxWidth().fillMaxHeight(), content = content)
    }
}

/** Copy from Figma F07.02 (microphone permission). */
internal object KargaVoiceScreenCopy {
    const val MIC_TITLE = "Allow Karga to record audio?"
    const val MIC_BODY = "Audio goes only to %s for transcription."
}

/**
 * The line under the last turn: a word that belongs to the chat, not to one message (DG6 §26), such as a reasoning
 * effort taking effect or a command's answer (F20).
 */
@Composable
private fun KargaLocalNotice(text: String, detail: String?, modifier: Modifier = Modifier) {
    Column(modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        KargaReviewNotice(text = text)
        if (detail != null) {
            BasicText(detail, style = KargaTokenType.caption.copy(color = KargaTokenColors.textMuted), modifier = Modifier.padding(horizontal = 4.dp))
        }
    }
}

/**
 * The line under the last turn, above the composer: a slash command's own answer, as the quiet notice that opens in
 * full; or, where there is none, the composer's own line ([TypedChatState.composerNote], karga-dev #21, #24; Flow 44,
 * W6): shown whole, it goes by itself after [TRANSIENT_LINE_MS], or sooner with the next edit or send. Both are the
 * plain notice, in `text/secondary`.
 */
@Composable
private fun KargaUnderLastTurn(localNotice: String?, localNoticeDetail: String?, composerNote: String?, modifier: Modifier = Modifier) {
    if (localNotice != null) {
        KargaLocalNotice(localNotice, localNoticeDetail, modifier)
    } else if (composerNote != null) {
        // F44.07: the library's Text block, whole and wrapping, with the frame's 8 dp of room under it before the composer
        BasicText(composerNote, modifier.padding(bottom = 8.dp), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    }
}

/**
 * BL-10: what was sent while the stored chat on screen was on its way waits under its placeholders, drawn as the
 * transcript draws it (karga-dev #24, #21): the send is seen until the chat is open and it goes. A composable of its
 * own, so that [KargaChatScreen] stays a method ART can compile.
 */
@Composable
private fun KargaWaitingWhileLoading(waiting: List<WaitingMessage>, gutter: (Dp) -> Dp, onEditQueued: (Int) -> Unit) {
    waiting.asReversed().forEachIndexed { position, message ->
        val index = waiting.lastIndex - position
        Column(Modifier.fillMaxWidth().padding(horizontal = gutter(16.dp)).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            message.staged.filter { it.attachment.state == KargaAttachState.Ready }.forEach { KargaSentAttachment(it.attachment) }
            KargaUserMessage(message.text, waits = true, onEdit = { onEditQueued(index) })
        }
    }
}

/**
 * What sits above the composer, top to bottom: a toast, the command palette (F20.01), the connection notice, the line
 * of a chat that could not be opened (F17), the goal banner (F20.04) and the context banner (F21.01). It is one
 * composable of its own so that [KargaChatScreen] stays a method ART can compile (`scripts/qa-karga-dex.py`).
 */
@Composable
private fun KargaAboveComposer(
    toast: String?,
    onToastExpired: () -> Unit,
    openFailed: Boolean,
    onRetryOpen: () -> Unit,
    commands: List<KargaCommand>,
    onDraftChange: (String) -> Unit,
    connection: ConnectionNote,
    goal: KargaGoal?,
    onGoalPause: () -> Unit,
    onGoalResume: () -> Unit,
    contextBanner: String?,
    onContextDetails: () -> Unit,
    voice: KargaVoiceState,
    gutter: (Dp) -> Dp,
    takeNotice: com.karga.android.ui.karga.chat.KargaTakeNotice? = null,
    expandDraft: (() -> Unit)? = null,
) {
        // F32.02 / F32.03: what happened to the take's connection, above the recording bar
        if (takeNotice != null) {
            Row(Modifier.fillMaxWidth().padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp)) {
                com.karga.android.ui.karga.chat.KargaTakeNoticeBanner(takeNotice)
            }
        }
        // F33.01: a long draft offers the full-screen editor, right-aligned above the composer
        if (expandDraft != null) {
            com.karga.android.ui.karga.chat.KargaExpandDraftRow(
                onExpand = expandDraft,
                modifier = Modifier.padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp),
            )
        }
        // F10.05 / F10.06: a toast sits just above the composer, 8 dp clear of it, for 4 s
        if (toast != null) {
            LaunchedEffect(toast) {
                delay(TRANSIENT_LINE_MS)
                onToastExpired()
            }
            KargaToast(message = toast, modifier = Modifier.padding(start = gutter(16.dp), end = gutter(16.dp), bottom = 8.dp))
        }
        // F20.01: the command palette sits above the composer while the draft is one slash token
        if (commands.isNotEmpty() && voice == KargaVoiceState.Idle) {
            KargaCommandPalette(
                commands = commands,
                onPick = { onDraftChange(it.name + " ") },
                modifier = Modifier.padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp),
            )
        }
        // todo #134: the connection notice above the composer, with no action (the app retries on its own)
        if (connection != ConnectionNote.Online) {
            val text = connectionNoticeText(connection)
            Row(Modifier.fillMaxWidth().padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp)) {
                KargaNoticeBanner(text = text, action = null, onAction = {})
            }
        }
        // BL-10: the stored chat could not be opened; the chat before is on screen, and Retry opens it again
        if (openFailed) {
            Row(Modifier.fillMaxWidth().padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp)) {
                KargaNoticeBanner(text = KargaChatCopy.CHAT_NOT_OPENED, action = KargaChatCopy.RETRY, onAction = onRetryOpen, tone = KargaNoticeTone.Danger)
            }
        }
        // F20.04: the goal banner while the chat has a goal; its action is Pause, or Resume while it is paused
        if (goal != null && voice == KargaVoiceState.Idle) {
            Row(Modifier.fillMaxWidth().padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp)) {
                KargaNoticeBanner(
                    text = KargaGoalCopy.banner(goal),
                    action = KargaGoalCopy.action(goal),
                    onAction = { if (goal.paused) onGoalResume() else onGoalPause() },
                    // the frame's glyph is text/secondary here
                    glyphTint = KargaTokenColors.textSecondary,
                )
            }
        }
        // F21 / DG6 section 28: the context banner sits above the composer; Details opens the context sheet
        if (contextBanner != null && voice == KargaVoiceState.Idle) {
            Row(Modifier.fillMaxWidth().padding(start = gutter(16.dp), end = gutter(16.dp), top = 4.dp)) {
                KargaWarningBanner(text = contextBanner, actionLabel = KargaContextCopy.DETAILS, onAction = onContextDetails)
            }
        }
}

/** How long the text may pause before the turn says again that the agent is working. */
private const val WORKING_QUIET_MS = 1_200L

/** How long a line that goes by itself stays above the composer: a toast (F10.05, F10.06), or a note about the composer (Flow 44, W6). */
internal const val TRANSIENT_LINE_MS = 4_000L
