package com.karga.android.ui.karga.demo

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.karga.android.debug.FrameHostActivity
import com.karga.android.stt.SttController
import com.karga.android.ui.karga.KargaWelcomeCopy
import com.karga.android.ui.karga.KargaWelcomeScreen
import com.karga.android.ui.karga.chat.KargaChatRoute
import com.karga.android.ui.onboarding.OnboardingFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * K58, on screen: "Try Demo" only where it is offered; the call-to-action sheet's copy and its two ways out; and the
 * chat over the ready-made conversation, which reads "Demo", opens the sheet on a send and from the menu's other
 * destinations, and ends from the drawer's last line. This runs in both builds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaDemoUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var demo: DemoChat
    private var quits = 0
    private var pairedWith: OnboardingFlow.Stage? = null

    @Before
    fun setUp() {
        demo = DemoChat(scope, voice(), temp.root)
        quits = 0
        pairedWith = null
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `every conversation opens from a waiting one`() {
        showChat()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Disk space on odin").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Approval needed").fetchSemanticsNodes().isNotEmpty() }
        // the disk conversation is waiting, which holds the real chat: nothing runs in the demo, so another opens over it
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Nightly NAS backup").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Why did last night's NAS backup fail?").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Approval needed").assertCountEquals(0)
        compose.onAllNodesWithText("Docker's build cache takes 41 GB. I'll prune everything older than 30 days.").assertCountEquals(0)
        // and the banners on screen are this conversation's
        compose.onNodeWithText("Goal · Get the nightly backup green again").assertExists()
        assertFalse("looking is free", demo.sheet.value)
    }

    private fun voice() = SttController(SilentCapture(), SilentEngine(), scope, hasMicrophonePermission = { false })

    private class SilentCapture : com.karga.android.audio.VoiceCapture {
        override val frames = kotlinx.coroutines.flow.emptyFlow<com.karga.android.audio.VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private class SilentEngine : com.karga.android.stt.SttEngine {
        override fun start(): com.karga.android.stt.SttSession = object : com.karga.android.stt.SttSession {
            override val results = kotlinx.coroutines.flow.emptyFlow<com.karga.android.stt.SttResult>()
            override fun feed(pcm: ByteArray) = Unit
            override fun stop() = Unit
            override fun cancel() = Unit
        }
    }

    private fun showChat() {
        compose.setContent {
            KargaChatRoute(
                karga = demo.live,
                dictationOn = true,
                serverHost = KargaDemoCopy.STATUS,
                media = demo.media,
                demo = demo,
                onQuitDemo = { quits++ },
                onPair = { pairedWith = it },
            )
        }
    }

    /** The first conversation is on screen (its last exchange is at the bottom, in view). */
    private fun waitUntilChatIsUp() {
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Dry both days. Saturday 21° and sunny, Sunday 18° with a light breeze from the west.").fetchSemanticsNodes().isNotEmpty() }
    }

    // ── the way in ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the welcome screen offers nothing more when the caller passes no way into the demo`() {
        compose.setContent { KargaWelcomeScreen(onScanCode = {}, onPasteLink = {}) }
        compose.onNodeWithText("Scan pairing code").assertIsDisplayed()
        compose.onNodeWithText("Try Demo").assertDoesNotExist()
    }

    @Test
    fun `try demo, where it is offered, sits at the right end of the top bar`() {
        var taps = 0
        compose.setContent { KargaWelcomeScreen(onScanCode = {}, onPasteLink = {}, onTryDemo = { taps++ }) }
        val label = compose.onNodeWithText("Try Demo").assertIsDisplayed()
        label.performClick()
        compose.runOnIdle { assertEquals(1, taps) }

        val labelBounds = label.getBoundsInRoot()
        val heroTop = compose.onNodeWithText("Your Hermes, in your pocket").getBoundsInRoot().top
        val rootRight = compose.onRoot().getBoundsInRoot().right
        // semantics bounds come in dp
        assertTrue("inside the 56 dp top bar", labelBounds.top.value >= 0f && labelBounds.bottom.value <= 56.5f)
        assertTrue("above the hero", labelBounds.bottom <= heroTop)
        assertTrue("flush with the bar's right end, 4 dp in", labelBounds.right.value >= rootRight.value - 4.5f && labelBounds.right.value <= rootRight.value + 0.5f)
    }

    // ── the sheet ────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the sheet shows its copy, offers the two ways to pair, and closes on back`() {
        var scans = 0
        var pastes = 0
        var dismissed = 0
        compose.setContent { KargaDemoSheet(onScan = { scans++ }, onPaste = { pastes++ }, onDismiss = { dismissed++ }) }
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.SUPPORT).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.SCAN).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.PASTE).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.HINT).assertIsDisplayed()
        compose.onNodeWithText(KargaWelcomeCopy.SCAN).performClick()
        compose.onNodeWithText(KargaWelcomeCopy.PASTE).performClick()
        compose.runOnIdle {
            assertEquals(1, scans)
            assertEquals(1, pastes)
        }
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, dismissed) }
    }

    // ── the chat ────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the chat shows the ready-made conversation, its banners and files, under the status Demo`() {
        showChat()
        waitUntilChatIsUp()
        compose.onNodeWithText("Demo").assertIsDisplayed()
        compose.onNodeWithText("Online").assertDoesNotExist()
        compose.onNodeWithText("Reconnecting\u2026").assertDoesNotExist()
        compose.onNodeWithContentDescription("Dictate").assertIsDisplayed()

        // F20.04 and F21: the goal and context banners, read when the chat opens
        compose.onNodeWithText("Goal · Get the nightly backup green again").assertIsDisplayed()
        compose.onNodeWithText("Context is 86% full.").assertIsDisplayed()

        // the start of the conversation: its first exchange, the tools, and the two files it sends back
        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("Why did last night's NAS backup fail?"))
        compose.onNodeWithText("Why did last night's NAS backup fail?").assertIsDisplayed()
        compose.onNodeWithText("Thought for 6s").assertExists()
        compose.onNodeWithText("systemctl status backup.service").assertExists()
        compose.onNodeWithText("backup-report.pdf", substring = true).assertExists()
        compose.onNodeWithText("MEDIA:", substring = true).assertDoesNotExist()
        compose.onAllNodesWithText("karga-demo-release-0a1b2c3d.apk").assertCountEquals(1)
        list.performScrollToNode(hasText("Can you check the drive health too?"))
        compose.onNodeWithText("smartctl.txt").assertExists()
        compose.onNodeWithText("💾 Self-improvement review: noted the UPS battery threshold for future checks.").assertExists()
    }

    @Test
    fun `a send opens the sheet, keeps the draft, and pairing from the sheet leaves the demo`() {
        showChat()
        waitUntilChatIsUp()
        compose.onNodeWithContentDescription("Ask anything").performTextInput("hello")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.runOnIdle { assertEquals(true, demo.sheet.value) }
        compose.onNodeWithContentDescription("Ask anything").assert(hasText("hello"))

        compose.onNodeWithText("Paste a pairing link").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals("real pairing, at the paste screen", OnboardingFlow.Stage.PASTE, pairedWith)
            assertEquals(false, demo.sheet.value)
        }
        compose.onNodeWithText("Start using Karga").assertDoesNotExist()

        compose.runOnIdle { demo.ask() }
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.onNodeWithText("Scan pairing code").performClick()
        compose.runOnIdle { assertEquals(OnboardingFlow.Stage.CAMERA, pairedWith) }
    }

    @Test
    fun `the mic, the attach buttons and the model title open the sheet`() {
        showChat()
        waitUntilChatIsUp()
        compose.onNodeWithContentDescription("Dictate").performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.runOnIdle { demo.dismissSheet() }
        compose.waitForIdle()
        compose.onNodeWithText("Start using Karga").assertDoesNotExist()

        compose.onNodeWithContentDescription("Attach").performClick()
        compose.waitForIdle()
        // the attach menu opens; each of its ways would reach a server
        compose.onNodeWithText("Camera").performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
    }

    @Test
    fun `the drawer lists the conversations, its other destinations open the sheet, and Quit demo quits`() {
        showChat()
        waitUntilChatIsUp()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Quit demo").assertIsDisplayed()
        compose.onNodeWithText("Nightly NAS backup").assertIsDisplayed()
        compose.onNodeWithText("Disk space on odin").assertIsDisplayed()
        compose.onNodeWithText("Online").assertDoesNotExist()

        compose.onNodeWithText("Automations").performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
        compose.onNodeWithText("Start using Karga").assertDoesNotExist()

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Quit demo").performClick()
        compose.runOnIdle { assertEquals(1, quits) }
    }

    @Test
    fun `a conversation opened from the drawer waits on its approval, and answering opens the sheet`() {
        showChat()
        waitUntilChatIsUp()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Disk space on odin").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("docker system prune --filter until=720h -f").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Approval needed").assertIsDisplayed()
        // Hermes ran its check, said what it found, then asked: the row, the sentence, the card, top to bottom
        val check = compose.onNodeWithText("df -h /var/lib/docker").getBoundsInRoot()
        val says = compose.onNodeWithText("Docker's build cache takes 41 GB. I'll prune everything older than 30 days.").getBoundsInRoot()
        val card = compose.onNodeWithText("Approval needed").getBoundsInRoot()
        assertTrue("the check ran first", check.bottom <= says.top)
        assertTrue("then what Hermes found, then the card", says.bottom <= card.top)
        // this conversation's own context: the first conversation's banners are not here
        compose.onNodeWithText("Context is 86% full.").assertDoesNotExist()
        compose.onNodeWithText("Goal · Get the nightly backup green again").assertDoesNotExist()
        compose.onNodeWithText("Compressed context").assertDoesNotExist()
        // the tool row above the card merges its own "Run" with the command; the card's is the last one
        compose.onAllNodesWithText("Run").onLast().performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
        compose.onNodeWithText("Approval needed").assertIsDisplayed()
        assertFalse("the card is still waiting", demo.sheet.value)
    }
}
