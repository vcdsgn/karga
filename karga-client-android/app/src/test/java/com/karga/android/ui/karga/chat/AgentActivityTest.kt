package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TurnReasoning
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.karga.kit.KARGA_CLOSE
import com.karga.android.ui.chat.TypedChatTurn
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/** Flow 10, see what the agent is doing: F10.01 working through F10.06 branched. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class AgentActivityTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val question = "Why did the nightly backup fail?"
    private val answer = "The disk is 98% full, so the nightly job stopped.\n\nFree space by pruning the oldest snapshots first."
    private val reasoning = TurnReasoning(
        label = "Thought for 6s",
        detail = "The job log ends with \"No space left on device\". Check disk usage first, then list old snapshots before proposing deletion.",
    )
    private val readLog = ToolCall(
        kind = ToolCall.Kind.File,
        title = "Read log",
        target = "/var/log/backup/nightly.log",
        running = false,
        detail = ToolDetail(
            heading = "Read log",
            subtitle = "file · 0.1 s",
            inputLanguage = "path",
            input = "/var/log/backup/nightly.log",
            output = "No space left on device",
        ),
    )
    private val df = ToolCall(
        kind = ToolCall.Kind.Terminal,
        title = "Ran command",
        target = "df -h /var/backups",
        running = false,
        detail = ToolDetail(
            heading = "Ran command",
            subtitle = "terminal · 1.4 s · exit 0",
            inputLanguage = "bash",
            input = "df -h /var/backups",
            output = "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%",
        ),
    )

    /** F10.07: the redacted values are the displayed text, so the copy can only ever be this. */
    private val redactedDetail = ToolDetail(
        heading = "Checked backup status",
        subtitle = "request · completed",
        inputLanguage = "request",
        input = "GET /backup/status\nAuthorization: [redacted]",
        output = "Status: available\nAccount: [redacted]",
    )

    private class Taps {
        val opened = mutableListOf<ToolCall>()
        val copied = mutableListOf<String>()
        val toolCopied = mutableListOf<String>()
        /** Each action with the turn it stood under. */
        val actions = mutableListOf<Pair<TypedChatTurn, KargaMessageAction>>()
        val mores = mutableListOf<TypedChatTurn>()
        var sheetClosed = 0
        var toolClosed = 0
        var expired = 0
    }

    private fun screen(
        state: TypedChatState,
        taps: Taps = Taps(),
        toolDetail: ToolDetail? = null,
        messageSheetFor: TypedChatTurn? = null,
        toast: String? = null,
        canBranch: Boolean = false,
    ) {
        compose.setContent {
            KargaChatScreenPreview(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga",
                dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                onDictate = {},
                toolDetail = toolDetail,
                onToolOpen = { taps.opened.add(it) },
                onToolDetailClose = { taps.toolClosed++ },
                messageSheetFor = messageSheetFor,
                onMessageMore = { taps.mores.add(it) },
                onMessageAction = { action, turn -> taps.actions.add(turn to action) },
                onMessageSheetClose = { taps.sheetClosed++ },
                onCopyText = { taps.copied.add(it) },
                offersBranch = { canBranch && it.replyRow != null },
                onCopyToolText = { taps.toolCopied.add(it); true },
                toast = toast,
                onToastExpired = { taps.expired++ },
            )
        }
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun countText(text: String): Int {
        compose.waitForIdle()
        return compose.onAllNodesWithText(text).fetchSemanticsNodes().size
    }

    @Test
    fun `F10 01 working shows the streaming reasoning, a done and a running tool, and the busy composer`() {
        val turn = TypedChatTurn(
            question,
            status = TypedChatTurn.Status.Sending,
            reasoning = TurnReasoning("Thinking"),
            tools = listOf(readLog, df.copy(title = "Running command", running = true, detail = null)),
        )
        screen(TypedChatState(turns = listOf(turn)))
        compose.onNodeWithText(question).assertIsDisplayed()
        compose.onNodeWithText("Thinking").assertIsDisplayed()
        compose.onNodeWithText("Read log").assertIsDisplayed()
        compose.onNodeWithText("Running command").assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        save("F10.01-working")
    }

    @Test
    fun `F10 02 a reasoning row opens on tap, shows its detail, and closes again`() {
        val turn = TypedChatTurn(question, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df))
        screen(TypedChatState(turns = listOf(turn)))
        assertEquals(0, countText(reasoning.detail.take(20)))
        compose.onNodeWithText("Thought for 6s").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(KargaAgentCopy.THINKING).assertIsDisplayed()
        compose.onNodeWithText(reasoning.detail).assertIsDisplayed()
        save("F10.02-reasoning-open")
        compose.onNodeWithText(KargaAgentCopy.THINKING).performClick()
        compose.waitForIdle()
        assertEquals(0, countText(reasoning.detail))
        compose.onNodeWithText("Thought for 6s").assertIsDisplayed()
    }

    @Test
    fun `a tool row with a detail opens its sheet, and one without does not`() {
        val taps = Taps()
        val turn = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, tools = listOf(df, readLog.copy(detail = null)))
        screen(TypedChatState(turns = listOf(turn)), taps)
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.onNodeWithText("/var/log/backup/nightly.log").performClick()
        compose.waitForIdle()
        assertEquals(listOf(df), taps.opened)
    }

    @Test
    fun `F10 03 tool detail shows the input and output, and each copy reaches the caller`() {
        val taps = Taps()
        val turn = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df))
        screen(TypedChatState(turns = listOf(turn)), taps, toolDetail = df.detail)
        compose.onNodeWithText("terminal · 1.4 s · exit 0").assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.INPUT).assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.OUTPUT).assertIsDisplayed()
        compose.onNodeWithText("/dev/sdb1", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy bash").performClick()
        compose.onNodeWithContentDescription("Copy output").performClick()
        compose.onNodeWithContentDescription(KARGA_CLOSE).assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(listOf("df -h /var/backups", "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%"), taps.toolCopied)
        assertTrue(taps.copied.isEmpty())
        save("F10.03-tool-detail")
    }

    @Test
    fun `F10 04 message actions list every action and report the tap`() {
        val taps = Taps()
        val turn = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, replyRow = 7, reasoning = reasoning, tools = listOf(readLog, df))
        screen(TypedChatState(turns = listOf(turn)), taps, messageSheetFor = turn, canBranch = true)
        compose.onNodeWithText(KargaAgentCopy.MESSAGE_TITLE).assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.COPY).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.RETRY).assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.BRANCH_FROM_HERE).assertIsDisplayed()
        assertEquals(0, countText("Undo to here"))
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).assertIsDisplayed()
        save("F10.04-message-actions")
        compose.onNodeWithText(KargaAgentCopy.COPY).performClick()
        compose.onNodeWithText(KargaChatCopy.RETRY).performClick()
        compose.onNodeWithText(KargaAgentCopy.BRANCH_FROM_HERE).performClick()
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).performClick()
        compose.waitForIdle()
        assertEquals(
            listOf(KargaMessageAction.Copy, KargaMessageAction.Retry, KargaMessageAction.BranchFromHere, KargaMessageAction.SelectText).map { turn to it },
            taps.actions,
        )
    }

    @Test
    fun `BL-21 the message sheet of a reply without a row to branch at has no Branch row, and its rows act on that reply`() {
        val taps = Taps()
        val older = TypedChatTurn("older question", reply = "older answer", status = TypedChatTurn.Status.Complete)
        val newer = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, replyRow = 7)
        screen(TypedChatState(turns = listOf(older, newer)), taps, messageSheetFor = older, canBranch = true)
        compose.onNodeWithText(KargaAgentCopy.MESSAGE_TITLE).assertIsDisplayed()
        assertEquals(0, countText(KargaAgentCopy.BRANCH_FROM_HERE))
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.RETRY).assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.COPY).performClick()
        compose.waitForIdle()
        assertEquals(listOf(older to KargaMessageAction.Copy), taps.actions)
    }

    @Test
    fun `BL-21 the message sheet of a reply still being sent has no Retry and no Branch, and its words can be taken`() {
        // nothing to retry while the turn is going, and no row to branch at before its end
        val taps = Taps()
        val sending = TypedChatTurn(question, reply = "Half an", status = TypedChatTurn.Status.Sending)
        screen(TypedChatState(turns = listOf(sending)), taps, messageSheetFor = sending, canBranch = true)
        compose.onNodeWithText(KargaAgentCopy.COPY).assertIsDisplayed()
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).assertIsDisplayed()
        assertEquals(0, countText(KargaAgentCopy.BRANCH_FROM_HERE))
        assertEquals(0, countText(KargaChatCopy.RETRY))
        compose.onNodeWithText(KargaAgentCopy.SELECT_TEXT).performClick()
        compose.waitForIdle()
        assertEquals(listOf(sending to KargaMessageAction.SelectText), taps.actions)
    }

    @Test
    fun `BL-21 the icons under a reply report that reply, old or new, and Branch stands only where the reply has a row`() {
        val taps = Taps()
        val older = TypedChatTurn("older question", reply = "older answer", status = TypedChatTurn.Status.Complete)
        val newer = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, replyRow = 7)
        val state = TypedChatState(turns = listOf(older, newer))
        screen(state, taps, canBranch = true)
        // the older reply's icons are the higher on screen; the list is drawn newest at the bottom
        fun icon(label: String, older: Boolean): SemanticsNodeInteraction {
            val all = compose.onAllNodesWithContentDescription(label)
            val nodes = all.fetchSemanticsNodes()
            val fromTop = nodes.indices.sortedBy { nodes[it].boundsInRoot.top }
            return all[if (older) fromTop.first() else fromTop.last()]
        }
        icon(KargaChatCopy.MORE, older = true).performClick()
        icon(KargaChatCopy.MORE, older = false).performClick()
        icon(KargaChatCopy.COPY, older = true).performClick()
        icon(KargaChatCopy.RETRY, older = false).performClick()
        compose.waitForIdle()
        assertEquals(listOf(older, newer), taps.mores)
        assertEquals("Copy copies the reply it stands under", listOf("older answer"), taps.copied)
        assertEquals(listOf(newer to KargaMessageAction.Retry), taps.actions)
        assertEquals("one Branch icon: under the reply that has a row", 1, compose.onAllNodesWithContentDescription(KargaChatCopy.BRANCH).fetchSemanticsNodes().size)
        compose.onAllNodesWithContentDescription(KargaChatCopy.BRANCH)[0].performClick()
        compose.waitForIdle()
        assertEquals(newer to KargaMessageAction.BranchFromHere, taps.actions.last())
    }

    @Test
    fun `BL-21 on a wire that does not branch at rows there is no Branch icon, rows or no rows`() {
        val older = TypedChatTurn("older question", reply = "older answer", status = TypedChatTurn.Status.Complete)
        val newer = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, replyRow = 7)
        screen(TypedChatState(turns = listOf(older, newer)), canBranch = false)
        assertEquals(0, compose.onAllNodesWithContentDescription(KargaChatCopy.BRANCH).fetchSemanticsNodes().size)
        assertEquals("the other icons stay", 2, compose.onAllNodesWithContentDescription(KargaChatCopy.MORE).fetchSemanticsNodes().size)
    }

    @Test
    fun `F10 05 copying a reply reports the text and shows the copied toast`() {
        val taps = Taps()
        val turn = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df))
        screen(TypedChatState(turns = listOf(turn)), taps, toast = KargaAgentCopy.COPIED)
        compose.onNodeWithText(KargaAgentCopy.COPIED).assertIsDisplayed()
        compose.onNodeWithContentDescription(KargaChatCopy.COPY).performClick()
        compose.waitForIdle()
        assertEquals(listOf(answer), taps.copied)
        save("F10.05-copied")
    }

    @Test
    fun `F10 06 branching confirms in a toast`() {
        val turn = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df))
        screen(TypedChatState(turns = listOf(turn)), toast = KargaAgentCopy.BRANCHED)
        compose.onNodeWithText(KargaAgentCopy.BRANCHED).assertIsDisplayed()
        save("F10.06-branched")
    }

    @Test
    fun `F10 07 copying redacted tool output copies only the text on screen, and the sheet stays open`() {
        val taps = Taps()
        val turn = TypedChatTurn(question, reply = answer, status = TypedChatTurn.Status.Complete, reasoning = reasoning, tools = listOf(readLog, df))
        val redacted = redactedDetail
        screen(TypedChatState(turns = listOf(turn)), taps, toolDetail = redacted)
        val shownOutput = redacted.output!!
        compose.onNodeWithText("Authorization: [redacted]", substring = true).assertIsDisplayed()
        compose.onNodeWithText(shownOutput).assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy request").performClick()
        compose.onNodeWithContentDescription("Copy output").performClick()
        compose.waitForIdle()
        // the clipboard receives the displayed block text: [redacted] as drawn, no reveal and no original
        assertEquals(listOf(redacted.input, shownOutput), taps.toolCopied)
        // the sheet stays open, and no Karga toast appears over it
        compose.onNodeWithText(redacted.heading).assertIsDisplayed()
        assertEquals(0, countText(KargaAgentCopy.COPIED))
        save("F10.07-redacted-tool-detail")
    }

    @Test
    fun `a running tool call has no tap action and never opens its sheet`() {
        val taps = Taps()
        val running = df.copy(running = true)
        val turn = TypedChatTurn(question, status = TypedChatTurn.Status.Sending, tools = listOf(running))
        screen(TypedChatState(turns = listOf(turn)), taps)
        assertFalse(running.opensDetail)
        compose.onNodeWithText("df -h /var/backups").performClick()
        compose.waitForIdle()
        assertTrue(taps.opened.isEmpty())
    }

    @Test
    fun `the toast clears itself after four seconds`() {
        val taps = Taps()
        compose.mainClock.autoAdvance = false
        screen(TypedChatState(), taps, toast = KargaAgentCopy.COPIED)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(3_900)
        compose.waitForIdle()
        assertEquals(0, taps.expired)
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        assertEquals(1, taps.expired)
        assertTrue(countText(KargaAgentCopy.COPIED) == 1)
    }
}
