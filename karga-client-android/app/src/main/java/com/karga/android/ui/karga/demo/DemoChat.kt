package com.karga.android.ui.karga.demo

import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.SlashCommands
import com.karga.android.net.MediaClaim
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.ContextCompressed
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaLiveChat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException

/** Copy for the demo (K58). The welcome's own words are reused where the frames do. */
internal object KargaDemoCopy {
    /** The top bar's status line, and the drawer's footer in place of a server address (V, 2026-11-26). */
    const val STATUS = "Demo"
    const val QUIT = "Quit demo"
    const val SHEET_TITLE = "Start using Karga"
    /** The file card's line after a tap: nothing can load, and the sheet said why. */
    const val NOT_AVAILABLE = "Not available in the demo"
    const val OFFLINE = "The demo has no server"
}

/**
 * The demo (K58, V 2026-11-26): the real chat screens over a ready-made conversation, with no server. It lasts until
 * the user quits it or pairs one, and keeps nothing: every launch starts again, so there is nothing to wipe.
 *
 * Two rules, both by construction:
 * - a read (list the chats, open one, the model, the context, the goal) is answered from [DemoContent];
 * - a change, of any kind, raises the call-to-action sheet, which offers real pairing. The controller's changing
 *   methods and the data interface's are both turned into [ask], so no screen can change anything by another way.
 *
 * Nothing here opens a connection: the chat's own HTTP client refuses every call, and the speech settings are off.
 */
internal class DemoChat(
    scope: CoroutineScope,
    voice: SttController,
    /** Where a fetched file would be cached. The demo never fetches, so it stays empty. */
    cacheDir: File,
) {
    private val _sheet = MutableStateFlow(false)

    /** True while the call-to-action sheet is to be over the chat. */
    val sheet: StateFlow<Boolean> = _sheet.asStateFlow()

    /** Every change the demo cannot make comes here. */
    val ask: () -> Unit = { _sheet.value = true }

    fun dismissSheet() {
        _sheet.value = false
    }

    val port = DemoChatPort(ask)

    /** The chat on screen changed (K58): the context and the goal are answered for the conversation shown. */
    fun showing(id: String?) = port.showing(id)

    /** The compressed-context row of the chat on screen: the first conversation was compressed before it was reopened. */
    fun compressedFor(openId: String?): ContextCompressed? = if (openId == null || openId == DemoContent.FIRST) DemoContent.compressed else null

    /** The server's file relay, as far as the demo goes: a name and a size on sight, the sheet on a tap. */
    val media = MediaDelivery(
        gateway = DemoMediaGateway(ask),
        cacheFile = { key -> File(File(cacheDir, "demo-media"), key) },
    )

    val live = KargaLiveChat(
        scope = scope,
        voice = voice,
        settings = { SttSettings() },
        port = port,
        makeController = { port -> DemoChatController(port, scope, ask) },
        client = offlineClient(),
    )

    companion object {
        /** An OkHttp client that refuses every call before it leaves the phone. */
        fun offlineClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { throw IOException(KargaDemoCopy.OFFLINE) }
            .build()
    }
}

/** The demo's answers to the chat's reads; every write raises the sheet and returns the interface's "nothing happened". */
internal class DemoChatPort(private val ask: () -> Unit) : TypedChatPort {
    override suspend fun chats(): List<ChatSummary> = DemoContent.chats(System.currentTimeMillis() / 1000.0)

    override suspend fun history(): List<TypedChatTurn> = DemoContent.conversation(DemoContent.FIRST).orEmpty()

    /** The conversation on screen: what the context and the goal are answered for. The first, until another opens. */
    private var showing: String = DemoContent.FIRST

    /** Called by the chat when the conversation on screen changes, before it reads the context. */
    fun showing(id: String?) {
        showing = id ?: DemoContent.FIRST
    }

    override suspend fun openChat(id: String): List<TypedChatTurn> {
        showing = id
        return DemoContent.conversation(id).orEmpty()
    }

    override suspend fun contextUsage(): ContextUsage? = DemoContent.usageOf(showing)

    override suspend fun defaultModel(): String = DemoContent.MODEL

    override suspend fun reasoningEffort(): String = DemoContent.EFFORT

    override suspend fun showReasoning(): Boolean = true

    override suspend fun goalStatus(): String? = DemoContent.goalOf(showing)

    override suspend fun mediaSessionId(): String = DemoContent.SESSION

    // The writes. Each raises the sheet once and answers as the interface does when nothing was done.
    override fun send(text: String): Flow<TypedChatUpdate> = flow { ask() }

    override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean = refused(false)

    override fun answerQuestion(requestId: String, answer: String): Boolean = refused(false)

    override fun answerSecret(requestId: String, value: String): Boolean = refused(false)

