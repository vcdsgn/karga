package com.karga.android.ui.karga.chat

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.KargaVoiceScreenCopy
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.TypedChatPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * The dictation sheets' buttons work (BL-23) through the real route: the microphone question (F07.02), the microphone-off
 * notice (F09.03) and the review (F08.02, F08.05). The recorder is real, with a microphone the test lets Android hold
 * or not; Android's own permission dialog is stood in for at the launcher's registry, so its answer arrives as it does
 * on a phone. Every refusal leaves the composer usable, and a microphone allowed later is seen without a restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DictationSheetsRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** The microphone as the recorder sees it: whether Android holds the permission now, and how often a take began. */
    private class Mic : VoiceCapture {
        var allowed = false
        var starts = 0
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() {
            starts++
        }
        override fun stop() = Unit
    }

    /** Android's own permission dialog, as the composer's launcher reaches it: each request is kept, and the test answers it. */
    private class AndroidDialog : ActivityResultRegistry() {
        private val codes = mutableMapOf<String, Int>()
        val asked = mutableListOf<String>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            val permission = input as String
            asked += permission
            codes[permission] = requestCode
        }

        fun answers(permission: String, granted: Boolean): Boolean = dispatchResult(codes.getValue(permission), granted)

        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this@AndroidDialog
        }
    }

    /** The bots as the screens see them: the server's name is the test's to give. */
    private class Bots : KargaBotsPort by KargaBotsPort.None {
        override val ui = MutableStateFlow<KargaBotsUi?>(null)
    }

    private val mic = Mic()
    private val androidDialog = AndroidDialog()
    private lateinit var voice: SttController
    private lateinit var live: KargaLiveChat

    /** The chat route as the app shows it over a paired server: dictation on, so the mic is the composer's. */
    private fun show(bots: KargaBotsPort = KargaBotsPort.None, serverHost: String = "192.0.2.10", context: Context? = null) {
        voice = SttController(mic, StubEngine(), scope, hasMicrophonePermission = { mic.allowed })
        live = KargaLiveChat(scope, voice, { SttSettings() }, TypedChatPort { emptyFlow() }, settingsArrived = { awaitCancellation() })
        compose.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides androidDialog.owner,
                androidx.compose.ui.platform.LocalContext provides (context ?: compose.activity),
            ) {
                KargaChatRoutePreview(live, dictationOn = true, serverHost = serverHost, bots = bots)
            }
        }
        compose.waitForIdle()
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun questionShown() = shown(KargaVoiceScreenCopy.MIC_TITLE)
    private fun noticeShown() = shown(KargaTroubleCopy.MIC_TITLE)
    private fun reviewShown() = shown(KargaReviewCopy.TITLE)
    private fun back() = compose.activity.onBackPressedDispatcher.onBackPressed()

    private fun tapMic() {
        compose.onNodeWithContentDescription(KargaChatCopy.DICTATE).performClick()
        compose.waitForIdle()
    }

    /** The question, answered by Android with a no: the microphone-off notice is up. */
    private fun refuseByAndroid() {
        tapMic()
        assertTrue("the question (F07.02) is up", questionShown())
        compose.onNodeWithText("While using the app").performClick()
        compose.waitForIdle()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), androidDialog.asked)
        compose.runOnIdle { androidDialog.answers(Manifest.permission.RECORD_AUDIO, false) }
        compose.waitForIdle()
        assertTrue("the microphone-off notice (F09.03) is up", noticeShown())
    }

    /** A tap on the composer, then typing: the draft can be edited only where nothing covers the composer. */
    private fun type(text: String) {
        compose.onNodeWithContentDescription(KargaChatCopy.ASK).performClick().assertIsFocused().performTextInput(text)
        compose.waitForIdle()
    }

    private fun draft() = live.chat.state.value.draft

    /** The app left and come back to, as a return from Android's settings is. */
    private fun leaveAndReturn() {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
    }

    private val raw = "uh check the nightly backup also the photo sync job"
    private val refined = "Check the nightly backup. Also check the photo sync job."

    /** A refined dictated draft, as a settled take leaves it, with its chip over the composer. */
    private fun dictatedRefined() {
        compose.runOnIdle {
            live.chat.refiner = { refined }
            live.chat.acceptDictation(raw)
        }
        compose.waitForIdle()
        compose.onNodeWithText(KargaChatCopy.REFINED).assertIsDisplayed()
    }

    /** The review opened from the refined chip (F08.02). */
    private fun openReviewFromRefined() {
        dictatedRefined()
        compose.onNodeWithText(KargaChatCopy.REFINED).performClick()
        compose.waitForIdle()
        assertTrue(reviewShown())
    }

    /** The review opened from the original chip (F08.05). */
    private fun openReviewFromOriginal() {
        dictatedRefined()
        compose.runOnIdle { live.chat.useOriginal() }
        compose.waitForIdle()
        compose.onNodeWithText(KargaChatCopy.ORIGINAL).performClick()
        compose.waitForIdle()
        assertTrue(reviewShown())
    }

    // ── the microphone question (F07.02) ────────────────────────────────────────────────────────────────────

    @Test
    fun `While using the app asks Android, and its no is the microphone-off notice, not the question`() {
        show()
        refuseByAndroid()
        assertFalse("the question is gone", questionShown())
        assertEquals("nothing records", 0, mic.starts)
        assertTrue(voice.state.value is SttController.VoiceState.Failed)
        // the notice is the sheet, so the composer is free behind it once it is closed
        compose.onNodeWithText(KargaTroubleCopy.NOT_NOW).performClick()
        compose.waitForIdle()
        assertFalse(noticeShown())
        type("still typing")
        compose.runOnIdle { assertEquals("still typing", draft()) }
    }

    @Test
    fun `Don't allow puts the question away with no notice, and the draft can be typed`() {
        show()
        tapMic()
        assertTrue(questionShown())
        compose.onNodeWithText("Don't allow").performClick()
        compose.waitForIdle()
        assertFalse("the question is gone", questionShown())
        assertFalse("no notice came", noticeShown())
        assertEquals(SttController.VoiceState.Idle, voice.state.value)
        assertEquals(0, mic.starts)
        assertEquals("Android was not asked", emptyList<String>(), androidDialog.asked)
        type("still typing")
        compose.runOnIdle { assertEquals("still typing", draft()) }
        // the next tap asks again
        tapMic()
        assertTrue(questionShown())
    }

    @Test
    fun `Back on the question puts it away the same way`() {
        show()
        tapMic()
        assertTrue(questionShown())
        back()
        compose.waitForIdle()
        assertFalse("the question is gone", questionShown())
        assertFalse("no notice came", noticeShown())
        assertEquals(SttController.VoiceState.Idle, voice.state.value)
        type("after back")
        compose.runOnIdle { assertEquals("after back", draft()) }
    }

    @Test
    fun `with the microphone held, a yes from Android starts the take`() {
        show()
        tapMic()
        compose.onNodeWithText("While using the app").performClick()
        compose.waitForIdle()
        compose.runOnIdle { androidDialog.answers(Manifest.permission.RECORD_AUDIO, true) }
        compose.waitForIdle()
        assertTrue(voice.state.value is SttController.VoiceState.Recording)
        assertEquals(1, mic.starts)
    }

    // ── the microphone-off notice (F09.03) ─────────────────────────────────────────────────────────────────

    @Test
    fun `Open settings opens the app's page in Android's settings, and the notice stays under it`() {
        show()
        refuseByAndroid()
        compose.onNodeWithText(KargaTroubleCopy.OPEN_SETTINGS).performClick()
        compose.waitForIdle()
        val opened = shadowOf(compose.activity).nextStartedActivity
        assertNotNull("the settings were opened", opened)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals("package", opened.data?.scheme)
        assertEquals(compose.activity.packageName, opened.data?.schemeSpecificPart)
        assertTrue("the notice stays under it", noticeShown())
        assertEquals("nothing records by itself", 0, mic.starts)
    }

    @Test
    fun `a settings page that cannot be opened does nothing worse than nothing`() {
        val noSettings = object : ContextWrapper(compose.activity) {
            var attempts = 0
            override fun startActivity(intent: Intent) {
                attempts++
                throw ActivityNotFoundException("no settings page")
            }
        }
        show(context = noSettings)
        refuseByAndroid()
        compose.onNodeWithText(KargaTroubleCopy.OPEN_SETTINGS).performClick()
        compose.waitForIdle()
        assertEquals("it was tried", 1, noSettings.attempts)
        assertTrue("the notice stays, and nothing crashed", noticeShown())
    }

    @Test
    fun `back in the app with the microphone allowed, the notice closes and nothing records`() {
        show()
        refuseByAndroid()
        compose.runOnIdle { mic.allowed = true }
        leaveAndReturn()
        assertFalse("the notice closes", noticeShown())
        assertFalse("and no question came", questionShown())
        assertEquals(SttController.VoiceState.Idle, voice.state.value)
        assertEquals("the next tap on the mic records, not the return", 0, mic.starts)
        compose.onNodeWithContentDescription(KargaChatCopy.DICTATE).assertIsDisplayed()
    }

    @Test
    fun `back in the app without the microphone, the notice stays`() {
        show()
        refuseByAndroid()
        leaveAndReturn()
        assertTrue(noticeShown())
        assertEquals(0, mic.starts)
    }

    @Test
    fun `a microphone allowed meanwhile is seen on the next tap, in the same process`() {
        show()
        refuseByAndroid()
        compose.onNodeWithText(KargaTroubleCopy.NOT_NOW).performClick()
        compose.waitForIdle()
        compose.runOnIdle { mic.allowed = true }
        tapMic()
        compose.waitForIdle()
        assertFalse("no question: Android holds the permission", questionShown())
        assertTrue(voice.state.value is SttController.VoiceState.Recording)
        assertEquals(1, mic.starts)
    }

    // ── the review (F08.02, F08.05) ────────────────────────────────────────────────────────────────────────

    @Test
    fun `Keep refined closes the review and keeps the refined text`() {
        show()
        openReviewFromRefined()
        compose.onNodeWithText(KargaReviewCopy.KEEP_REFINED).performClick()
        compose.waitForIdle()
        assertFalse("the review closes", reviewShown())
        compose.runOnIdle {
            assertEquals(refined, draft())
            assertEquals(DictationCleanup.Refined, (live.chat.state.value.draftSource as PromptSource.Dictated).cleanup)
        }
        compose.onNodeWithText(KargaChatCopy.REFINED).assertIsDisplayed()
    }

    @Test
    fun `Keep original closes the review and keeps the original text`() {
        show()
        openReviewFromOriginal()
        compose.onNodeWithText(KargaReviewCopy.KEEP_ORIGINAL).performClick()
        compose.waitForIdle()
        assertFalse("the review closes", reviewShown())
        compose.runOnIdle { assertEquals(raw, draft()) }
        compose.onNodeWithText(KargaChatCopy.ORIGINAL).assertIsDisplayed()
    }

    @Test
    fun `Use original switches the draft and closes the review, and the chip says original`() {
        show()
        openReviewFromRefined()
        compose.onNodeWithText(KargaReviewCopy.USE_ORIGINAL).performClick()
        compose.waitForIdle()
        assertFalse("the review closes", reviewShown())
        compose.runOnIdle {
            assertEquals(raw, draft())
            assertEquals(DictationCleanup.Original, (live.chat.state.value.draftSource as PromptSource.Dictated).cleanup)
        }
        compose.onNodeWithText(KargaChatCopy.ORIGINAL).assertIsDisplayed()
    }

    @Test
    fun `Use refined switches the draft back and closes the review, and the chip says refined`() {
        show()
        openReviewFromOriginal()
        compose.onNodeWithText(KargaReviewCopy.USE_REFINED).performClick()
        compose.waitForIdle()
        assertFalse("the review closes", reviewShown())
        compose.runOnIdle {
            assertEquals(refined, draft())
            assertEquals(DictationCleanup.Refined, (live.chat.state.value.draftSource as PromptSource.Dictated).cleanup)
        }
        compose.onNodeWithText(KargaChatCopy.REFINED).assertIsDisplayed()
    }

    @Test
    fun `Back on the review closes it and leaves the text as it was`() {
        show()
        openReviewFromRefined()
        back()
        compose.waitForIdle()
        assertFalse(reviewShown())
        compose.runOnIdle { assertEquals(refined, draft()) }
    }

    @Test
    fun `Close on the review closes it and leaves the text as it was`() {
        show()
        openReviewFromRefined()
        compose.onNodeWithContentDescription(KargaReviewCopy.CLOSE).performClick()
        compose.waitForIdle()
        assertFalse(reviewShown())
        compose.runOnIdle { assertEquals(refined, draft()) }
    }

    @Test
    fun `a tap on the scrim closes the review and leaves the text as it was`() {
        show()
        openReviewFromRefined()
        // the top of the screen is under the scrim, above the sheet
        compose.onRoot().performTouchInput { click(Offset(width / 2f, 40f)) }
        compose.waitForIdle()
        assertFalse(reviewShown())
        compose.runOnIdle { assertEquals(refined, draft()) }
    }

    // ── the server's name ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the sheets name the server the bots name`() {
        val karga = listOf(KargaBotRow("karga", isDefault = true))
        val bots = Bots().apply { ui.value = KargaBotsUi(server = "studio", active = "karga", rail = karga, all = karga) }
        show(bots)
        tapMic()
        compose.onNodeWithText("Audio goes only to studio for transcription.").assertIsDisplayed()
        compose.onNodeWithText("Don't allow").performClick()
        compose.waitForIdle()
        assertFalse(questionShown())
        openReviewFromRefined()
        compose.onNodeWithText("Transcribed and refined on studio").assertIsDisplayed()
    }

    @Test
    fun `without bots the sheets name the paired address`() {
        show(serverHost = "192.0.2.10")
        tapMic()
        compose.onNodeWithText("Audio goes only to 192.0.2.10 for transcription.").assertIsDisplayed()
        compose.onNodeWithText("Don't allow").performClick()
        compose.waitForIdle()
        assertFalse(questionShown())
        openReviewFromRefined()
        compose.onNodeWithText("Transcribed and refined on 192.0.2.10").assertIsDisplayed()
    }
}
