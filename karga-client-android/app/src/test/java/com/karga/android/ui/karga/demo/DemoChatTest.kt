package com.karga.android.ui.karga.demo

import com.karga.android.audio.VoiceCapture
import com.karga.android.domain.MediaDelivery.MediaEntry
import com.karga.android.domain.MediaTags
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.SttEngine
import com.karga.android.stt.SttResult
import com.karga.android.stt.SttSession
import com.karga.android.ui.chat.AttachOutcome
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.SteerResult
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TurnMark
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.karga.chat.GoalRead
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaGoalStatus
import com.karga.android.ui.karga.chat.goalFromText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * K58: the demo is the real chat over a ready-made conversation, with no server. Reads come from [DemoContent]; every
 * change raises the call-to-action sheet and answers that nothing happened; nothing reaches a network or the disk.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DemoChatTest {
    private val scope = TestScope(dispatcher)

    /** How many times the sheet was asked for. */
    private var asked = 0
    private val ask: () -> Unit = { asked++ }

    @get:Rule
    val temp = TemporaryFolder()

    companion object {
        /**
         * The demo's chat runs on the main thread's scope (BL-06): here that is this dispatcher, set once and kept for the
         * whole class. A demo built by one test can still be returning from the I/O dispatcher (its speech check) when the
         * next one begins: setting Main again at that moment, or resuming on an unset one, fails that test.
         */
        private val dispatcher = UnconfinedTestDispatcher()

        @JvmStatic
        @BeforeClass
        fun main() = Dispatchers.setMain(dispatcher)

        @JvmStatic
        @AfterClass
        fun noMain() = Dispatchers.resetMain()
    }

    // ── the data interface: reads ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the drawer lists five conversations, newest first, and each one opens`() = runTest {
        val port = DemoChatPort(ask)
        val chats = (port.chats() as ChatListRead.Rows).rows
        assertEquals(5, chats.size)
        assertEquals("newest first", chats.map { it.startedAt }.sortedDescending(), chats.map { it.startedAt })
        assertEquals("distinct ids", chats.size, chats.map { it.id }.toSet().size)
        chats.forEach { assertTrue("'${it.id}' opens", (port.openChat(it.id) as ChatOpen.Opened).turns.isNotEmpty()) }
        assertEquals("an unknown chat opens onto nothing", ChatOpen.Opened(emptyList()), port.openChat("no-such-chat"))
        assertEquals(0, asked)
    }

    @Test
    fun `the chat opens on the first conversation, and it shows what a still conversation can`() = runTest {
        val turns = (DemoChatPort(ask).history() as ChatOpen.Opened).turns
        assertEquals(DemoContent.conversation(DemoContent.FIRST), turns)
        assertTrue(turns.size >= 3)
        assertTrue(turns.all { it.status == TypedChatTurn.Status.Complete })
        val first = turns[0]
        assertNotNull("a finished thinking row", first.reasoning)
        assertTrue("a thinking row that opens", first.reasoning!!.detail.isNotBlank())
        assertEquals("a file tool and a terminal tool", setOf(ToolCall.Kind.File, ToolCall.Kind.Terminal), first.tools.map { it.kind }.toSet())
        assertTrue("each finished tool opens its detail", first.tools.all { it.opensDetail })
        assertTrue("emphasis and inline code, which the app's text shows", first.reply.contains("**") && first.reply.contains('`'))
        assertFalse(
            "no fenced block and no bullet list anywhere: the app's text would show them as typed",
            turns.any { "```" in it.reply || "\n- " in it.reply || it.reply.startsWith("- ") },
        )
        assertEquals("two files sent back, as Hermes writes them", listOf(DemoContent.REPORT_PDF, DemoContent.DEMO_APK), MediaTags.values(first.reply))
        assertTrue(
            "on neighbouring lines, the way Hermes appends several files at once",
            first.reply.endsWith("MEDIA:${DemoContent.REPORT_PDF}\nMEDIA:${DemoContent.DEMO_APK}"),
        )
        assertFalse(
            "and the prose keeps neither file's name",
            listOf(DemoContent.REPORT_PDF, DemoContent.DEMO_APK).any { MediaTags.label(it) in MediaTags.render(first.reply) },
        )
        val second = turns[1]
        assertEquals("a message with an attachment", 1, second.attachments.size)
        assertEquals("a steer sent while it replied", listOf("and the temperatures"), second.steers)
        assertEquals("where the steer landed", 1, second.timeline.count { it.steer != null })
        assertEquals(1, second.notices.size)
        assertTrue("a dictated message", turns[2].source is PromptSource.Dictated)
    }

    @Test
    fun `two conversations wait the way a live chat does, one ran a sudo command, and one was interrupted`() {
        fun last(id: String) = DemoContent.conversation(id)!!.last()
        val approval = last("demo-disk")
        assertEquals(TypedChatTurn.Status.Sending, approval.status)
        assertNotNull(approval.approval)
        assertTrue("Allow for the session, but not Always", approval.approval!!.allowSession && !approval.approval.allowAlways)
        val question = last("demo-release")
        assertEquals(TypedChatTurn.Status.Sending, question.status)
        assertEquals(listOf("0.1.1", "0.2.0"), question.question!!.options)
        // Hermes ran its check, said what it found, then asked: the check's row, a mark closing the sentence, then the card
        assertEquals(listOf(TurnMark(at = 0, toolId = "disk-1"), TurnMark(at = approval.reply.length)), approval.timeline)
        assertEquals(listOf(TurnMark(at = 0, toolId = "rel-1"), TurnMark(at = question.reply.length)), question.timeline)
        val sudo = last("demo-update")
        assertEquals(TypedChatTurn.Status.Complete, sudo.status)
        assertEquals(
            "three commands, in order",
            listOf("apt list --upgradable", "sudo apt upgrade -y", "systemctl restart karga-dashboard"),
            sudo.tools.map { it.target },
        )
        assertEquals(TypedChatTurn.Status.Interrupted, last("demo-trip").status)
        for (id in listOf("demo-disk", "demo-release", "demo-update", DemoContent.FIRST, "demo-trip")) {
            for (turn in DemoContent.conversation(id).orEmpty()) {
                // a password prompt stays until it is answered, and nothing answers in the demo: a turn could never be left
                assertNull("$id ends on nothing that waits for the user", turn.secret)
            }
        }
    }

    @Test
    fun `the context and the goal belong to the conversation on screen`() = runTest {
        val port = DemoChatPort(ask)
        assertEquals(DemoContent.usage, port.contextUsage())
        assertEquals(DemoContent.GOAL, port.goalStatus())
        port.openChat("demo-disk")
        assertEquals(19, port.contextUsage()?.percent)
        assertNull("a conversation with no goal shows no banner", port.goalStatus())
        port.showing("demo-trip")
        assertEquals(5, port.contextUsage()?.percent)
        port.showing(null)
        assertEquals("no conversation named is the first", DemoContent.usage, port.contextUsage())
        val demo = DemoChat(scope, voice(), temp.root)
        assertEquals("the compressed row is the first conversation's", DemoContent.compressed, demo.compressedFor(null))
        assertEquals(DemoContent.compressed, demo.compressedFor(DemoContent.FIRST))
        assertNull(demo.compressedFor("demo-disk"))
    }

    @Test
    fun `every conversation opens from any other, a waiting one included`() = runTest {
        val chat = DemoChat(scope, voice(), temp.root).live.chat
        val ids = DemoContent.chats(0.0).map { it.id }
        for (from in ids) for (to in ids) {
            assertTrue("$from opens", chat.openChat(from))
            assertEquals("$from is on screen", DemoContent.conversation(from), chat.state.value.turns)
            // three of the five wait on an answer, which holds the real chat: nothing runs in the demo
            assertTrue("$to opens over $from", chat.openChat(to))
            assertEquals("$to replaces $from", DemoContent.conversation(to), chat.state.value.turns)
        }
    }

    @Test
    fun `every turn is one the chat can draw`() {
        for (id in listOf("demo-nas", "demo-disk", "demo-release", "demo-update", "demo-trip")) {
            for (turn in DemoContent.conversation(id)!!) {
                assertTrue("$id: a prompt", turn.prompt.isNotBlank())
                assertEquals("$id: tool ids are unique in a turn", turn.tools.size, turn.tools.map { it.id }.toSet().size)
                for (mark in turn.timeline) {
                    val names =
                        (mark.toolId != null && turn.tools.any { it.id == mark.toolId }) || (mark.steer?.let { it <= turn.steers.size } == true)
                    // a mark with neither only closes the text, wherever Hermes asked for something in the reply
                    val closes = mark.toolId == null && mark.steer == null
                    assertTrue("$id: a mark names one of the turn's tools or steers, or closes the text", names || closes)
                    assertTrue("$id: a mark sits inside the reply", mark.at in 0..turn.reply.length)
                }
                if (turn.status != TypedChatTurn.Status.Sending) {
                    assertTrue("$id: nothing waits on a finished turn", turn.approval == null && turn.question == null && turn.secret == null && !turn.tools.any { it.running })
                }
            }
        }
    }

    @Test
    fun `the reads the chat makes when it opens are answered`() = runTest {
        val port = DemoChatPort(ask)
        assertEquals(DemoContent.usage, port.contextUsage())
        val usage = port.contextUsage()!!
        assertEquals(86, usage.percent)
        assertTrue("enough for the context banner", usage.percent!! >= 85)
        assertEquals(DemoContent.MODEL, port.defaultModel())
        assertEquals(DemoContent.EFFORT, port.reasoningEffort())
        assertEquals(true, port.showReasoning())
        assertEquals(DemoContent.SESSION, port.mediaSessionId())
        val goal = goalFromText(port.goalStatus()!!, null)
        assertTrue("a goal the banner can show", goal is GoalRead.Found)
        assertEquals(KargaGoalStatus.Active, (goal as GoalRead.Found).goal.status)
        assertEquals("nothing was asked for", 0, asked)
        assertEquals("data is there, so the chat reads it as online", ConnectionNote.Online, port.connection().first())
    }

    // ── the data interface: writes ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `every write of the data interface raises the sheet once and answers that nothing happened`() = runTest {
        val port = DemoChatPort(ask)
        val chat = ChatSummary("demo-nas", "Nightly NAS backup", 0.0)
        assertEquals(false, port.answer("demo-approval", TurnApprovalAnswer.Once))
        assertEquals(false, port.answerQuestion("demo-question", "0.1.1"))
        assertEquals(false, port.answerSecret("demo-secret", "hunter2"))
        assertEquals(false, port.interrupt())
        assertEquals(SteerResult.NotRunning, port.steer("while it runs"))
        assertEquals(ChatRenameResult.Unavailable, port.renameChat("demo-nas", "Renamed", "key"))
        assertEquals(ChatPinResult.Unavailable, port.setPinned(chat, true, "key"))
        assertEquals(ChatExportResult.Unavailable, port.exportChat(chat))
        assertEquals(ChatBranchResult.Unsupported, port.branchChat("demo-nas", "key"))
        assertEquals(ChatDeleteResult.Rejected, port.deleteChat("demo-nas", "key"))
        assertNull(port.setApprovalMode("manual"))
        assertEquals(AttachOutcome.Refused, port.attach("notes.txt", "text/plain", byteArrayOf(1)))
        assertNull(port.switchModel("other", "provider", "high"))
        assertNull(port.setDefaultModel("other", "provider"))
        assertEquals(SettingResult.Refused, port.setReasoningEffort("low"))
        assertEquals(SettingResult.Refused, port.setShowReasoning(false))
        assertEquals(ContextCompression.Failed(null), port.compressContext())
        assertNull(port.runCommand("/goal pause"))
        assertEquals(false, port.setAutomationPaused("job", true))
        assertEquals(ScheduleVerdict.Unavailable, port.parseSchedule("daily at 9"))
        assertNull(port.createAutomation("job", "daily at 9", "prompt"))
        assertNull(port.setToolsetEnabled("web", true))
        assertEquals("one sheet per write", 22, asked)
        port.forgetSession()
        assertEquals("forgetting is a change too", 23, asked)
    }

    @Test
    fun `a send raises the sheet and streams nothing`() = runTest {
        val updates = DemoChatPort(ask).send("hello").toList()
        assertTrue(updates.isEmpty())
        assertEquals(1, asked)
    }

    // ── the controller: the screen's changes ───────────────────────────────────────────────────────────────────

    private fun controller() = DemoChatController(DemoChatPort(ask), scope, ask)

    @Test
    fun `the history loads and a conversation opens`() = runTest {
        val chat = controller()
        chat.loadHistory()
        assertEquals(DemoContent.conversation(DemoContent.FIRST), chat.state.value.turns)
        chat.openChat("demo-disk")
        assertEquals(DemoContent.conversation("demo-disk"), chat.state.value.turns)
        assertEquals("opening is looking, not changing", 0, asked)
    }

    @Test
    fun `a send adds nothing, raises the sheet, and keeps what was typed`() = runTest {
        val chat = controller()
        chat.loadHistory()
        val before = chat.state.value.turns
        chat.edit("hello")
        chat.send()
        assertEquals(1, asked)
        assertEquals(before, chat.state.value.turns)
        assertEquals("the typed text stays in the composer", "hello", chat.state.value.draft)
        assertEquals(false, chat.submit("/goal pause", "/goal pause"))
        assertEquals(2, asked)
    }

    @Test
    fun `every other change raises the sheet and leaves the conversation as it is`() = runTest {
        val chat = controller()
        chat.loadHistory()
        chat.edit("a draft")
        val before = chat.state.value
        chat.stop()
        chat.retry()
        chat.newChat()
        chat.addAttachment("notes.txt", "1 KB", KargaAttachKind.File, "text/plain", byteArrayOf(1))
        chat.answerApproval(TurnApprovalAnswer.Session)
        chat.answerQuestion("0.1.1")
        assertEquals(false, chat.answerSecret("hunter2"))
        chat.renameChat("demo-nas", "Renamed", "key")
        chat.setPinned(ChatSummary("demo-nas", "Nightly NAS backup", 0.0), true, "key")
        chat.exportChat(ChatSummary("demo-nas", "Nightly NAS backup", 0.0))
        chat.branchChat("demo-nas", "key")
        chat.deleteChat("demo-nas")
        chat.setApprovalMode("manual")
        chat.switchModel("other", "provider")
        chat.setDefaultModel("other", "provider")
        chat.setReasoningEffort("low")
        chat.setShowReasoning(false)
        chat.compressContext()
        chat.runCommand("/goal pause")
        chat.setAutomationPaused("job", true)
        chat.parseSchedule("daily at 9")
        chat.createAutomation("job", "daily at 9", "prompt")
        chat.setToolsetEnabled("web", true)
        assertEquals(23, asked)
        assertEquals("the conversation, the draft and the staged files are as they were", before, chat.state.value)
        chat.edit("more")
        chat.useOriginal()
        assertEquals("typing and looking are not changes the sheet is for", 23, asked)
    }

    @Test
    fun `stop on a chat that waits on an approval keeps the card`() = runTest {
        val chat = controller()
        chat.openChat("demo-disk")
        chat.stop()
        assertEquals(1, asked)
        val last = chat.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Sending, last.status)
        assertNotNull("the approval is still waiting", last.approval)
    }

    // ── the whole demo ─────────────────────────────────────────────────────────────────────────────────────────

    private class SilentCapture : VoiceCapture {
        override val frames: Flow<VoiceCapture.Frame> = emptyFlow()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private class SilentEngine : SttEngine {
        override fun start(): SttSession = object : SttSession {
            override val results: Flow<SttResult> = emptyFlow()
            override fun feed(pcm: ByteArray) = Unit
            override fun stop() = Unit
            override fun cancel() = Unit
        }
    }

    private fun voice() = SttController(SilentCapture(), SilentEngine(), scope, { true })

    @Test
    fun `the demo's http client refuses every call before it leaves the phone`() {
        val call = DemoChat.offlineClient().newCall(Request.Builder().url("http://127.0.0.1:9/").build())
        try {
            call.execute()
            fail("the call should have been refused")
        } catch (refused: IOException) {
            assertEquals(KargaDemoCopy.OFFLINE, refused.message)
        }
    }

    @Test
    fun `the demo keeps no server, no speech and no connection of its own`() = runTest {
        val demo = DemoChat(scope, voice(), temp.root)
        assertTrue("the controller is the demo's", demo.live.chat is DemoChatController)
        assertEquals(ConnectionNote.Online, demo.live.chat.connection().first())
        assertEquals("speech is not set up, so nothing is probed", false, SttSettings().isEnabled)
        assertEquals(ContextUsage(model = DemoContent.MODEL, used = 171_500L, max = 200_000L, percent = 86, compressions = 2), demo.live.chat.contextUsage())
    }

    @Test
    fun `the file relay names the two files, fetches nothing, and writes nothing`() = runTest {
        val demo = DemoChat(scope, voice(), temp.root)
        demo.media.onVisible(DemoContent.SESSION, DemoContent.REPORT_PDF)
        val report = demo.media.entry(DemoContent.SESSION, DemoContent.REPORT_PDF)
        assertTrue("named on sight", report is MediaEntry.Ready)
        assertEquals("backup-report.pdf", (report as MediaEntry.Ready).claim.name)
        demo.media.onVisible(DemoContent.SESSION, DemoContent.DEMO_APK)
        assertTrue(demo.media.entry(DemoContent.SESSION, DemoContent.DEMO_APK) is MediaEntry.Ready)
        assertEquals("looking is free", false, demo.sheet.value)

        demo.media.onLoad(DemoContent.SESSION, DemoContent.REPORT_PDF)
        assertEquals("a tap raises the sheet", true, demo.sheet.value)
        val after = demo.media.entry(DemoContent.SESSION, DemoContent.REPORT_PDF)
        assertEquals(KargaDemoCopy.NOT_AVAILABLE, (after as MediaEntry.Unavailable).reason)

        demo.media.onVisible(DemoContent.SESSION, "/home/user/unknown.bin")
        assertTrue(demo.media.entry(DemoContent.SESSION, "/home/user/unknown.bin") is MediaEntry.Failed)
        assertFalse("nothing was cached", File(temp.root, "demo-media").exists())
    }

    @Test
    fun `the sheet is raised and dismissed`() {
        val demo = DemoChat(scope, voice(), temp.root)
        assertEquals(false, demo.sheet.value)
        demo.ask()
        assertEquals(true, demo.sheet.value)
        demo.dismissSheet()
        assertEquals(false, demo.sheet.value)
    }
}
