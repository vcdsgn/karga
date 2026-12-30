package com.karga.android.ui.karga.chat

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.karga.demo.KargaDemoCopy
import com.karga.android.net.SttSettings
import com.karga.android.notify.NoticeOpen
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.CountedResult
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TurnMark
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.chat.terminalRow
import com.karga.android.ui.chat.transcriptTurns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import com.karga.android.debug.KargaChatRoutePreview

/**
 * A finished tool row opens its detail (BL-22, F10.03) through the real route: over a fake port, the tap opens the sheet
 * with the input and the output; Copy on each block puts that block on the clipboard and leaves the sheet open, with no
 * toast; Back and a tapped notice close the sheet alone; a running row does not open and a stopped one opens with its
 * input; a call a stored chat keeps no output of says so; and in the demo the rows open too. BL-66: a stored chat's
 * detail is made by the tap that opens it, not by the read, and once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaToolDetailRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    private val output = "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%"
    private val df = ToolCall(
        kind = ToolCall.Kind.Terminal, title = "Ran command", target = "df -h /var/backups", running = false, id = "t1",
        detail = ToolDetail(heading = "Ran command", subtitle = "terminal · 1.4 s · exit 0", inputLanguage = "shell", input = "df -h /var/backups", output = output),
    )
    private val read = ToolCall(
        kind = ToolCall.Kind.File, title = "Read", target = "/var/log/backup.log", running = false, id = "t2",
        detail = ToolDetail(heading = "Read", subtitle = "read_file", inputLanguage = "text", input = "path: /var/log/backup.log\nlimit: 50", output = null, storedWithoutOutput = true),
    )
    private val stopped = ToolCall(
        kind = ToolCall.Kind.Terminal, title = "Shell", target = "du -sh /var/backups", running = false, stopped = true, id = "t3",
        detail = ToolDetail(heading = "Shell", subtitle = "", inputLanguage = "shell", input = "du -sh /var/backups", output = null),
    )
    private val running = ToolCall(
        kind = ToolCall.Kind.Terminal, title = "Shell", target = "ls -la /var/backups", running = true, id = "t4",
        detail = ToolDetail(heading = "Shell", subtitle = "", inputLanguage = "shell", input = "ls -la /var/backups", output = null),
    )

    /** A stored conversation whose calls stand where they happened: one before any word, one between two paragraphs. */
    private val conversation = listOf(
        TypedChatTurn(
            prompt = "Why did the nightly backup fail?", reply = "Let me look.\n\nThe disk is 98% full, so the nightly job stopped.", status = TypedChatTurn.Status.Complete,
            tools = listOf(df, read), timeline = listOf(TurnMark(0, toolId = "t1"), TurnMark(11, toolId = "t2")), replyRow = 12,
        ),
    )

    /** The server as the chat sees it: a stored conversation and sends. */
    private class Port : TypedChatPort {
        val sent = mutableListOf<String>()
        var rows: List<TypedChatTurn> = emptyList()

        override fun repeatsUnderId(): Boolean = true

        override suspend fun history(): ChatOpen = ChatOpen.Opened(rows)

        override suspend fun openChat(id: String): ChatOpen = ChatOpen.Opened(listOf(TypedChatTurn("in $id", "the child's reply", status = TypedChatTurn.Status.Complete)))

        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            return flowOf(TypedChatUpdate.Complete)
        }
    }

    /** The bots as the screens see them, for a tapped notice: the roster is the test's to give. */
    private class Bots : KargaBotsPort by KargaBotsPort.None {
        override val ui = MutableStateFlow<KargaBotsUi?>(null)
        override fun switchTo(name: String, leavingChat: String?): String? {
            ui.value = ui.value?.copy(active = name)
            return null
        }
    }

    private fun mic() = object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private val open = MutableStateFlow<NoticeOpen?>(null)
    private lateinit var live: KargaLiveChat

    private fun show(port: Port, bots: KargaBotsPort = KargaBotsPort.None, withNotice: Boolean = false) {
        live = KargaLiveChat(scope, SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent {
            KargaChatRoutePreview(
                live,
                dictationOn = false,
                serverHost = "studio",
                bots = bots,
                noticeOpen = if (withNotice) open else null,
                onNoticeOpened = { taken -> open.compareAndSet(taken, null) },
            )
        }
        compose.waitUntil(10_000) { live.chat.state.value.turns.isNotEmpty() }
        compose.waitForIdle()
    }

    private val temp = File.createTempFile("karga-demo", "").let { it.delete(); it }

    /** The demo's route (the ready-made conversation, no server), as the app shows it. */
    private fun showDemo(): DemoChat {
        val demo = DemoChat(scope, SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false }), temp)
        compose.setContent {
            KargaChatRoutePreview(demo.live, dictationOn = true, serverHost = KargaDemoCopy.STATUS, media = demo.media, demo = demo, bots = demo.bots, onQuitDemo = {})
        }
        compose.waitUntil(10_000) { demo.live.chat.state.value.turns.isNotEmpty() }
        compose.waitForIdle()
        return demo
    }

    private fun sheetShown() = compose.onAllNodesWithText(KargaAgentCopy.INPUT).fetchSemanticsNodes().isNotEmpty()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun clipboard(): String? =
        (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip?.getItemAt(0)?.coerceToText(compose.activity)?.toString()

    private fun back() = compose.activity.onBackPressedDispatcher.onBackPressed()

    private fun prompts() = live.chat.state.value.turns.map { it.prompt }

    @Test
    fun `a tap on a finished tool row opens the sheet with its input and its output, wherever the row stands`() {
        val port = Port().apply { rows = conversation }
        show(port)
        // the reply reads as it did, cut where the calls happened
        compose.onNodeWithText("Let me look", substring = true).assertIsDisplayed()
        compose.onNodeWithText("The disk is 98% full, so the nightly job stopped", substring = true).assertIsDisplayed()
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("terminal · 1.4 s · exit 0").assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.INPUT).assertIsDisplayed()
        compose.onAllNodesWithText("df -h /var/backups").assertCountEquals(2)
        compose.onNodeWithText(KargaAgentCopy.OUTPUT).assertIsDisplayed()
        compose.onNodeWithText("/dev/sdb1", substring = true).assertIsDisplayed()
        back()
        compose.waitForIdle()
        assertFalse("Back closed it", sheetShown())
        // the second row, between the two paragraphs
        compose.onNodeWithText("/var/log/backup.log").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("path: /var/log/backup.log\nlimit: 50").assertIsDisplayed()
        compose.onNodeWithText("read_file").assertIsDisplayed()
        compose.onNodeWithText("Output isn’t shown once a chat is reopened.").assertIsDisplayed()
        assertTrue("no output block", compose.onAllNodesWithText(KargaAgentCopy.OUTPUT).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `Copy on each block puts that block on the clipboard, and the sheet stays with no toast`() {
        val port = Port().apply { rows = conversation }
        show(port)
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Copy shell").performClick()
        compose.waitForIdle()
        assertEquals("df -h /var/backups", clipboard())
        compose.onNodeWithContentDescription("Copy output").performClick()
        compose.waitForIdle()
        assertEquals(output, clipboard())
        assertTrue("the sheet stays open", sheetShown())
        assertFalse("no toast over it", shown(KargaRouteCopy.COPIED))
        compose.onNodeWithText("terminal · 1.4 s · exit 0").assertIsDisplayed()
    }

    @Test
    fun `Back closes the sheet alone`() {
        val port = Port().apply { rows = conversation }
        show(port)
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        assertTrue(sheetShown())
        back()
        compose.waitForIdle()
        assertFalse(sheetShown())
        compose.onNodeWithText("Let me look", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Why did the nightly backup fail?").assertIsDisplayed()
        compose.onNodeWithText("df -h /var/backups").assertIsDisplayed()
    }

    @Test
    fun `a tapped notice closes the sheet`() {
        val port = Port().apply { rows = conversation }
        val karga = listOf(KargaBotRow("karga", isDefault = true))
        val bots = Bots().apply { ui.value = KargaBotsUi(server = "studio", active = "karga", rail = karga, all = karga, rosterKnown = true) }
        show(port, bots, withNotice = true)
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        assertTrue(sheetShown())
        compose.runOnIdle { open.value = NoticeOpen(bot = "karga", storedId = "another chat") }
        compose.waitUntil(10_000) { prompts() == listOf("in another chat") }
        assertFalse("the sheet is gone", sheetShown())
    }

    @Test
    fun `a stopped call opens with its input alone`() {
        val port = Port().apply {
            rows = listOf(TypedChatTurn("check the sizes", status = TypedChatTurn.Status.Interrupted, tools = listOf(stopped)))
        }
        show(port)
        compose.onNodeWithText("du -sh /var/backups").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(KargaAgentCopy.INPUT).assertIsDisplayed()
        // the input block, beside the row it was opened from
        compose.onAllNodesWithText("du -sh /var/backups").assertCountEquals(2)
        assertTrue("nothing came back: no output block and no line about a reopened chat", compose.onAllNodesWithText(KargaAgentCopy.OUTPUT).fetchSemanticsNodes().isEmpty())
        assertFalse(shown("Output isn’t shown once a chat is reopened."))
        back()
        compose.waitForIdle()
        assertFalse(sheetShown())
    }

    @Test
    fun `a row still running is not tapped`() {
        val port = Port().apply {
            rows = listOf(TypedChatTurn("check the sizes", status = TypedChatTurn.Status.Sending, tools = listOf(running), timeline = listOf(TurnMark(0, toolId = "t4"))))
        }
        show(port)
        compose.onNodeWithText("ls -la /var/backups").assertHasNoClickAction()
        compose.onNodeWithText("ls -la /var/backups").performClick()
        compose.waitForIdle()
        assertFalse(sheetShown())
    }

    @Test
    fun `BL-66, a stored call's detail is made by the tap that opens it, not by the read, and once`() {
        val result = CountedResult(output)
        val port = Port().apply {
            rows = transcriptTurns(
                listOf(
                    TranscriptMessage(role = "user", text = "Why did the nightly backup fail?"),
                    terminalRow("t1", "df -h /var/backups", result.content),
                    TranscriptMessage(role = "assistant", text = "The disk is 98% full, so the nightly job stopped."),
                ),
            )
        }
        show(port)
        assertEquals("the read built no detail", 0, result.reads)
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("terminal · exit 0").assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.INPUT).assertIsDisplayed()
        compose.onNodeWithText("/dev/sdb1", substring = true).assertIsDisplayed()
        val built = result.reads
        assertTrue("the tap built it", built > 0)
        // closed and opened again: the row keeps what it made
        back()
        compose.waitForIdle()
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("terminal · exit 0").assertIsDisplayed()
        assertEquals("made once", built, result.reads)
    }

    @Test
    fun `the demo's rows open too`() {
        val demo = showDemo()
        compose.runOnIdle { assertTrue(demo.live.chat.openChat("demo-release")) }
        compose.waitUntil(10_000) { demo.live.chat.state.value.turns.singleOrNull()?.tools?.singleOrNull()?.id == "rel-1" }
        compose.waitForIdle()
        compose.onNodeWithText("git log v0.1.0..main --oneline").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(KargaAgentCopy.INPUT).assertIsDisplayed()
        compose.onNodeWithText("14 commits since v0.1.0").assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy shell").performClick()
        compose.waitForIdle()
        assertEquals("git log v0.1.0..main --oneline", clipboard())
        assertTrue("the sheet stays: a copy is nothing the demo cannot make", sheetShown())
        assertFalse("no call-to-action sheet", shown(KargaDemoCopy.SHEET_TITLE))
    }
}