    override suspend fun interrupt(): Boolean = refused(false)

    override suspend fun steer(text: String): com.karga.android.ui.chat.SteerResult {
        ask()
        return com.karga.android.ui.chat.SteerResult.NotRunning
    }

    override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult = refused(ChatRenameResult.Unavailable)

    override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult = refused(ChatPinResult.Unavailable)

    override suspend fun exportChat(chat: ChatSummary): ChatExportResult = refused(ChatExportResult.Unavailable)

    override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = refused(ChatBranchResult.Unsupported)

    override suspend fun deleteChat(id: String): Boolean = refused(false)

    override suspend fun setApprovalMode(mode: String): Boolean? = refused(null)

    override suspend fun attach(name: String, mime: String, bytes: ByteArray): com.karga.android.ui.chat.AttachedRef? = refused(null)

    override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setReasoningEffort(effort: String): SettingResult = refused(SettingResult.Refused)

    override suspend fun setShowReasoning(show: Boolean): SettingResult = refused(SettingResult.Refused)

    override suspend fun compressContext(): ContextCompressed? = refused(null)

    override suspend fun runCommand(typed: String): SlashCommands.Outcome? = refused(null)

    override suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean = refused(false)

    override suspend fun parseSchedule(text: String): ScheduleVerdict = refused(ScheduleVerdict.Unavailable)

    override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = refused(null)

    override suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    override suspend fun forgetSession() = ask()

    /** The sheet, then [nothing]. */
    private inline fun <T> refused(nothing: T): T {
        ask()
        return nothing
    }
}

/**
 * The chat controller for the demo: the base's reads, and every change turned into the sheet before the conversation
 * on screen moves. A send, for example, would otherwise add the message and wait; here nothing is added.
 */
internal class DemoChatController(
    port: TypedChatPort,
    scope: CoroutineScope,
    private val ask: () -> Unit,
) : TypedChatController(port, scope) {
    /** Nothing runs in the demo, and the waiting turns are only shown: every conversation opens from any other. */
    override val opensWhileBusy = true

    override fun send() = ask()

    override fun submit(message: String, display: String): Boolean = refused(false)

    override fun answerSecret(value: String): Boolean = refused(false)

    override fun answerQuestion(answer: String) = ask()

    override fun answerApproval(answer: TurnApprovalAnswer) = ask()

    override fun stop() = ask()

    override fun retry() = ask()

    override fun addAttachment(name: String, size: String, kind: KargaAttachKind, mime: String, bytes: ByteArray) = ask()

    override fun newChat() = ask()

    override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult = refused(ChatRenameResult.Unavailable)

    override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult = refused(ChatPinResult.Unavailable)

    override suspend fun exportChat(chat: ChatSummary): ChatExportResult = refused(ChatExportResult.Unavailable)

    override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = refused(ChatBranchResult.Unsupported)

    override suspend fun deleteChat(id: String): Boolean = refused(false)

    override suspend fun setApprovalMode(mode: String): Boolean? = refused(null)

    override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setReasoningEffort(effort: String): SettingResult = refused(SettingResult.Refused)

    override suspend fun setShowReasoning(show: Boolean): SettingResult = refused(SettingResult.Refused)

    override suspend fun compressContext(): ContextCompressed? = refused(null)

    override suspend fun runCommand(typed: String): SlashCommands.Outcome? = refused(null)

    override suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean = refused(false)

    override suspend fun parseSchedule(text: String): ScheduleVerdict = refused(ScheduleVerdict.Unavailable)

    override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = refused(null)

    override suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    /** The sheet, then [nothing]. */
    private inline fun <T> refused(nothing: T): T {
        ask()
        return nothing
    }
}

/** The demo's file relay: it knows the two files the first conversation sends, and fetches nothing. */
internal class DemoMediaGateway(private val ask: () -> Unit) : MediaDelivery.Gateway {
    override suspend fun claim(sessionId: String, path: String): MediaClaim = when (path) {
        DemoContent.REPORT_PDF -> claim("demo-pdf", "pdf", "application/pdf", 182_400L, "backup-report.pdf")
        DemoContent.DEMO_APK -> claim("demo-apk", "apk", "application/vnd.android.package-archive", 1_048_576L, "karga-demo-release-0a1b2c3d.apk")
        else -> throw MediaDelivery.TerminalException("not_found")
    }

    /** A tap on a card: the sheet, then "not available", which is what the card says afterwards. */
    override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
        ask()
        throw MediaDelivery.RouteMissingException(KargaDemoCopy.NOT_AVAILABLE)
    }

    private fun claim(id: String, kind: String, mime: String, size: Long, name: String) =
        MediaClaim(mediaId = id, kind = kind, mime = mime, size = size, name = name, voice = false)
}
