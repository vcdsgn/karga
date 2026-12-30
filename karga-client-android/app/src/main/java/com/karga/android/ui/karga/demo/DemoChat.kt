package com.karga.android.ui.karga.demo

import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaTags
import com.karga.android.domain.SlashCommands
import com.karga.android.net.MediaClaim
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.ui.chat.DeliveryChange
import com.karga.android.ui.chat.HermesRestart
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.ContextCompression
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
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
    /** Where its two pictures are cached once they are fetched. Emptied when the demo starts. */
    cacheDir: File,
    /** Whether the calling thread is the chat's own, as a debug build of the app checks it (BL-06). */
    onOwnThread: () -> Boolean = { true },
) {
    init {
        // every launch starts again: nothing the last run cached stays, and the bay fails its first fetch again
        File(cacheDir, DemoContent.DEMO_MEDIA_CACHE).deleteRecursively()
    }

    private val _sheet = MutableStateFlow(false)

    /** True while the call-to-action sheet is to be over the chat. */
    val sheet: StateFlow<Boolean> = _sheet.asStateFlow()

    /** Every change the demo cannot make comes here. */
    val ask: () -> Unit = { _sheet.value = true }

    fun dismissSheet() {
        _sheet.value = false
    }

    val port = DemoChatPort(ask)

    /** F43 (K58): two bots, karga and ops; switching and the bot menu are looking, Pin, Hide and Notifications ask. */
    val bots = DemoBots(port)

    /** The chat on screen changed (K58): the context and the goal are answered for the conversation shown. */
    fun showing(id: String?) = port.showing(id)

    /** The compressed-context row of the chat on screen: the first conversation was compressed before it was reopened. */
    fun compressedFor(openId: String?): ContextCompression.Done? = if (openId == null || openId == DemoContent.FIRST) DemoContent.compressed else null

    /** The server's file relay, as far as the demo goes: a name and a size on sight, the sheet on a tap. */
    val media = MediaDelivery(
        gateway = DemoMediaGateway(ask),
        cacheFile = { key -> File(File(cacheDir, DemoContent.DEMO_MEDIA_CACHE), key) },
    )

    // BL-06: the chat's one scope, the main thread's, as the paired chat has it
    private val chatScope = com.karga.android.ui.karga.chat.chatScope(scope)

    val live = KargaLiveChat(
        scope = chatScope,
        voice = voice,
        settings = { SttSettings() },
        port = port,
        onOwnThread = onOwnThread,
        makeController = { port -> DemoChatController(port, chatScope, ask, onOwnThread) },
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
    /** F43: the demo bot on screen; each has its own chats. */
    @Volatile var bot: String = DemoContent.KARGA

    override suspend fun chats(): ChatListRead = ChatListRead.Rows((System.currentTimeMillis() / 1000.0).let { now ->
        if (bot == DemoContent.OPS) DemoContent.opsChats(now) else DemoContent.chats(now)
    })

    override suspend fun history(): ChatOpen = DemoContent.conversation(DemoContent.FIRST)?.let { ChatOpen.Opened(it) } ?: ChatOpen.None

    /** The conversation on screen: what the context and the goal are answered for. The first, until another opens. */
    private var showing: String = DemoContent.FIRST

    /** Called by the chat when the conversation on screen changes, before it reads the context. */
    fun showing(id: String?) {
        showing = id ?: DemoContent.FIRST
    }

    override suspend fun openChat(id: String): ChatOpen {
        showing = id
        return ChatOpen.Opened(DemoContent.conversation(id).orEmpty())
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

    override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult = refused(ChatDeleteResult.Rejected)

    override suspend fun setApprovalMode(mode: String): Boolean? = refused(null)

    override suspend fun attach(name: String, mime: String, bytes: ByteArray): com.karga.android.ui.chat.AttachOutcome = refused(com.karga.android.ui.chat.AttachOutcome.Refused)

    override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setReasoningEffort(effort: String): SettingResult = refused(SettingResult.Refused)

    override suspend fun setShowReasoning(show: Boolean): SettingResult = refused(SettingResult.Refused)

    override suspend fun compressContext(): ContextCompression = refused(ContextCompression.Failed(null))

    override suspend fun runCommand(typed: String): SlashCommands.Outcome? = refused(null)

    override suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean = refused(false)

    override suspend fun deleteAutomation(jobId: String): Boolean? = refused(null)

    override suspend fun setAutomationDelivery(jobId: String, deliver: String): DeliveryChange = refused(DeliveryChange.Refused)

    override suspend fun restartHermes(): HermesRestart = refused(HermesRestart.Refused)

    override suspend fun parseSchedule(text: String): ScheduleVerdict = refused(ScheduleVerdict.Unavailable)

    override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = refused(null)

    override suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    override suspend fun setSkillEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    override suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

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
    onOwnThread: () -> Boolean = { true },
) : TypedChatController(port, scope, onOwnThread = onOwnThread) {
    override fun send() = ask()

    override fun submit(message: String, display: String): Boolean = refused(false)

    override fun answerSecret(value: String): Boolean = refused(false)

    override fun answerQuestion(answer: String) = ask()

    override fun answerApproval(answer: TurnApprovalAnswer) = ask()

    override fun stop() = ask()

    override fun retry(turn: TypedChatTurn) = ask()

    override fun addAttachment(name: String, size: String, kind: KargaAttachKind, mime: String, bytes: ByteArray) = ask()

    override fun newChat() = ask()

    override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult = refused(ChatRenameResult.Unavailable)

    override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult = refused(ChatPinResult.Unavailable)

    override suspend fun exportChat(chat: ChatSummary): ChatExportResult = refused(ChatExportResult.Unavailable)

    override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = refused(ChatBranchResult.Unsupported)

    override suspend fun deleteChat(id: String): ChatDeleteResult = refused(ChatDeleteResult.Rejected)

    override suspend fun setApprovalMode(mode: String): Boolean? = refused(null)

    override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? = refused(null)

    override suspend fun setReasoningEffort(effort: String): SettingResult = refused(SettingResult.Refused)

    override suspend fun setShowReasoning(show: Boolean): SettingResult = refused(SettingResult.Refused)

    override suspend fun compressContext(): ContextCompression = refused(ContextCompression.Failed(null))

    override suspend fun runCommand(typed: String): SlashCommands.Outcome? = refused(null)

    override suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean = refused(false)

    override suspend fun deleteAutomation(jobId: String): Boolean? = refused(null)

    override suspend fun setAutomationDelivery(jobId: String, deliver: String): DeliveryChange = refused(DeliveryChange.Refused)

    override suspend fun restartHermes(): HermesRestart = refused(HermesRestart.Refused)

    override suspend fun parseSchedule(text: String): ScheduleVerdict = refused(ScheduleVerdict.Unavailable)

    override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = refused(null)

    override suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    override suspend fun setSkillEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    override suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Boolean? = refused(null)

    /** The sheet, then [nothing]. */
    private inline fun <T> refused(nothing: T): T {
        ask()
        return nothing
    }
}

/**
 * The demo's relay: it knows the two files and the two pictures the first conversation sends. The files fetch
 * nothing (a tap opens the sheet, and the card says why); the pictures are drawn in the app, and the bay fails the
 * first time it is fetched, as over a connection that dropped, so the demo shows a Retry that works. The work is done
 * off the main thread, as the real client does it.
 */
internal class DemoMediaGateway(private val ask: () -> Unit) : MediaDelivery.Gateway {
    private val chart by lazy { DemoPictures.temperatures() }
    private val bay by lazy { DemoPictures.bay() }
    private var bayFailures = 0

    override suspend fun claim(sessionId: String, path: String): MediaClaim = when (path) {
        DemoContent.REPORT_PDF -> claim("demo-pdf", "pdf", "application/pdf", 182_400L, "backup-report.pdf")
        DemoContent.DEMO_APK -> claim("demo-apk", "apk", "application/vnd.android.package-archive", 1_048_576L, "karga-demo-release-0a1b2c3d.apk")
        DemoContent.TEMPERATURES_PNG -> picture(CHART, path) { chart }
        DemoContent.BAY_PNG -> picture(BAY, path) { bay }
        else -> throw MediaDelivery.TerminalException("not_found")
    }

    /** A tap on a card: the sheet, then "not available", which is what the card says afterwards. A picture is fetched. */
    override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
        val bytes = when (mediaId) {
            CHART -> chart
            BAY -> bay
            else -> {
                ask()
                throw MediaDelivery.RouteMissingException(KargaDemoCopy.NOT_AVAILABLE)
            }
        }
        withContext(Dispatchers.IO) {
            // the folder was emptied when the demo started, and nothing else makes it
            dest.parentFile?.mkdirs()
            if (mediaId == BAY && bayFailures < 1) {
                bayFailures++
                throw IOException("media request failed (HTTP 502)")
            }
            dest.writeBytes(bytes)
            onProgress(bytes.size.toLong())
        }
    }

    private fun claim(id: String, kind: String, mime: String, size: Long, name: String) =
        MediaClaim(mediaId = id, kind = kind, mime = mime, size = size, name = name, voice = false)

    /** A picture is drawn the first time it is asked for: that is work for the I/O thread too. */
    private suspend fun picture(id: String, path: String, bytes: () -> ByteArray): MediaClaim = withContext(Dispatchers.IO) {
        MediaClaim(mediaId = id, kind = "image", mime = "image/png", size = bytes().size.toLong(), name = MediaTags.label(path), voice = false)
    }

    private companion object {
        const val CHART = "demo-temperatures"
        const val BAY = "demo-bay"
    }
}

/**
 * The demo's bots (F43.01–F43.03): karga, the default, and ops, whose first chat waits on an approval. Switching,
 * opening chats and the bot menu are looking; every change opens the call-to-action sheet, and nothing is kept.
 */
internal class DemoBots(private val port: DemoChatPort) : com.karga.android.ui.karga.chat.KargaBotsPort {
    private val lastChat = mutableMapOf(DemoContent.KARGA to DemoContent.FIRST, DemoContent.OPS to DemoContent.OPS_FIRST)

    /** ops waits on an approval until it is opened once. */
    private var opsSeen = false

    private val state = MutableStateFlow(view(DemoContent.KARGA))
    override val ui: StateFlow<com.karga.android.ui.karga.chat.KargaBotsUi?> = state.asStateFlow()
    override val demo: Boolean get() = true

    private fun view(active: String): com.karga.android.ui.karga.chat.KargaBotsUi {
        val karga = com.karga.android.ui.karga.chat.KargaBotRow(DemoContent.KARGA, isDefault = true)
        val ops = com.karga.android.ui.karga.chat.KargaBotRow(
            DemoContent.OPS,
            mark = if (!opsSeen && active != DemoContent.OPS) com.karga.android.net.BotMark.NeedsYou else null,
        )
        val all = listOf(karga, ops)
        return com.karga.android.ui.karga.chat.KargaBotsUi(
            server = KargaDemoCopy.STATUS,
            active = active,
            rail = all,
            all = all,
            otherNeedsYou = all.any { it.name != active && it.mark == com.karga.android.net.BotMark.NeedsYou },
        )
    }

    override fun switchTo(name: String, leavingChat: String?): String? {
        val active = state.value.active
        leavingChat?.let { lastChat[active] = it }
        if (name == DemoContent.OPS) opsSeen = true
        port.bot = name
        state.value = view(name)
        return lastChat[name]
    }

    override fun setPinned(name: String, pinned: Boolean) = Unit
    override fun setHidden(name: String, hidden: Boolean) = Unit
    override fun setMuted(name: String, muted: Boolean) = Unit
    override fun refresh() = Unit
}
