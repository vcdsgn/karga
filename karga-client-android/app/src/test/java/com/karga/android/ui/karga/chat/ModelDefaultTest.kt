package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.domain.ModelPicker
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.ModelChoiceProvider
import com.karga.android.ui.chat.ModelChoiceRow
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/** The default for new chats (K54): the rules that need no view. */
class ModelDefaultRulesTest {

    @Test
    fun `the default is written with --global, model and effort together, never --session`() {
        assertEquals("glm-5.3 --provider zai --reasoning high --global", ModelPicker.defaultSwitchValue("glm-5.3", "zai", "high"))
        assertEquals("glm-5.3 --provider zai --global", ModelPicker.defaultSwitchValue("glm-5.3", "zai", null))
        assertEquals("glm-5.3 --provider zai --global", ModelPicker.defaultSwitchValue("glm-5.3", "zai", "  "))
        // the chat's own switch is untouched (its flags keep their order)
        assertEquals("glm-5.3 --provider zai --session --reasoning high", ModelPicker.switchValue("glm-5.3", "zai", "high"))
    }

    @Test
    fun `the Settings row reads model and effort, or the model alone`() {
        assertEquals("glm-5.4 \u00b7 Medium", defaultModelLine("glm-5.4", "medium"))
        assertEquals("glm-5.4", defaultModelLine("glm-5.4", null))
        assertNull(defaultModelLine(null, "medium"))
        assertNull(defaultModelLine(" ", "medium"))
    }

    @Test
    fun `the sheets' strings`() {
        assertEquals("Model", KargaModelCopy.TITLE)
        assertEquals("Default model", KargaModelCopy.DEFAULT_MODEL)
        assertEquals("Reasoning", KargaModelCopy.EFFORT)
        assertEquals("More models", KargaModelCopy.MORE_MODELS)
        assertEquals("Make this your default?", KargaModelCopy.DEFAULT_TITLE)
        assertEquals("Set default", KargaModelCopy.SET_DEFAULT_SHORT)
        assertEquals("Cancel", KargaModelCopy.CANCEL)
    }

    @Test
    fun `a provider's row names the model in use, or how many models it offers`() {
        val current = KargaProviderEntry("zai", "Z.AI / GLM", 3, isCurrent = true, currentModel = "glm-5.3")
        val currentUnreported = KargaProviderEntry("zai", "Z.AI / GLM", 3, isCurrent = true)
        val other = KargaProviderEntry("anthropic", "Anthropic", 2, isCurrent = false, currentModel = "glm-5.3")
        assertEquals("glm-5.3 · Current model", KargaModelCopy.providerCaption(current))
        assertEquals("3 models", KargaModelCopy.providerCaption(currentUnreported))
        assertEquals("2 models", KargaModelCopy.providerCaption(other))
    }
}

