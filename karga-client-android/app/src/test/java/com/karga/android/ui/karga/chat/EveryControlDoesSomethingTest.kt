package com.karga.android.ui.karga.chat

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import com.karga.android.FileProviderRoots
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.DeliveryMode
import com.karga.android.net.NotificationsHttp
import com.karga.android.net.PairedDevice
import com.karga.android.net.PairedServer
import com.karga.android.net.ServerNotificationMode
import com.karga.android.net.ServerNotifications
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.SttEngine
import com.karga.android.stt.SttFailureReason
import com.karga.android.stt.SttResult
import com.karga.android.stt.SttSession
import com.karga.android.ui.chat.ATTACH_FAILED_REASON
import com.karga.android.ui.chat.AttachOutcome
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.ModelChoiceProvider
import com.karga.android.ui.chat.ModelChoiceRow
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TurnApproval
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TurnQuestion
import com.karga.android.ui.chat.TurnReasoning
import com.karga.android.ui.chat.TurnSecret
import com.karga.android.ui.chat.TurnSecretKind
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.karga.demo.DemoChat
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config


/**
 * BL-27: every control of the chat route does something. Through the real [KargaChatRoute] over a port that records
 * each call, each scene is composed, and every node on screen with a click or a long-press action is taken in turn,
 * on a fresh composition of the scene; something must change — the chat's state, the port's calls, the semantics tree
 * (texts, descriptions, states, bounds), the clipboard, an activity started — or the test names the scene and the
 * node. A node that rightly changes nothing is in [CHANGES_NOTHING], by scene and text, with its reason; an entry
 * there that no longer matches a node fails too. The route is walked part by part, one test for each, and each
 * test's message holds every failure of its part.
 *
 * The nodes under a scrim or a page are not walked in that scene: their tap would land on what covers them. Each is
 * walked where nothing covers it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class EveryControlDoesSomethingTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    @get:Rule val temp = TemporaryFolder()

    /** The camera's capture goes through Android's file provider, whose roots outlive the data folder of a test: forget them, as every test that shares a worker must. */
    @Before
    fun forgetFileProviderRoots() {
        FileProviderRoots.forget()
    }

    // ── the server, as the chat sees it ───────────────────────────────────────────────────────────────────────

    /** The server over a port that records every call; the scene sets what it answers. */
    private class Port(val calls: MutableList<String>) : TypedChatPort {
        var rows: List<TypedChatTurn> = emptyList()
        var list: List<ChatSummary> = CHATS
        var listFails = false
        var openFails = false
        var branchable = true
        /** A send's reply: one that ends at once, unless the scene leaves it running. */
        var running = false
        var usage: ContextUsage? = null
        var goal: String? = null
        val goalLine = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val live = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 8)
        var connection = MutableStateFlow<ConnectionNote>(ConnectionNote.Online)
        var automations: List<com.karga.android.ui.chat.AutomationJob>? = null
        var skills: List<com.karga.android.ui.chat.SkillGroup>? = null
        var toolsets: List<com.karga.android.ui.chat.ToolsetSummary>? = null
        var memory: com.karga.android.ui.chat.MemoryStatus? = null
        var mcp: List<com.karga.android.ui.chat.McpServerRow>? = null
        val choices = ModelChoices(
            current = "glm-5.4", provider = "zai",
            rows = listOf(ModelChoiceRow("glm-5.4", "zai", "Z.ai"), ModelChoiceRow("glm-5.3", "zai", "Z.ai"), ModelChoiceRow("qwen-3", "local", "Local")),
            providers = listOf(ModelChoiceProvider("zai", "Z.ai", listOf("glm-5.4", "glm-5.3"), isCurrent = true), ModelChoiceProvider("local", "Local", listOf("qwen-3"), isCurrent = false)),
        )

        override fun send(text: String): Flow<TypedChatUpdate> {
            calls += "send $text"
            return if (running) flow { emit(TypedChatUpdate.Reply("Wor")); awaitCancellation() } else flowOf(TypedChatUpdate.Complete)
        }

        override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean { calls += "approval $requestId $answer"; return true }
        override fun answerQuestion(requestId: String, answer: String): Boolean { calls += "question $requestId $answer"; return true }
        override fun answerSecret(requestId: String, value: String): Boolean { calls += "secret $requestId ${value.length}"; return true }
        override suspend fun interrupt(): Boolean { calls += "interrupt"; return true }
        override suspend fun detach(path: String): Boolean { calls += "detach $path"; return true }
        override suspend fun steer(text: String): com.karga.android.ui.chat.SteerResult { calls += "steer $text"; return com.karga.android.ui.chat.SteerResult.Queued }
        override suspend fun chats(): ChatListRead { calls += "chats"; return if (listFails) ChatListRead.Failed else ChatListRead.Rows(list) }
        override suspend fun searchChats(query: String): ChatListRead { calls += "search $query"; return ChatListRead.Rows(list.filter { it.title.contains(query, ignoreCase = true) }) }
        override suspend fun openChat(id: String): ChatOpen {
            calls += "open $id"
            return if (openFails) ChatOpen.Failed("not_found") else ChatOpen.Opened(rows)
        }
        override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult { calls += "rename $id $title"; return ChatRenameResult.Renamed(title) }
        override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult { calls += "pin ${chat.id} $pinned"; return ChatPinResult.Confirmed(com.karga.android.ui.chat.ChatPinState(pinned, 1, "192.0.2.10")) }
        override suspend fun exportChat(chat: ChatSummary): ChatExportResult { calls += "export ${chat.id}"; return ChatExportResult.Rendered("${chat.id}.md", "# ${chat.title}") }
        override fun branchesAtRows(): Boolean = branchable
        override suspend fun branchAt(row: Long, requestKey: String): ChatBranchResult { calls += "branchAt $row"; return ChatBranchResult.Created("child") }
        override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult { calls += "branch $parentId"; return ChatBranchResult.Created("child") }
        override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult { calls += "delete $id"; list = list.filterNot { it.id == id }; return ChatDeleteResult.Deleted }
        override suspend fun setApprovalMode(mode: String): Boolean? { calls += "approvalMode $mode"; return true }
        override suspend fun setting(key: String): String? { calls += "setting $key"; return "manual" }
        override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome { calls += "attach $name"; return if (name.startsWith("big")) AttachOutcome.Refused else AttachOutcome.Up("@file:/tmp/$name") }
        override suspend fun contextUsage(): ContextUsage? { calls += "usage"; return usage }
        override suspend fun defaultModel(): String? { calls += "defaultModel"; return "glm-5.4" }
        override suspend fun modelChoices(): ModelChoices? { calls += "modelChoices"; return choices }
        override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? { calls += "switchModel $model $effort $confirm"; return ModelSwitch.Switched(model, deferred = false) }
        override suspend fun defaultReasoningEffort(): String? { calls += "defaultEffort"; return "medium" }
        override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? { calls += "setDefaultModel $model $effort $confirm"; return ModelSwitch.Switched(model, deferred = false) }
        override suspend fun reasoningEffort(): String? { calls += "effort"; return "medium" }
        override suspend fun setReasoningEffort(effort: String): SettingResult { calls += "setEffort $effort"; return SettingResult.Taken }
        override suspend fun mediaSessionId(): String? { calls += "mediaSession"; return "session-1" }
        override suspend fun showReasoning(): Boolean? { calls += "showReasoning"; return true }
        override suspend fun setShowReasoning(show: Boolean): SettingResult { calls += "showReasoning $show"; return SettingResult.Taken }
        /** What the compression answers; by default one that ends at once, unless the scene leaves it running. */
        var compressing = false
        var compression: ContextCompression = ContextCompression.Done(90_000, 30_000, 4)
        override suspend fun compressContext(): ContextCompression {
            calls += "compress"
            return if (compressing) awaitCancellation() else compression
        }
        override suspend fun commandsFor(text: String): List<KargaCommand> { calls += "commandsFor $text"; return COMMANDS.filter { it.name.startsWith(commandKey(text).let { "/$it" }) } }
        override suspend fun commandCatalog(): KargaSlashCatalog? { calls += "catalog"; return CATALOG }
        override suspend fun runCommand(typed: String): com.karga.android.domain.SlashCommands.Outcome? { calls += "runCommand $typed"; return com.karga.android.domain.SlashCommands.Outcome.Output("done") }
        override suspend fun goalStatus(): String? { calls += "goalStatus"; return goal }
        override val goalLines: Flow<String> get() = goalLine
        override suspend fun automations(): List<com.karga.android.ui.chat.AutomationJob>? { calls += "automations"; return automations }
        override suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean { calls += "pause $jobId $paused"; return true }
        override suspend fun setSkillEnabled(name: String, enabled: Boolean): Boolean? { calls += "skill $name $enabled"; return true }
        override suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Boolean? { calls += "mcp $name $enabled"; return true }
        override suspend fun deleteAutomation(jobId: String): Boolean? { calls += "delete $jobId"; return true }
        override suspend fun deliveryTargets(): List<com.karga.android.ui.chat.DeliveryTarget>? { calls += "deliveryTargets"; return listOf(com.karga.android.ui.chat.DeliveryTarget("telegram", "Telegram", ready = true)) }
        override suspend fun setAutomationDelivery(jobId: String, deliver: String): com.karga.android.ui.chat.DeliveryChange { calls += "deliver $jobId $deliver"; return com.karga.android.ui.chat.DeliveryChange.Saved(deliver) }
        override suspend fun restartHermes(): com.karga.android.ui.chat.HermesRestart { calls += "restartHermes"; return com.karga.android.ui.chat.HermesRestart.Started }
        override suspend fun parseSchedule(text: String): ScheduleVerdict { calls += "parseSchedule $text"; return ScheduleVerdict.Parsed("cron", "every day at 06:00", text) }
        override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? { calls += "createAutomation $name"; return true }
        override suspend fun skills(): List<com.karga.android.ui.chat.SkillGroup>? { calls += "skills"; return skills }
        override suspend fun toolsets(profile: String?): List<com.karga.android.ui.chat.ToolsetSummary>? { calls += "toolsets $profile"; return toolsets }
        override suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? { calls += "toolset $name $enabled"; return true }
        override suspend fun memory(): com.karga.android.ui.chat.MemoryStatus? { calls += "memory"; return memory }
        override suspend fun mcpServers(): List<com.karga.android.ui.chat.McpServerRow>? { calls += "mcp"; return mcp }
        override fun connection(): Flow<ConnectionNote> = connection
        override fun watch(): Flow<TypedChatUpdate> = live
        override suspend fun history(): ChatOpen { calls += "history"; return ChatOpen.Opened(rows) }
        override fun leaveChat() { calls += "leaveChat" }
        override suspend fun forgetSession() { calls += "forgetSession" }
        override suspend fun keep(message: com.karga.android.ui.chat.WaitingMessage) { calls += "keep" }
        override suspend fun drop(id: String) { calls += "drop $id" }
        override suspend fun held(): List<com.karga.android.ui.chat.HeldMessage> { calls += "held"; return emptyList() }
        override fun storedChat(): String? = "shown"
        override val storedChatFlow: StateFlow<String?> get() = MutableStateFlow("shown")
    }

    /** The bots of the server, as the screens see them; each change is recorded and moves the roster. */
    private class Bots(initial: KargaBotsUi, val calls: MutableList<String>) : KargaBotsPort {
        override val ui = MutableStateFlow<KargaBotsUi?>(initial)
        override fun switchTo(name: String, leavingChat: String?): String? { calls += "switch $name"; ui.value = ui.value?.copy(active = name); return null }
        override fun setPinned(name: String, pinned: Boolean) { calls += "pin $name $pinned"; change(name) { it.copy(pinned = pinned) } }
        override fun setHidden(name: String, hidden: Boolean) { calls += "hide $name $hidden"; change(name) { it.copy(hidden = hidden) } }
        override fun setMuted(name: String, muted: Boolean) { calls += "mute $name $muted"; change(name) { it.copy(muted = muted) } }
        override fun refresh() { calls += "refresh" }
        private fun change(name: String, how: (KargaBotRow) -> KargaBotRow) {
            ui.value = ui.value?.let { it.copy(all = it.all.map { if (it.name == name) how(it) else it }, rail = it.rail.map { if (it.name == name) how(it) else it }) }
        }
    }

    /** Android's own dialogs (the microphone permission, the camera, the pickers, the Save dialog), stood in for at the launcher's registry. */
    private class Launches : ActivityResultRegistry() {
        val codes = mutableMapOf<Int, String>()
        val asked = mutableListOf<String>()
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked += "${contract::class.simpleName} $input"
            codes[requestCode] = asked.last()
        }
        /** Android's answer to the launch whose record holds [asked]. */
        fun answer(asked: String, result: Any?) = dispatchResult(codes.entries.first { it.value.contains(asked) }.key, result)
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this@Launches
        }
    }

    private class Dictation(val calls: MutableList<String>) : KargaDictationPort {
        override val settings = MutableStateFlow(SttSettings())
        override suspend fun info(): DictationInfo? { calls += "dictation info"; return DictationInfo("karga-whisper", "small", speedX = 13.0) }
        override suspend fun setLanguage(code: String) { calls += "language $code" }
        override suspend fun setCleanup(on: Boolean) { calls += "cleanup $on" }
        override suspend fun test(): Boolean { calls += "test speech"; return true }
    }

    private class Servers(val calls: MutableList<String>) : KargaServersPort {
        override val servers = MutableStateFlow(listOf(PairedServer("192.0.2.10", 8904, "phone"), PairedServer("192.0.2.20", 8904, "phone")))
        override suspend fun devices(server: PairedServer): List<PairedDevice> { calls += "devices ${server.host}"; return listOf(PairedDevice("phone", "aa", true, 1L, 2L)) }
        override suspend fun ownProfile(server: PairedServer): String? { calls += "profile ${server.host}"; return "karga" }
        override suspend fun switchTo(server: PairedServer) { calls += "switchTo ${server.host}" }
        override suspend fun unpair(server: PairedServer): Boolean { calls += "unpair ${server.host}"; return true }
        override fun pairAnother() { calls += "pairAnother" }
    }

    /** Speech settings for a server that is not there: the probe asks them on Retry, and the walk counts the ask. */
    private val SPEECH = SttSettings(baseUrl = "http://192.0.2.1:9", token = "walk")

    /** Answers every request with a failure, as no server is there, and notes what asked. */
    private class Offline(private val calls: MutableList<String>) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            calls += "http ${chain.request().url.encodedPath}"
            throw IOException("offline")
        }
    }

    /** The microphone as the recorder sees it: no frames, and whether Android holds the permission. */
    private class Mic(var allowed: Boolean) : VoiceCapture {
        var starts = 0
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() { starts++ }
        override fun stop() = Unit
    }

    /** An engine whose session never says a word until it is stopped; what it says then is the scene's. */
    private class Engine(private val ready: Boolean = true, private val onStopped: (MutableSharedFlow<SttResult>) -> Unit = {}) : SttEngine {
        override fun isReady() = ready
        override fun start(): SttSession {
            val results = MutableSharedFlow<SttResult>(extraBufferCapacity = 4)
            return object : SttSession {
                override val results: Flow<SttResult> get() = results
                override fun feed(pcm: ByteArray) = Unit
                override fun stop() = onStopped(results)
                override fun cancel() = Unit
            }
        }
    }

    // ── what a tap can change ────────────────────────────────────────────────────────────────────────────────

    /** Everything a tap can change, as one value: the port's and the route's calls, the chat's state, the clipboard, what was started, and the semantics tree. */
    private data class Snapshot(
        val calls: List<String>,
        val chat: String,
        val clipboard: String?,
        val launched: List<String>,
        val started: List<String?>,
        val tree: List<String>,
        /** The activity on screen: a theme choice recreates it, and the new one has no content of ours. */
        val activity: Int,
    )

    /** One action to take: the node's place among the scene's nodes with an action, what it says, whether it is the node's long-press, and whether it is shown and uncovered here. */
    private data class Control(val index: Int, val key: String, val long: Boolean, val covered: Boolean, val shown: Boolean)

    // ── the composition ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * The activity a scene shows its compositions in. One for the scene, not one for each composition: an activity
     * costs Robolectric a resources table and its themes, which it frees on a finalizer that a whole suite's load
     * leaves far behind, and a scene's compositions kept a hundred of them alive at once.
     */
    private inner class Window {
        private val scenario = androidx.test.core.app.ActivityScenario.launch(FrameHostActivity::class.java)

        /** Opens [content] where the scene's last composition was. */
        fun show(content: @Composable () -> Unit) {
            scenario.onActivity { activity -> activity.setContent(content = content) }
        }

        /** Empties the activity: the next composition starts from the scene's start, with nothing of the last one left. */
        fun clear() {
            show { }
            compose.waitForIdle()
        }

        /**
         * Closes the window. The content leaves the activity before the activity goes: a started composition keeps an
         * observer in a global list until its view is detached, and under a whole suite's load the activity's destruction
         * did not detach it, so each window's view, with the resources and themes of its context, stayed for the run.
         */
        fun close() {
            clear()
            if (scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED) {
                scenario.onActivity { it.findViewById<android.view.ViewGroup>(android.R.id.content).removeAllViews() }
            }
            scenario.close()
        }

        /** The activity as it is now: a theme choice recreates it. */
        fun activity(): android.app.Activity { var current: android.app.Activity? = null; scenario.onActivity { current = it }; return current!! }
    }

    /**
     * One composition of the route: the scene's server, bots, speech and dialogs, and the composition itself.
     * [calls] is everything the port, the bots, the other ports and the route's callbacks were asked.
     */
    private inner class Stage(val scene: Scene, val calls: MutableList<String>, window: Window) {
        /** What the scene starts on its own, ended with the composition. */
        private val scopes = mutableListOf<CoroutineScope>()
        private var focus: FocusManager? = null
        /** The activity, until the composition is gone: a stage that something keeps alive must not keep the activity's themes alive with it. */
        private var window: Window? = window
        val port = Port(calls)
        val bots = scene.bots?.let { Bots(it, calls) }
        val launches = Launches()
        val dictation = Dictation(calls)
        val servers = Servers(calls)
        // the server's Instant mode can reach this phone, so Settings' Notifications row opens the page that says how to change it there
        val notifications = MutableStateFlow<ServerNotifications?>(
            ServerNotifications(
                ServerNotificationMode.INSTANT, 15,
                ServerNotifications.Instant(
                    com.karga.android.net.InstantStatus.READY, "karga", registered = true,
                    firebase = com.karga.android.net.FirebaseClientSettings("com.karga.android", "karga", "A" + "1".repeat(38), "1234567890"),
                ),
            ),
        )
        val delivery = MutableStateFlow<DeliveryMode>(DeliveryMode.PushInstant)
        val testNotifications = MutableStateFlow(0L)
        val mic = Mic(scene.micAllowed)
        val voice = SttController(mic, Engine(ready = scene.engineReady, onStopped = scene.engineStopped), scope(), hasMicrophonePermission = { mic.allowed })
        val demo = if (scene.demo) DemoChat(scope(), voice, temp.root) else null
        // speech settings that are on, for a server that is not there: the probe asks, the walk counts the ask, nothing leaves
        val live = if (demo != null) demo.live else KargaLiveChat(scope(), voice, { SPEECH }, port, client = OkHttpClient.Builder().addInterceptor(Offline(calls)).build())

        /** Set once the composition is gone with its activity: a theme choice recreates it, and the scene's next compositions open in a new activity. */
        var recreated = false
            private set

        init {
            // the phone's own choices start clean in every composition: the reasoning switch, the theme, the recent models;
            // and Android lets the app post notifications, so Settings' Notifications row opens the page, not a blocked sheet
            compose.activity.getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            shadowOf(compose.activity.getSystemService(android.app.NotificationManager::class.java)).setNotificationsEnabled(true)
            resetClipboard()
            port.rows = scene.rows
            scene.prepare(port)
            this.window!!.show {
                focus = LocalFocusManager.current
                CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides launches.owner) {
                    KargaChatRoute(
                        karga = live,
                        dictationOn = scene.dictation,
                        serverHost = "192.0.2.10",
                        bots = bots ?: KargaBotsPort.None,
                        demo = demo,
                        dictationPort = dictation,
                        serversPort = servers,
                        serverNotifications = notifications,
                        delivery = delivery,
                        testNotifications = testNotifications,
                        onCheckDictation = { calls += "route:checkDictation"; true },
                        onSendTestNotification = { calls += "route:testNotification"; NotificationsHttp.TestResult.Accepted("karga") },
                        onRegisterThisPhoneAgain = { calls += "route:registerAgain" },
                        onQuitDemo = { calls += "route:quitDemo" },
                        onPair = { calls += "route:pair $it" },
                        onNoticeOpened = { calls += "route:noticeOpened" },
                    )
                }
            }
            // waitUntil polls its condition without idling first, and the chat's reads resume on the main looper
            compose.waitUntil(15_000) { compose.waitForIdle(); calls.contains("history") || demo != null }
            settle()
        }

        fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }

        /** The nodes matching [matcher], in drawing order. The tree is unmerged, so a button inside a row is a node of its own, as a finger finds it. */
        fun actionables(matcher: SemanticsMatcher): SemanticsNodeInteractionCollection = compose.onAllNodes(matcher, useUnmergedTree = true)

        /** Lets what the scene starts on its own finish: the reads, the sheets' motion, and what comes with time. */
        fun settle() {
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(scene.quiet)
            compose.waitForIdle()
        }

        fun close() {
            // a field that has focus shows its cursor handle, or its selection's handles and toolbar, in windows of
            // their own, which the window manager keeps past the composition's end: the focus goes first, and they with it
            focus?.clearFocus(force = true)
            window?.clear()
            scopes.forEach { it.cancel() }
            scopes.clear()
            // the composition's focus owner is its whole tree of nodes, and the activity its themes: neither goes with a stage that stays
            focus = null
            window = null
        }

        fun clipboard(): String? = (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip?.getItemAt(0)?.coerceToText(compose.activity)?.toString()

        /** Puts the clipboard back to a text no control copies, so a Copy is seen whoever copied before. */
        private fun resetClipboard() {
            (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("karga", "nothing copied"))
        }

        fun snapshot(): Snapshot {
            val activity = activity()
            return Snapshot(
                calls = calls.toList(),
                chat = listOf(live.chat.state.value.toString(), live.host.ui.value.toString(), bots?.ui?.value?.toString(), demo?.sheet?.value).toString(),
                clipboard = clipboard(),
                launched = launches.asked.toList(),
                started = listOf(shadowOf(activity).nextStartedActivity?.action),
                tree = if (recreated) listOf("recreated") else tree(),
                activity = System.identityHashCode(activity),
            )
        }

        /** The activity as it is now: a theme choice recreates it. */
        fun activity(): android.app.Activity = window!!.activity()

        /** The whole tree as the walk compares it; empty and marked once a theme choice recreated the activity, for the composition went with it. */
        private fun tree(): List<String> = try {
            allNodes().map(::describe)
        } catch (e: IllegalStateException) {
            if (!e.message.orEmpty().contains("No compose hierarchies")) throw e
            recreated = true
            listOf("recreated")
        }

        fun allNodes(): List<SemanticsNode> = actionables(ANY).fetchSemanticsNodes()

        fun describe(node: SemanticsNode): String {
            val c = node.config
            val text = c.getOrNull(SemanticsProperties.Text)?.joinToString("|") { it.text }.orEmpty()
            val desc = c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("|").orEmpty()
            val state = listOfNotNull(
                c.getOrNull(SemanticsProperties.Role)?.toString(),
                c.getOrNull(SemanticsProperties.ToggleableState)?.name,
                if (c.getOrNull(SemanticsProperties.Selected) == true) "selected" else null,
                if (c.getOrNull(SemanticsProperties.Focused) == true) "focused" else null,
                if (c.contains(SemanticsProperties.Disabled)) "disabled" else null,
                c.getOrNull(SemanticsProperties.TextSelectionRange)?.let { "sel ${it.start}..${it.end}" },
                c.getOrNull(SemanticsProperties.StateDescription),
                c.getOrNull(SemanticsProperties.IsDialog)?.let { "dialog" },
            ).joinToString(",")
            val b = node.boundsInRoot
            return "$text;$desc;$state;${b.top.toInt()},${b.left.toInt()},${b.width.toInt()}x${b.height.toInt()}"
        }

        /** A control named [text] by itself or by a child, as an icon button is named by its icon. */
        fun labeled(text: String) = SemanticsMatcher("named $text") { subtree(it).any { node -> own(node) == text } }

        /** The node and everything under it. */
        fun subtree(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
            yield(node)
            node.children.forEach { yieldAll(subtree(it)) }
        }

        /** What the node itself says. */
        private fun own(node: SemanticsNode): String? {
            val c = node.config
            c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text?.let { return it }
            return c.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        }

        /** The node's own root: a dialog window has one of its own. */
        private fun rootOf(node: SemanticsNode): SemanticsNode = generateSequence(node) { it.parent }.last()

        /** What the node shows of itself inside its ancestors' bounds: each ancestor clips to what it laid out, except one that laid out nothing and lets its children overflow. */
        private fun clipped(node: SemanticsNode): Rect {
            var r = node.boundsInRoot
            var p = node.parent
            while (p != null) {
                val b = p.boundsInRoot
                if (b.width > 0 && b.height > 0) r = r.intersect(b)
                p = p.parent
            }
            return r
        }

        /** What the node says, for the report and for [CHANGES_NOTHING]: its text, else its description, else where it is. */
        fun key(node: SemanticsNode): String {
            own(node)?.let { return it }
            node.children.firstNotNullOfOrNull { own(it) }?.let { return it }
            val root = rootOf(node).boundsInRoot
            val b = node.boundsInRoot
            return if (b.width >= root.width * 0.9f && b.height >= root.height * 0.9f) "scrim" else "node at ${b.left.toInt()},${b.top.toInt()}"
        }

        /**
         * The scene's controls, in the order they are drawn: every node with a click action and, where it has one
         * too, its long-press. A scrim or a page drawn after a node covers it (the chat under the drawer, the drawer
         * under a sheet, the Settings page under one of its pages): a tap on those would land on the cover, so they
         * are not walked here, but where nothing covers them. A node whose visible part is empty is left out.
         */
        fun controls(): List<Control> {
            val nodes = actionables(ACTION).fetchSemanticsNodes()
            val keys = nodes.map(::key)
            val controls = mutableListOf<Control>()
            nodes.forEachIndexed { i, node ->
                val shown = clipped(node).let { it.width > 0 && it.height > 0 }
                val covered = (i + 1 until nodes.size).any { isCover(nodes[it], keys[it]) }
                val c = Control(i, keys[i], long = false, covered = covered, shown = shown)
                controls += c
                if (node.config.contains(SemanticsActions.OnLongClick)) controls += c.copy(long = true)
            }
            return controls
        }

        /** Whether a node covers all drawn before it: a scrim, or at the top left a page's Back, or the X that takes its place while rows are chosen on a full page. */
        private fun isCover(node: SemanticsNode, name: String): Boolean {
            val b = node.boundsInRoot
            val root = rootOf(node).boundsInRoot
            return (name == "scrim" && b.width >= root.width * 0.9f && b.height >= root.height * 0.9f) ||
                ((name.startsWith("Back") || (name == KargaSelectCopy.DONE && scene.name in listOf("choosing chats in the search", "choosing automations"))) && b.left <= root.width * 0.2f && b.top <= root.height * 0.12f)
        }

        /** The node of a control on this composition, when it is where the walk found it. */
        fun node(control: Control): SemanticsNodeInteraction? {
            val nodes = actionables(ACTION).fetchSemanticsNodes()
            if (control.index >= nodes.size) return null
            if (key(nodes[control.index]) != control.key) return null
            return actionables(ACTION)[control.index]
        }

        /**
         * A tap where the node is visible and nothing drawn after it, as a finger would put it: the middle of what
         * it shows, or else a point of it that a sheet over a scrim leaves free. A long-press is given to the node's
         * own action: a held text field also shows Android's magnifier, which has no surface here and throws.
         */
        fun take(control: Control) {
            val interaction = node(control) ?: return
            try {
                takeOn(interaction, control)
            } catch (e: IllegalStateException) {
                // the theme choice recreates the activity, and with it the composition goes, while the tap lands
                if (!e.message.orEmpty().contains("No compose hierarchies")) throw e
                recreated = true
            }
        }

        private fun takeOn(interaction: SemanticsNodeInteraction, control: Control) {
            if (control.long) {
                interaction.performSemanticsAction(SemanticsActions.OnLongClick)
            } else {
                val target = interaction.fetchSemanticsNode()
                val r = clipped(target)
                // what is drawn after the node and shows (a sheet over a scrim) takes the tap where it lies
                val after = allNodes().dropWhile { it.id != target.id }.drop(1).filter { shows(it) && !subtree(target).any { n -> n.id == it.id } }.map(::clipped)
                // a scrim's middle is where its sheet lies: its edges are tried first
                val at = points(r, edgesFirst = control.key == "scrim").firstOrNull { p -> after.none { it.contains(p) } } ?: Offset(r.width / 2f, r.height / 2f)
                interaction.performTouchInput { click(at) }
            }
            settleAfterTap()
        }

        /** Whether a node shows something a finger would land on: an action, a text or a description. */
        private fun shows(node: SemanticsNode): Boolean = node.config.contains(SemanticsActions.OnClick) || node.config.contains(SemanticsActions.OnLongClick) ||
            node.config.contains(SemanticsProperties.Text) || node.config.contains(SemanticsProperties.ContentDescription)

        /** Points across the rect: the middle, then the ones far from the middle before those near it; or that order turned about. */
        private fun points(r: Rect, edgesFirst: Boolean = false): Sequence<Offset> {
            val middle = Offset(r.width / 2f, r.height / 2f)
            val grid = (1..8).flatMap { y -> (1..8).map { x -> Offset(r.width * x / 9f, r.height * y / 9f) } }
                // of the four corners the right ones first: the drawer lies on the left, and its panel takes a tap without a word
                .sortedWith(compareByDescending<Offset> { (it - middle).getDistance().toInt() }.thenByDescending { it.x })
            return if (edgesFirst) grid.asSequence() + sequenceOf(middle) else sequenceOf(middle) + grid.asSequence()
        }

        fun settleAfterTap() {
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(TAP_MS)
            compose.waitForIdle()
        }

        // steps a scene takes
        /** Taps the first control whose text is [text] or whose description is [text]. */
        fun tap(text: String) { actionables(ACTION and labeled(text)).onFirst().performClick(); settleAfterTap() }

        /** Holds the first node whose text is [text] or whose description is [text], as the drawer's rows and rail are held. */
        fun longPress(text: String) { actionables(ACTION and labeled(text)).onFirst().performTouchInput { longClick() }; settleAfterTap() }
        /** Types [text] into the field named [into], the composer unless said. */
        fun type(text: String, into: String = KargaChatCopy.ASK) { actionables(ACTION and labeled(into)).onFirst().performTextInput(text); settleAfterTap() }
        fun run(body: () -> Unit) { compose.runOnIdle(body); settleAfterTap() }
        val chat get() = live.chat
        val host get() = live.host
    }

    private class Scene(
        /** The part of the route the scene belongs to, as [walk] takes one at a time. */
        val part: String,
        val name: String,
        val rows: List<TypedChatTurn> = emptyList(),
        val dictation: Boolean = false,
        val micAllowed: Boolean = true,
        val engineReady: Boolean = true,
        val engineStopped: (MutableSharedFlow<SttResult>) -> Unit = {},
        val bots: KargaBotsUi? = null,
        val demo: Boolean = false,
        val prepare: (Port) -> Unit = {},
        /** What the scene is given before its controls are read; most need nothing. */
        val quiet: Long = 0L,
        val steps: (Stage) -> Unit = {},
    )

    // ── the walk ──────────────────────────────────────────────────────────────────────────────────────────────

    /** The test that walks one part: the whole [PARTS] list has a method, and a scene has a part. */
    @Test
    fun `every scene belongs to a part that is walked`() {
        val parts = scenes().map { it.part }.toSet()
        assertEquals("a scene's part has no walk, or a walk has no scene", PARTS.toSet(), parts)
        assertEquals("a part's count is missing, or names a part that is not walked", PARTS.toSet(), DRAWN.keys)
    }

    @Test
    fun `every control of the chat does something`() = walk(CHAT)

    @Test
    fun `every control of the turns that ask does something`() = walk(ASKS)

    @Test
    fun `every control of the attachments and the dictation does something`() = walk(ATTACH)

    @Test
    fun `every control of the model sheet does something`() = walk(MODEL)

    @Test
    fun `every control of the drawer, the search and the chat actions does something`() = walk(DRAWER)

    @Test
    fun `every control of Settings does something`() = walk(SETTINGS)

    @Test
    fun `every control of Automations does something`() = walk(AUTOMATIONS)

    @Test
    fun `every control of Capabilities does something`() = walk(CAPABILITIES)

    @Test
    fun `every control of the demo does something`() = walk(DEMO)

    /**
     * Takes every control of every scene of [part], in turn, on a fresh composition each, in the activity the scene
     * keeps. One test per part, not one for the route: Robolectric frees an activity's resources table and its themes
     * on a finalizer, which a worker busy with a whole suite gets to late, so what a method opened stays reachable for
     * the rest of the run; with an activity per composition the whole route left over a hundred alive at once, enough
     * to fail the class after this one for want of memory. The idle at the end releases what the last composition left
     * on the main looper, so that nothing of this walk goes into the next class.
     */
    private fun walk(part: String) {
        val failures = mutableListOf<String>()
        val listed = CHANGES_NOTHING.keys.filter { it.scene in scenesOf(part).map { scene -> scene.name } }.toMutableSet()
        var walked = 0
        val scenes = scenesOf(part)
        for (scene in scenes) {
            var window = Window()
            try {
                val stage = Stage(scene, mutableListOf(), window)
                val controls: List<Control>
                try {
                    scene.steps(stage)
                    controls = stage.controls()
                } catch (e: Exception) {
                    // a step taps what an earlier control should have put on screen: that control is named by its own scene
                    failures += "'${scene.name}': its steps could not be taken: ${e.message?.lines()?.firstOrNull()}"
                    continue
                } catch (e: AssertionError) {
                    failures += "'${scene.name}': its steps could not be taken: ${e.message?.lines()?.firstOrNull()}"
                    continue
                } finally {
                    stage.close()
                }
                for (control in controls) {
                    if (control.covered || !control.shown) continue
                    walked++
                    val calls = mutableListOf<String>()
                    val here = Stage(scene, calls, window)
                    try {
                        scene.steps(here)
                        val before = here.snapshot()
                        here.take(control)
                        val after = here.snapshot()
                        val where = "'${scene.name}': ${if (control.long) "long-press on " else ""}'${control.key}'"
                        val entry = Where(scene.name, control.key, control.long)
                        if (before == after) {
                            val reason = CHANGES_NOTHING[entry]
                            if (reason == null) failures += "$where changed nothing" else listed -= entry
                        } else if (CHANGES_NOTHING.containsKey(entry)) {
                            failures += "$where is listed as changing nothing (${CHANGES_NOTHING.getValue(entry)}), but it does: drop the entry"
                        }
                    } catch (e: Exception) {
                        failures += "'${scene.name}': '${control.key}' could not be taken: ${e.message?.lines()?.firstOrNull()}"
                    } catch (e: AssertionError) {
                        failures += "'${scene.name}': '${control.key}' could not be taken: ${e.message?.lines()?.firstOrNull()}"
                    } finally {
                        here.close()
                    }
                    // the theme choice went with the activity: what is left of the scene opens in one that has not chosen
                    if (here.recreated) {
                        window.close()
                        window = Window()
                    }
                }
            } finally {
                window.close()
            }
        }
        for (left in listed) failures += "'${left.scene}': '${left.key}'${if (left.long) " (held)" else ""} is listed as changing nothing, but the scene has no such control: drop the entry"
        // the last composition stays on the main looper until the looper runs once more: left there, it went with the
        // worker into the next test class, where a test short of memory failed
        compose.waitForIdle()
        // a walk that took nothing would pass: the part must still add up to what it draws
        assertTrue("$part: $walked control(s) walked over ${scenes.size} scenes, fewer than the ${DRAWN[part]} it drew before", walked >= DRAWN.getValue(part))
        assertTrue(failures.joinToString("\n", prefix = "$part: ${failures.size} control(s) do nothing or are listed wrongly:\n"), failures.isEmpty())
    }

    // ── the scenes ────────────────────────────────────────────────────────────────────────────────────────────

    private fun complete(prompt: String, reply: String, row: Long? = null) = TypedChatTurn(prompt, reply, status = TypedChatTurn.Status.Complete, replyRow = row)

    private val first = complete("Why did the nightly backup fail?", "The disk was full: /var/backups was at 98%. I pruned the snapshots older than 30 days.", row = 11)
    private val rich = TypedChatTurn(
        prompt = "Check the NAS plan", status = TypedChatTurn.Status.Complete, replyRow = 12,
        reply = "Here is the plan.\n\n| Step | When |\n| --- | --- |\n| Prune | tonight |\n\n```bash\ndf -h\n```\n\nThat frees 41 GB.",
        reasoning = TurnReasoning("Thought for 6s", "Checked the disk and the snapshot list."),
        tools = listOf(
            ToolCall(ToolCall.Kind.Terminal, "df -h", "odin", running = false, detail = ToolDetail("df -h", "terminal", "bash", "df -h", "/dev/sda1 98%")),
            ToolCall(ToolCall.Kind.File, "snapshots.txt", "odin", running = true),
        ),
    )
    private val running = TypedChatTurn("And the NAS?", "Wor", status = TypedChatTurn.Status.Sending, turnId = "t1")
    private val approval = TypedChatTurn(
        "prune the old snapshots", "About to prune.", status = TypedChatTurn.Status.Sending,
        approval = TurnApproval("req-approval", "rm -rf /var/backups/old", "Free up space on the backup disk", allowSession = true, allowAlways = true),
    )
    private val question = TypedChatTurn(
        "schedule the prune", "", status = TypedChatTurn.Status.Sending,
        question = TurnQuestion("req-question", "Which day should it run?", listOf("Monday", "Wednesday", "Friday")),
    )
    private val secret = TypedChatTurn("back up to the NAS", "", status = TypedChatTurn.Status.Sending, secret = TurnSecret("req-secret", TurnSecretKind.Secret, "The API token for the NAS"))
    private val karga = KargaBotRow("karga", isDefault = true)
    private val ops = KargaBotRow("ops", running = false)
    private val several = KargaBotsUi(server = "studio", active = "karga", rail = listOf(karga, ops), all = listOf(karga, ops))
    private val notRunning = KargaBotsUi(server = "studio", active = "ops", rail = listOf(karga, ops), all = listOf(karga, ops))
    private val serverError: (MutableSharedFlow<SttResult>) -> Unit = { it.tryEmit(SttResult.Error("the server said no", reason = SttFailureReason.Server)) }

    /** The raw words of a take, and what the cleanup makes of them. */
    private val raw = "uh check the nightly backup also the photo sync job"
    private val refined = "Check the nightly backup. Also check the photo sync job."

    /** A refined dictated draft, as a settled take leaves it, with its chip over the composer. */
    private fun dictated(stage: Stage) {
        stage.chat.refiner = { refined }
        stage.chat.acceptDictation(raw)
    }

    private fun menu(stage: Stage) = stage.tap(KargaChatCopy.MENU)
    private fun settings(stage: Stage) { menu(stage); stage.tap(KargaChatsCopy.SETTINGS) }
    private fun modelSheet(stage: Stage) = stage.tap("glm-5.4 • Medium")
    private fun chatActions(stage: Stage) { menu(stage); stage.longPress("NAS backup plan") }

    private fun newAutomation(stage: Stage) { menu(stage); stage.tap(KargaChatsCopy.AUTOMATIONS); stage.tap(KargaCreateCopy.NEW) }

    private fun scheduleStep(stage: Stage) {
        newAutomation(stage)
        stage.type("Nightly check", into = KargaCreateCopy.NAME)
        stage.type("Check the backup", into = KargaCreateCopy.PROMPT)
        stage.tap(KargaCreateCopy.CONTINUE)
    }

    private fun scenesOf(part: String) = scenes().filter { it.part == part }

    private fun scenes(): List<Scene> = listOf(
        Scene(CHAT, "a new chat", dictation = true),
        Scene(CHAT, "a new chat with a draft", dictation = true, steps = { it.type("prune the snapshots") }),
        Scene(CHAT, "complete turns", rows = listOf(first, rich)),
        Scene(CHAT, "a running reply", rows = listOf(first, running), quiet = QUIET_MS),
        Scene(CHAT, "a running reply with a waiting message", rows = listOf(first, running), steps = { it.type("and then?"); it.tap(KargaChatCopy.SEND) }),
        Scene(CHAT, "an interrupted and a failed turn", rows = listOf(TypedChatTurn("first", "part of an answer", status = TypedChatTurn.Status.Interrupted), TypedChatTurn("second", "", status = TypedChatTurn.Status.Failed, failure = "The provider stayed rate-limited."))),
        Scene(CHAT, "a message not sent yet", rows = listOf(TypedChatTurn("prune now", "", status = TypedChatTurn.Status.Sending, unsent = true))),
        Scene(CHAT, "a chat that could not be opened", prepare = { it.openFails = true }, steps = { it.run { it.chat.openChat("broken") } }),
        Scene(ASKS, "an approval", rows = listOf(approval)),
        Scene(ASKS, "the approval's More sheet", rows = listOf(approval), steps = { it.tap(KargaApprovalCopy.MORE) }),
        Scene(ASKS, "the approval's Always dialog", rows = listOf(approval), steps = { it.tap(KargaApprovalCopy.MORE); it.tap(KargaApprovalCopy.ALWAYS) }),
        Scene(ASKS, "a question", rows = listOf(question)),
        Scene(ASKS, "a secret", rows = listOf(secret)),
        Scene(ATTACH, "staged attachments, one failed", steps = {
            it.run {
                it.chat.addAttachment("notes.txt", "1 KB", KargaAttachKind.File, "text/plain", ByteArray(4))
                it.chat.refuseAttachment("big.bin", "12 MB", KargaAttachKind.File, ATTACH_FAILED_REASON)
            }
        }),
        Scene(ATTACH, "a dictated draft with its chip", dictation = true, steps = { dictated(it) }),
        Scene(ATTACH, "the review from the refined side", dictation = true, steps = { dictated(it); it.tap(KargaChatCopy.REFINED) }),
        Scene(ATTACH, "the review from the original side", dictation = true, steps = { dictated(it); it.run { it.chat.useOriginal() }; it.tap(KargaChatCopy.ORIGINAL) }),
        Scene(ATTACH, "the microphone question", dictation = true, micAllowed = false, steps = { it.tap(KargaChatCopy.DICTATE) }),
        Scene(ATTACH, "the microphone-off sheet", dictation = true, micAllowed = false, steps = {
            it.tap(KargaChatCopy.DICTATE)
            it.tap("While using the app")
            it.run { it.launches.answer("android.permission.RECORD_AUDIO", false) }
        }),
        Scene(ATTACH, "recording", dictation = true, steps = { it.run { it.host.micTapped() } }),
        Scene(ATTACH, "transcription failed", dictation = true, engineStopped = serverError, steps = { it.run { it.host.micTapped(); it.host.finishRecording() } }),
        Scene(ATTACH, "speech unavailable", dictation = true, engineReady = false, steps = { it.run { it.host.micTapped() } }),
        Scene(CHAT, "the goal banner", prepare = { it.goal = "⊙ Goal set: Get the nightly backup green again" }),
        Scene(CHAT, "the paused goal banner", prepare = { it.goal = "⏸ Goal paused: Get the nightly backup green again" }),
        Scene(CHAT, "the context banner", prepare = { it.usage = ContextUsage("glm-5.4", 90_000, 100_000, 90, 0) }),
        Scene(CHAT, "the context sheet", prepare = { it.usage = ContextUsage("glm-5.4", 90_000, 100_000, 90, 0) }, steps = { it.tap(KargaContextCopy.DETAILS) }),
        // BL-65: the sheet closed over Compress, and the row stands where the compressed row will until the answer
        Scene(CHAT, "a compression under way", prepare = { it.usage = ContextUsage("glm-5.4", 90_000, 100_000, 90, 0); it.compressing = true }, steps = { it.tap(KargaContextCopy.DETAILS); it.tap(KargaContextCopy.COMPRESS) }),
        Scene(CHAT, "the command palette", steps = { it.type("/") }),
        Scene(MODEL, "the model sheet", steps = { modelSheet(it) }),
        Scene(MODEL, "the model sheet's providers", steps = { modelSheet(it); it.tap(KargaModelCopy.MORE_MODELS) }),
        Scene(ATTACH, "the attach sheet", steps = { it.tap(KargaChatCopy.ATTACH) }),
        Scene(CHAT, "the message sheet", rows = listOf(first), steps = { it.tap(KargaChatCopy.MORE) }),
        Scene(CHAT, "Select text", rows = listOf(first), steps = { it.tap(KargaChatCopy.MORE); it.tap(KargaAgentCopy.SELECT_TEXT) }),
        Scene(CHAT, "the tool detail", rows = listOf(rich), steps = { it.tap("df -h") }),
        Scene(DRAWER, "the drawer", steps = { menu(it) }),
        Scene(DRAWER, "the drawer with several bots", bots = several, steps = { menu(it) }),
        Scene(DRAWER, "the drawer with the list's line", prepare = { it.listFails = true }, steps = { menu(it) }),
        Scene(DRAWER, "the search with results", steps = { menu(it); it.tap(KargaChatsCopy.SEARCH_CHATS); it.type("backu", into = KargaChatsCopy.SEARCH_CHATS) }),
        Scene(DRAWER, "the chat actions sheet", steps = { chatActions(it) }),
        Scene(DRAWER, "choosing chats in the drawer", steps = { menu(it); it.tap(KargaSelectCopy.SELECT); it.tap(KargaSelectCopy.SELECT_ALL) }),
        Scene(DRAWER, "choosing chats in the search", steps = { menu(it); it.tap(KargaChatsCopy.SEARCH_CHATS); it.type("backu", into = KargaChatsCopy.SEARCH_CHATS); it.tap(KargaSelectCopy.SELECT); it.tap(KargaSelectCopy.SELECT_ALL) }),
        Scene(DRAWER, "the open chat's actions", rows = listOf(first), steps = { it.tap(KargaChatCopy.CHAT_OPTIONS) }),
        Scene(DRAWER, "the rename sheet", steps = { chatActions(it); it.tap(KargaChatsCopy.RENAME) }),
        Scene(DRAWER, "the delete dialog", steps = { chatActions(it); it.tap(KargaChatsCopy.DELETE) }),
        Scene(SETTINGS, "Settings", steps = { settings(it) }, quiet = QUIET_MS),
        Scene(SETTINGS, "Settings › Notifications", steps = { settings(it); it.tap(KargaSettingsCopy.NOTIFICATIONS) }),
        Scene(SETTINGS, "Settings › Approvals", steps = { settings(it); it.tap(KargaSettingsCopy.APPROVALS) }),
        Scene(SETTINGS, "Settings › Default model", steps = { settings(it); it.tap(KargaModelCopy.DEFAULT_MODEL) }),
        Scene(SETTINGS, "Settings › Dictation", dictation = true, steps = { settings(it); it.tap(KargaSettingsCopy.DICTATION) }),
        Scene(SETTINGS, "Settings › Language", dictation = true, steps = { settings(it); it.tap(KargaSettingsCopy.LANGUAGE) }),
        Scene(SETTINGS, "Settings › Dictation off", steps = { settings(it); it.tap(KargaDictationSetupCopy.OFF_LABEL) }),
        Scene(SETTINGS, "Settings › Theme", steps = { settings(it); it.tap(KargaSettingsCopy.THEME) }),
        Scene(SETTINGS, "Settings › Servers", steps = { settings(it); it.tap(KargaServerCopy.SERVERS) }),
        Scene(SETTINGS, "Settings › Restart Hermes", steps = { settings(it); it.tap(KargaRestartCopy.ROW) }),
        Scene(SETTINGS, "Settings › Bots", bots = several, steps = { settings(it); it.tap(KargaBotsCopy.BOTS) }),
        Scene(AUTOMATIONS, "Automations", prepare = { it.automations = JOBS }, steps = { menu(it); it.tap(KargaChatsCopy.AUTOMATIONS) }),
        Scene(AUTOMATIONS, "an automation", prepare = { it.automations = JOBS }, steps = { menu(it); it.tap(KargaChatsCopy.AUTOMATIONS); it.tap("Nightly backup check") }),
        Scene(AUTOMATIONS, "where it reports", prepare = { it.automations = JOBS }, steps = { menu(it); it.tap(KargaChatsCopy.AUTOMATIONS); it.tap("Nightly backup check"); it.tap(KargaAutomationCopy.DELIVERS_TO) }),
        Scene(AUTOMATIONS, "the automation's delete dialog", prepare = { it.automations = JOBS }, steps = { menu(it); it.tap(KargaChatsCopy.AUTOMATIONS); it.tap("Nightly backup check"); it.tap(KargaAutomationCopy.DELETE) }),
        Scene(AUTOMATIONS, "choosing automations", prepare = { it.automations = JOBS }, steps = { menu(it); it.tap(KargaChatsCopy.AUTOMATIONS); it.tap(KargaSelectCopy.SELECT); it.tap("Nightly backup check") }),
        Scene(AUTOMATIONS, "a new automation", steps = { newAutomation(it) }),
        Scene(AUTOMATIONS, "the schedule step", steps = { scheduleStep(it) }),
        Scene(AUTOMATIONS, "an interval schedule", steps = { scheduleStep(it); it.tap(ScheduleKind.REPEAT.label) }),
        Scene(AUTOMATIONS, "the time wheel", steps = { scheduleStep(it); it.tap(ScheduleKind.ONCE.label); it.tap(KargaCreateCopy.TIME) }),
        Scene(AUTOMATIONS, "the date picker", steps = { scheduleStep(it); it.tap(ScheduleKind.ONCE.label); it.tap(KargaCreateCopy.DATE); it.tap("15") }),
        Scene(AUTOMATIONS, "the review step", steps = { scheduleStep(it); it.tap(KargaCreateCopy.REVIEW_SCHEDULE) }),
        Scene(CAPABILITIES, "Capabilities", prepare = { it.skills = listOf(com.karga.android.ui.chat.SkillGroup("Files", listOf("find", "grep"))); it.toolsets = listOf(com.karga.android.ui.chat.ToolsetSummary("terminal", "Run shell commands", 4, enabled = true)); it.memory = com.karga.android.ui.chat.MemoryStatus("", listOf(com.karga.android.ui.chat.MemoryProviderRow("vector", "Vector store", true, false, "not configured")), emptyMap()); it.mcp = listOf(com.karga.android.ui.chat.McpServerRow("files", "stdio", 3, connected = true, needsAuth = false, disabled = false)) }, steps = { menu(it); it.tap(KargaChatsCopy.CAPABILITIES) }),
        Scene(CAPABILITIES, "Capabilities › Tools", prepare = { it.toolsets = listOf(com.karga.android.ui.chat.ToolsetSummary("terminal", "Run shell commands", 4, enabled = true)) }, steps = { menu(it); it.tap(KargaChatsCopy.CAPABILITIES); it.tap("Tools") }),
        Scene(CAPABILITIES, "Capabilities › Memory", prepare = { it.memory = com.karga.android.ui.chat.MemoryStatus("", listOf(com.karga.android.ui.chat.MemoryProviderRow("vector", "Vector store", true, false, "not configured")), emptyMap()) }, steps = { menu(it); it.tap(KargaChatsCopy.CAPABILITIES); it.tap("Memory") }),
        Scene(CAPABILITIES, "Capabilities › MCP", prepare = { it.mcp = listOf(com.karga.android.ui.chat.McpServerRow("files", "stdio", 3, connected = true, needsAuth = false, disabled = false)) }, steps = { menu(it); it.tap(KargaChatsCopy.CAPABILITIES); it.tap("MCP") }),
        Scene(DRAWER, "the bot menu", bots = several, steps = { menu(it); it.longPress(KargaBotsCopy.railLabel("ops")) }),
        Scene(DRAWER, "the not-running sheet", bots = notRunning),
        Scene(DEMO, "the demo", demo = true),
        Scene(DEMO, "the demo with its sheet", demo = true, steps = { it.run { it.demo!!.ask() } }),
    )

    companion object {
        /** What a scene that waits on its own is given before its controls are read: past the 1.2 s a quiet stretch takes to say "Thinking" and the 6 s Settings takes to say "Unknown". */
        private const val QUIET_MS = 7_000L
        /** What a tap is given to land: its reads and motion, short of the 4 s a toast stays. */
        private const val TAP_MS = 150L

        /**
         * The parts of the route, each with its own walk. [walk] says why there is not one for the whole route; the
         * methods are one per part, and a scene that names a part outside this list fails `every scene belongs to a
         * part that is walked`.
         */
        private const val CHAT = "the chat"
        private const val ASKS = "the turns that ask"
        private const val ATTACH = "attachments and dictation"
        private const val MODEL = "the model sheet"
        private const val DRAWER = "the drawer, the search and the chat actions"
        private const val SETTINGS = "Settings"
        private const val AUTOMATIONS = "Automations"
        private const val CAPABILITIES = "Capabilities"
        private const val DEMO = "the demo"
        private val PARTS = listOf(CHAT, ASKS, ATTACH, MODEL, DRAWER, SETTINGS, AUTOMATIONS, CAPABILITIES, DEMO)

        /**
         * What each part at least walks now, some three quarters of its 488 controls. Below that a part has lost
         * scenes or controls, and would pass on too little.
         */
        private val DRAWN = mapOf(CHAT to 100, ASKS to 30, ATTACH to 40, MODEL to 15, DRAWER to 50, SETTINGS to 40, AUTOMATIONS to 60, CAPABILITIES to 15, DEMO to 20)

        /** A control of a scene as [CHANGES_NOTHING] names it: its scene, what it says, and whether it is held. */
        data class Where(val scene: String, val key: String, val long: Boolean = false)

        /** The composer's field. */
        private const val ASK = "Ask anything"

        /** Why a held text field changes nothing here. */
        private const val HELD_FIELD = "a text field's long-press selects the word at the finger, which the action alone has no place for"

        /** The scenes whose composer is empty. */
        private val EMPTY_DRAFT = listOf(
            "complete turns", "an interrupted and a failed turn", "a message not sent yet", "a chat that could not be opened",
            "staged attachments, one failed", "speech unavailable", "the goal banner", "the paused goal banner", "the context banner", "a compression under way", "the demo",
        )

        /**
         * The controls that rightly change nothing, by scene and text, each with its reason. A control that changes
         * nothing and is not here fails the walk; an entry whose control changed, or that matches no control of its
         * scene, fails it too.
         */
        val CHANGES_NOTHING: Map<Where, String> = buildMap {
            fun scenes(names: List<String>, key: String, reason: String, long: Boolean = false) = names.forEach { put(Where(it, key, long), reason) }

            // the composer's Send while nothing is typed: drawn disabled, for the voice that reads "Send" by its place
            scenes(EMPTY_DRAFT, "Send", "disabled: the draft is empty")
            put(Where("a question", "Confirm and continue"), "disabled: no option is chosen")
            put(Where("the rename sheet", "Save"), "disabled: the title is the chat's already")
            put(Where("a new automation", "Continue"), "disabled: the task has no name or no instructions")

            // the option chosen already
            put(Where("Settings › Approvals", "Manual"), "the server's mode already")
            put(Where("the schedule step", "Weekly"), "the kind chosen already")
            put(Where("the schedule step", "Mo"), "the day chosen already")
            put(Where("an interval schedule", "Interval"), "the kind chosen already")
            put(Where("an interval schedule", "30 min"), "the interval chosen already")
            put(Where("an interval schedule", "Minutes"), "the unit chosen already")
            put(Where("the date picker", "15"), "the day chosen already: the scene chose it")
            // each Capabilities scene opens on the tab it is named for
            put(Where("Capabilities", "Skills"), "the tab shown already")
            put(Where("Capabilities › Tools", "Tools"), "the tab shown already")
            put(Where("Capabilities › Memory", "Memory"), "the tab shown already")
            put(Where("Capabilities › MCP", "MCP"), "the tab shown already")

            // a scrim that keeps its sheet up
            put(Where("a secret", "scrim"), "F13: the sheet stays until Save or Skip; a tap outside does nothing")
            put(Where("the microphone question", "scrim"), "BL-23: the question stays until Allow or Don't allow")
            put(Where("the microphone-off sheet", "scrim"), "F09.03: the notice closes with Not now; a tap outside does nothing")
            put(Where("transcription failed", "scrim"), "F09.02: the composer stays inactive until Retry or Discard")

            // a text field: its long-press selects the word at the finger, which an action alone cannot place; the
            // scene's typing left the composer focused
            scenes(listOf("a new chat with a draft", "a running reply with a waiting message", "the command palette"), ASK, HELD_FIELD, long = true)
            put(Where("a running reply with a waiting message", ASK), "focused already: the scene typed into it")
        }

        /** Every node: the walk reads the whole tree. */
        val ANY = SemanticsMatcher("any node") { true }

        /** A node with a tap or a long-press. */
        val ACTION = SemanticsMatcher("click or long-press") { it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsActions.OnLongClick) }

        /** The server's chats, as the drawer lists them. */
        private val CHATS = listOf(
            ChatSummary(id = "nas", title = "NAS backup plan", startedAt = 1.0),
            ChatSummary(id = "mail", title = "Inbox summary", startedAt = 2.0),
            ChatSummary(id = "broken", title = "A chat that is gone", startedAt = 3.0),
        )
        private val COMMANDS = listOf(KargaCommand("/model", "Switch model"), KargaCommand("/goal", "Set a standing goal"), KargaCommand("/bg", "Run a prompt in a separate background session"))
        private val CATALOG = KargaSlashCatalog(
            commands = mapOf("model" to com.karga.android.contract.generated.CommandCatalogMeta(desktop = "hidden"), "goal" to com.karga.android.contract.generated.CommandCatalogMeta(desktop = "desktop")),
            canon = emptyMap(),
        )
        private val JOBS = listOf(
            com.karga.android.ui.chat.AutomationJob("nightly", "Nightly backup check", "0 6 * * *", "Check the backup", enabled = true, paused = false, nextRun = "tomorrow 06:00", lastRun = "today 06:00", lastStatus = "ok", deliver = "bot-chat"),
            com.karga.android.ui.chat.AutomationJob("digest", "Weekly digest", "0 8 * * 1", "Summarise the week", enabled = true, paused = true, nextRun = null, lastRun = "Monday", lastStatus = "ok", deliver = "bot-chat"),
        )
    }
}
