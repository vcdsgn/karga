package com.karga.android.ui.karga.demo

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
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
import com.karga.android.ui.karga.chat.KARGA_PICTURE_TAG
import com.karga.android.ui.karga.chat.KARGA_VIEWER_TAG
import com.karga.android.ui.karga.chat.KargaChatRoute
import com.karga.android.ui.karga.chat.KargaPictureCopy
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
import androidx.compose.ui.unit.dp
import java.io.File
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import com.karga.android.debug.KargaChatRoutePreview

/**
 * K58, on screen: "Try the demo" only where it is offered; the call-to-action sheet's copy and its two ways out; and the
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
        // a suite that shows pictures warms the platform's decoder first (PictureFixtures.warmPlatformDecoder)
        com.karga.android.ui.karga.chat.PictureFixtures.warmPlatformDecoder()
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
        // the conversation is taller than a screen (it sends pictures now): its first exchange is scrolled to
        compose.waitUntil(10_000) { compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Why did last night's NAS backup fail?"))
        compose.onNodeWithText("Why did last night's NAS backup fail?").assertIsDisplayed()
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
            KargaChatRoutePreview(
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
        compose.onNodeWithText("Try the demo").assertDoesNotExist()
    }

    @Test
    fun `try demo, where it is offered, sits at the right end of the top bar`() {
        var taps = 0
        compose.setContent { KargaWelcomeScreen(onScanCode = {}, onPasteLink = {}, onTryDemo = { taps++ }) }
        val label = compose.onNodeWithText("Try the demo").assertIsDisplayed()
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
        compose.onNodeWithText("Compressed").assertDoesNotExist()
        // the tool row above the card merges its own "Run" with the command; the card's is the last one
        compose.onAllNodesWithText("Run").onLast().performClick()
        compose.onNodeWithText("Start using Karga").assertIsDisplayed()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
        compose.onNodeWithText("Approval needed").assertIsDisplayed()
        assertFalse("the card is still waiting", demo.sheet.value)
    }

    // ── pictures from the agent (Flow 36) ─────────────────────────────────────────────────────────────────────

    /** The reply's pictures as drawn: the decoded ones take a tap. */
    private fun shownPictures(): SemanticsNodeInteractionCollection = compose.onAllNodes(hasTestTag(KARGA_PICTURE_TAG) and hasClickAction())

    private fun openDriveHealthReply() {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Can you check the drive health too?"))
        // the chart arrives; the bay says it could not, and offers Retry
        compose.waitUntil(15_000) { shownPictures().fetchSemanticsNodes().size == 1 && compose.onAllNodesWithText(KargaPictureCopy.FAILED).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `the demo keeps nothing - what its last run cached is gone when it starts again`() {
        val left = File(temp.root, "demo-media/last-run").apply {
            parentFile!!.mkdirs()
            writeText("last run")
        }
        assertTrue(left.exists())
        DemoChat(scope, voice(), temp.root)
        assertFalse("every launch starts again", left.exists())
    }

    // a picture is decoded by the platform's own decoder, which Robolectric runs in its native graphics mode alone
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun `a reply in the demo sends two pictures - the chart shows, the bay fails once and Retry loads it`() {
        showChat()
        waitUntilChatIsUp()
        openDriveHealthReply()
        // F36.02: the chart fills the column at its own ratio, 380 x 220
        val chart = shownPictures().onFirst()
        chart.assertWidthIsEqualTo(380.dp).assertHeightIsEqualTo(220.dp)
        compose.onNodeWithText(KargaPictureCopy.RETRY).performClick()
        // the second fetch brings the whole file, and the block goes from the caption through loading to the picture
        compose.waitUntil(15_000) { shownPictures().fetchSemanticsNodes().size == 2 }
        compose.onAllNodesWithText(KargaPictureCopy.FAILED).assertCountEquals(0)
        // F36.06: the bay is tall, 120 x 192 on the left, 14 dp under the chart
        val blocks = shownPictures().fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
        assertEquals("both pictures are drawn", 2, blocks.size)
        assertEquals(14f, with(compose.density) { (blocks[1].boundsInRoot.top - blocks[0].boundsInRoot.bottom).toDp() }.value, 0.5f)
        blocks[0].let { assertEquals(380f, with(compose.density) { it.size.width.toDp() }.value, 0.5f) }
        blocks[1].let {
            assertEquals(120f, with(compose.density) { it.size.width.toDp() }.value, 0.5f)
            assertEquals(192f, with(compose.density) { it.size.height.toDp() }.value, 0.5f)
        }
        assertFalse("looking is free", demo.sheet.value)
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun `a tap on a demo picture opens the viewer over the chat, and Back returns to the chat`() {
        showChat()
        waitUntilChatIsUp()
        openDriveHealthReply()
        compose.onNodeWithText(KargaPictureCopy.RETRY).performClick()
        compose.waitUntil(15_000) { shownPictures().fetchSemanticsNodes().size == 2 }
        shownPictures().onFirst().performClick()
        compose.onNodeWithTag(KARGA_VIEWER_TAG).assertIsDisplayed()
        compose.onNodeWithText("1 of 2").assertIsDisplayed()
        // the system's Back, on the dialog that has the focus
        val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
        compose.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag(KARGA_VIEWER_TAG).assertDoesNotExist()
        compose.waitForIdle()
        assertEquals("the chat's two pictures are where they were", 2, shownPictures().fetchSemanticsNodes().size)
        assertFalse("the sheet stays down", demo.sheet.value)
    }
}