/**
 * The chat's sheet through the real route (K54, V 2026-11-26): a pick changes this chat, keeps the sheet open and moves
 * the check; the sheet says nothing about defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ModelSwitchFlowTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** A default of glm-5.3 at medium, two models under one provider, and every default write remembered. */
    private class Port : TypedChatPort {
        var defaultModel = "glm-5.3"
        var defaultEffort = "medium"
        var sessionModel = "glm-5.3"
        var answer: ModelSwitch = ModelSwitch.Switched("glm-4.6", deferred = false)

        /** Every default write as `model|provider|effort|confirm`. */
        val writes = mutableListOf<String>()

        /** Every chat switch as `model|confirm`; [switchGuard] makes Hermes ask before an unconfirmed one. */
        val switches = mutableListOf<String>()
        var switchGuard: String? = null

        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        /** karga-dev #27: while set, a read of the default waits on it, as a slow server would. */
        var modelGate: CompletableDeferred<Unit>? = null

        override suspend fun defaultModel(): String {
            modelGate?.await()
            return defaultModel
        }

        /** karga-dev #27: the chat's reasoning level, as the bot on screen holds it. */
        var sessionEffort = "medium"

        override suspend fun defaultReasoningEffort(): String {
            return defaultEffort
        }
        override suspend fun reasoningEffort(): String {
            effortGate?.await()
            return restored ?: sessionEffort
        }

        /** karga-dev #27: the chat a launch restores, with its own level while it is the chat on screen; null: none. */
        var restored: String? = null

        override suspend fun history(): ChatOpen =
            restored?.let { ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", status = TypedChatTurn.Status.Complete))) } ?: ChatOpen.None

        override fun leaveChat() {
            restored = null
        }

        /** karga-dev #27: while set, a read of the chat's level waits on it, as a chat that is still being opened does. */
        var effortGate: CompletableDeferred<Unit>? = null

        /** A stored chat opens, with one turn. */
        override suspend fun openChat(id: String) = ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", status = TypedChatTurn.Status.Complete)))

        /** The context counters of the chat on screen, read after the same wait; null unless a test sets them. */
        var usage: ContextUsage? = null

        override suspend fun contextUsage(): ContextUsage? {
            effortGate?.await()
            return usage
        }
        override suspend fun modelChoices(): ModelChoices {
            return ModelChoices(
                current = sessionModel,
                provider = "zai",
                rows = listOf(ModelChoiceRow("glm-5.3", "zai", "Z.AI / GLM"), ModelChoiceRow("glm-4.6", "zai", "Z.AI / GLM")),
                providers = listOf(ModelChoiceProvider("zai", "Z.AI / GLM", listOf("glm-5.3", "glm-4.6"), isCurrent = true)),
            )
        }

        override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch {
            switches += "$model|$confirm"
            switchGuard?.let { if (!confirm) return ModelSwitch.NeedsConfirmation(it) }
            sessionModel = model
            return ModelSwitch.Switched(model, deferred = false)
        }

        override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch {
            writes += "$model|$providerSlug|$effort|$confirm"
            if (answer is ModelSwitch.Switched) {
                defaultModel = model
                defaultEffort = effort ?: defaultEffort
            }
            return answer
        }
    }

    private fun show(port: Port, bots: KargaBotsPort = KargaBotsPort.None, opens: kotlinx.coroutines.flow.MutableStateFlow<com.karga.android.notify.NoticeOpen?>? = null, bot: () -> String = { "karga" }) {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio", serverProfile = bot(), bots = bots, noticeOpen = opens, onNoticeOpened = { opens?.value = null }) }
    }

    private fun await(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a pick keeps the sheet open, moves the check and writes no default`() {
        val port = Port()
        show(port)
        await(topBarModelLabel(null, "glm-5.3", "medium"))
        compose.onNodeWithText(topBarModelLabel(null, "glm-5.3", "medium")).performClick()
        await(KargaModelCopy.TITLE)
        compose.onNodeWithText("glm-5.3").assertIsSelected()
        // the model in use opens its provider; another model there is one tap
        compose.onNodeWithText("glm-5.3").performClick()
        await("glm-4.6")
        compose.onNodeWithText("glm-4.6").performClick()
        compose.waitUntil(5_000) { port.sessionModel == "glm-4.6" }
        compose.waitForIdle()
        compose.onNodeWithText("glm-4.6").assertIsSelected()
        compose.onNodeWithText(KargaModelCopy.TITLE).assertExists()
        // nothing in this sheet about the default, and nothing written to it
        compose.onNodeWithText(KargaModelCopy.DEFAULT_MODEL).assertDoesNotExist()
        assertEquals(emptyList<String>(), port.writes)
    }

    @Test
    fun `a chat switch Hermes asks about first can be confirmed, in Hermes' words`() {
        val guard = "This chat has a large cached context. Switching re-reads it at the new model's price."
        val port = Port().apply { switchGuard = guard }
        show(port)
        await(topBarModelLabel(null, "glm-5.3", "medium"))
        compose.onNodeWithText(topBarModelLabel(null, "glm-5.3", "medium")).performClick()
        await(KargaModelCopy.TITLE)
        compose.onNodeWithText("glm-5.3").performClick()
        await("glm-4.6")
        compose.onNodeWithText("glm-4.6").performClick()
        await(guard)
        compose.onNodeWithText(KargaModelCopy.confirmSwitchTitle("glm-4.6")).assertExists()
        compose.onNodeWithText(KargaModelCopy.SWITCH_ANYWAY).performClick()
        compose.waitUntil(5_000) { port.sessionModel == "glm-4.6" }
        assertEquals(listOf("glm-4.6|false", "glm-4.6|true"), port.switches)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(guard).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun `keeping the current model switches nothing`() {
        val guard = "Hermes asks first."
        val port = Port().apply { switchGuard = guard }
        show(port)
        await(topBarModelLabel(null, "glm-5.3", "medium"))
        compose.onNodeWithText(topBarModelLabel(null, "glm-5.3", "medium")).performClick()
        await(KargaModelCopy.TITLE)
        compose.onNodeWithText("glm-5.3").performClick()
        await("glm-4.6")
        compose.onNodeWithText("glm-4.6").performClick()
        await(guard)
        compose.onNodeWithText(KargaModelCopy.KEEP_CURRENT).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(guard).fetchSemanticsNodes().isEmpty() }
        assertEquals("glm-5.3", port.sessionModel)
        assertEquals(listOf("glm-4.6|false"), port.switches)
    }

    /** karga-dev #27 (A12): a bot's model is its own, so the top bar reads it for the bot on screen, on every switch. */
    @Test
    fun `the top bar names the model of the bot on screen, read again on every switch`() {
        val port = Port()
        val bot = androidx.compose.runtime.mutableStateOf("karga")
        show(port) { bot.value }
        await(topBarModelLabel(null, "glm-5.3", "medium"))

        // ops runs another model, and holds its chats at low; its model's read is slow: the bar shows a placeholder
        // meanwhile, never karga's model
        port.defaultModel = "glm-4.6"
        port.sessionEffort = "low"
        val gate = CompletableDeferred<Unit>()
        port.modelGate = gate
        bot.value = "ops"
        compose.waitForIdle()
        assertTrue("the bot before's model is not left on the bar", compose.onAllNodesWithText(topBarModelLabel(null, "glm-5.3", "medium")).fetchSemanticsNodes().isEmpty())
        assertTrue("and not 'Not shared' before the read has answered", compose.onAllNodesWithText(com.karga.android.ui.karga.kit.KARGA_NOT_SHARED).fetchSemanticsNodes().isEmpty())
        // ops's level is read for it too, and karga's is never left beside its model
        gate.complete(Unit)
        await(topBarModelLabel(null, "glm-4.6", "low"))
        assertTrue("the bot before's level is not left beside the new model", compose.onAllNodesWithText(topBarModelLabel(null, "glm-4.6", "medium")).fetchSemanticsNodes().isEmpty())

        // back to karga: its model and its level again, from new reads
        port.defaultModel = "glm-5.3"
        port.sessionEffort = "medium"
        bot.value = "karga"
        await(topBarModelLabel(null, "glm-5.3", "medium"))
        compose.waitUntil(5_000) { compose.onAllNodesWithText(topBarModelLabel(null, "glm-4.6", "low")).fetchSemanticsNodes().isEmpty() }
    }

    /**
     * karga-dev #27: a stored chat is read for itself once it is open (the port waits for the open). Until that read
     * answers, the top bar names nothing of the chat before, neither its level nor its context (which names its
     * model): V's phone showed `Max`, the chat before's level, over a chat set to Medium for as long as that chat took
     * to load.
     */
    @Test
    fun `a chat that opens names nothing of the chat before, and then its own`() {
        val port = Port()
        val row = KargaBotRow(name = "karga", isDefault = true)
        val bots = object : KargaBotsPort by KargaBotsPort.None {
            override val ui = MutableStateFlow<KargaBotsUi?>(KargaBotsUi(server = "studio", active = "karga", rail = listOf(row), all = listOf(row)))
        }
        val opens = MutableStateFlow<com.karga.android.notify.NoticeOpen?>(null)
        // the chat before runs glm-4.6 by its own pick, at medium: the bar names both
        port.usage = ContextUsage(model = "glm-4.6", used = 10L, max = 100L, percent = 10, compressions = 0)
        show(port, bots = bots, opens = opens)
        await(topBarModelLabel("glm-4.6", null, "medium"))

        // a stored chat of the same bot opens, as a notice's tap opens it: its transcript and then its level and its
        // context are on their way
        port.sessionEffort = "low"
        port.usage = ContextUsage(model = "glm-5.3", used = 10L, max = 100L, percent = 10, compressions = 0)
        val gate = CompletableDeferred<Unit>()
        port.effortGate = gate
        opens.value = com.karga.android.notify.NoticeOpen(bot = "karga", storedId = "stored-9")
        compose.waitForIdle()
        assertTrue("the chat before's level is not left on the bar", compose.onAllNodesWithText(topBarModelLabel("glm-4.6", null, "medium")).fetchSemanticsNodes().isEmpty())
        assertTrue("nor beside the bot's own model", compose.onAllNodesWithText(topBarModelLabel(null, "glm-5.3", "medium")).fetchSemanticsNodes().isEmpty())
        assertTrue("nor its context, which would name the chat before's model", compose.onAllNodesWithText("glm-4.6").fetchSemanticsNodes().isEmpty())

        // the chat is open and read: its own model and level
        gate.complete(Unit)
        await(topBarModelLabel("glm-5.3", null, "low"))
    }

    /**
     * karga-dev #27: the chat a launch restores is on screen with no chat id of its own in the route, so New chat over
     * it changed no chat id and the top bar kept the restored chat's level over the new chat on V's phone. The
     * controller counts the chats it shows, that one included, and the bar is read again for the new chat.
     */
    @Test
    fun `a new chat over the chat a launch restored names the new chat's level, not the restored chat's`() {
        val port = Port().apply { restored = "high" }
        show(port)
        // the launch restores the last chat: its transcript, and its own level on the bar
        await("Hi")
        await(topBarModelLabel(null, "glm-5.3", "high"))

        // New chat over it: the new chat's level is on its way, and the restored chat's is not left on the bar meanwhile
        val gate = CompletableDeferred<Unit>()
        port.effortGate = gate
        compose.onNodeWithContentDescription("Chat options").performClick()
        compose.onNodeWithText("New chat").performClick()
        compose.waitForIdle()
        assertTrue("the restored chat's level is not left on the bar", compose.onAllNodesWithText(topBarModelLabel(null, "glm-5.3", "high")).fetchSemanticsNodes().isEmpty())
        gate.complete(Unit)
        await(topBarModelLabel(null, "glm-5.3", "medium"))
        assertTrue("the transcript of the chat before is gone with it", compose.onAllNodesWithText("Hi").fetchSemanticsNodes().isEmpty())
    }
}

/**
 * Settings › Default model (K54): its own sheet. A pick writes model and effort together and the check moves; an effort
 * pick writes it for the default model; a model Hermes guards is asked about in Hermes' words.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DefaultModelSheetTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** (as above) A default of glm-5.3 at medium, two models under one provider, and every default write remembered. */
    private class Port : TypedChatPort {
        var defaultModel = "glm-5.3"
        var defaultEffort = "medium"
        var sessionModel = "glm-5.3"
        var answer: ModelSwitch = ModelSwitch.Switched("glm-4.6", deferred = false)

        /** Every default write as `model|provider|effort|confirm`. */
        val writes = mutableListOf<String>()

        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        override suspend fun defaultModel() = defaultModel

        override suspend fun defaultReasoningEffort(): String {
            return defaultEffort
        }
        override suspend fun reasoningEffort(): String {
            return "medium"
        }
        override suspend fun modelChoices(): ModelChoices {
            return ModelChoices(
                current = sessionModel,
                provider = "zai",
                rows = listOf(ModelChoiceRow("glm-5.3", "zai", "Z.AI / GLM"), ModelChoiceRow("glm-4.6", "zai", "Z.AI / GLM")),
                providers = listOf(ModelChoiceProvider("zai", "Z.AI / GLM", listOf("glm-5.3", "glm-4.6"), isCurrent = true)),
            )
        }

        override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch {
            sessionModel = model
            return ModelSwitch.Switched(model, deferred = false)
        }

        override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch {
            writes += "$model|$providerSlug|$effort|$confirm"
            if (answer is ModelSwitch.Switched) {
                defaultModel = model
                defaultEffort = effort ?: defaultEffort
            }
            return answer
        }
    }

    private val saved = mutableListOf<String>()
    private val toasts = mutableListOf<String?>()

    private fun show(port: Port) {
        val chat = com.karga.android.ui.chat.TypedChatController(port, scope)
        val prefs = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("default-sheet-test", 0).also { it.edit().clear().commit() }
        compose.setContent {
            KargaDefaultModelSheet(
                chat = chat,
                prefs = prefs,
                open = true,
                onOpen = {},
                onSaved = { model, effort -> saved += "$model|$effort" },
                onToast = { toasts += it },
            )
        }
    }

    private fun await(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun pickGlm46() {
        await("glm-5.3")
        compose.onNodeWithText("glm-5.3").performClick()
        await("glm-4.6")
        compose.onNodeWithText("glm-4.6").performClick()
    }

    @Test
    fun `a pick writes model and effort together, and the check moves`() {
        val port = Port()
        show(port)
        await(KargaModelCopy.DEFAULT_MODEL)
        compose.onNodeWithText("glm-5.3").assertIsSelected()
        pickGlm46()
        compose.waitUntil(5_000) { saved.isNotEmpty() }
        assertEquals(listOf("glm-4.6|zai|medium|false"), port.writes)
        assertEquals(listOf("glm-4.6|medium"), saved)
        compose.onNodeWithText("glm-4.6").assertIsSelected()
        compose.onNodeWithText(KargaModelCopy.SHOW_REASONING).assertDoesNotExist()
    }

    @Test
    fun `an effort pick writes it for the default model`() {
        val port = Port().apply { answer = ModelSwitch.Switched("glm-5.3", deferred = false) }
        show(port)
        await("glm-5.3")
        compose.waitForIdle()
        compose.onNodeWithText("High").performClick()
        compose.waitUntil(5_000) { port.writes.isNotEmpty() }
        assertEquals(listOf("glm-5.3|zai|high|false"), port.writes)
    }

    @Test
    fun `a model Hermes guards asks in Hermes' words, and confirming writes again`() {
        val port = Port().apply { answer = ModelSwitch.NeedsConfirmation("Opus 4.1 can cost many times more per reply. Switch anyway?") }
        show(port)
        pickGlm46()
        await("Opus 4.1 can cost many times more per reply. Switch anyway?")
        port.answer = ModelSwitch.Switched("glm-4.6", deferred = false)
        compose.onNodeWithText(KargaModelCopy.SET_DEFAULT_SHORT).performClick()
        compose.waitUntil(5_000) { saved.isNotEmpty() }
        assertEquals(listOf("glm-4.6|zai|medium|false", "glm-4.6|zai|medium|true"), port.writes)
    }

    @Test
    fun `cancelling Hermes' guard writes nothing more and leaves no dialog`() {
        val port = Port().apply { answer = ModelSwitch.NeedsConfirmation("Opus 4.1 can cost many times more per reply. Switch anyway?") }
        show(port)
        pickGlm46()
        await("Opus 4.1 can cost many times more per reply. Switch anyway?")
        compose.onNodeWithText(KargaModelCopy.CANCEL).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Opus 4.1 can cost many times more per reply. Switch anyway?").fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("glm-4.6|zai|medium|false"), port.writes)
        assertEquals(emptyList<String>(), saved)
    }

    @Test
    fun `a default Hermes holds until the reply ends says so`() {
        val port = Port().apply { answer = ModelSwitch.Switched("glm-4.6", deferred = true) }
        show(port)
        pickGlm46()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<String?>(KargaModelCopy.DEFAULT_DEFERRED_TOAST), toasts)
    }
}
