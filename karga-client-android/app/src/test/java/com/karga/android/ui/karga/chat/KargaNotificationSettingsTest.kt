package com.karga.android.ui.karga.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.DeliveryMode
import com.karga.android.net.FirebaseClientSettings
import com.karga.android.net.InstantStatus
import com.karga.android.net.NotificationsHttp
import com.karga.android.net.ServerNotificationMode
import com.karga.android.net.ServerNotifications
import com.karga.android.theme.KargaTokenColors
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** K44: the Notifications row, its sheets, the test flow and the guide, in the words of F30. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaNotificationSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val c = KargaNotificationsCopy

    @After
    fun reset() {
        KargaTokenColors.select(light = false)
    }

    private val settings = FirebaseClientSettings(
        applicationId = "1:1234567890:android:abc123",
        projectId = "karga-1234",
        apiKey = "AIza-test-key",
        senderId = "1234567890",
    )

    private fun instant(status: InstantStatus, registered: Boolean = true) =
        ServerNotifications(
            ServerNotificationMode.INSTANT,
            15,
            ServerNotifications.Instant(status, "karga-1234", registered, if (status == InstantStatus.READY) settings else null),
        )

    private fun ready() = instant(InstantStatus.READY)

    /** What the host is shown, and what it called. Each test sets the content exactly once, then changes these. */
    private class Stage {
        var sheet by mutableStateOf<KargaNotificationSheet?>(null)
        var notifications by mutableStateOf<ServerNotifications?>(null)
        var attention by mutableStateOf<KargaNotificationAttention?>(null)
        val received = MutableStateFlow(0L)
        var guides = 0
        var registrations = 0
        var settingsOpened = 0
        var sendTest: suspend () -> NotificationsHttp.TestResult = { NotificationsHttp.TestResult.Accepted("karga-1234") }
    }

    private fun stage(timeoutMs: Long = 60_000L, setup: Stage.() -> Unit = {}): Stage {
        val s = Stage().apply(setup)
        compose.setContent {
            KargaNotificationsSheetHost(
                sheet = s.sheet,
                server = "studio",
                notifications = s.notifications,
                attention = s.attention,
                onSheet = { s.sheet = it },
                onSendTest = { s.sendTest() },
                onRegisterAgain = { s.registrations += 1 },
                onOpenAndroidSettings = { s.settingsOpened += 1 },
                onOpenGuide = { s.guides += 1 },
                testReceived = s.received,
                testTimeoutMs = timeoutMs,
            )
        }
        return s
    }

    // ---- what the row reports ----------------------------------------------------------------------------------

    @Test
    fun `the row shows each of the server's modes`() {
        assertEquals(KargaNotificationState.OFF, KargaNotificationState.of(ServerNotifications(ServerNotificationMode.OFF, 15), DeliveryMode.Off, true))
        assertEquals(
            KargaNotificationState.TIME_BASED,
            KargaNotificationState.of(ServerNotifications(ServerNotificationMode.TIME, 30), DeliveryMode.Periodic(30), true),
        )
        assertEquals(KargaNotificationState.INSTANT, KargaNotificationState.of(ready(), DeliveryMode.PushInstant, true))
    }

    @Test
    fun `a server that has not answered is not reported and never off`() {
        assertNull(KargaNotificationState.of(null, DeliveryMode.Off, true))
        assertNull(KargaNotificationState.of(null, DeliveryMode.Fallback(DeliveryMode.Reason.NO_FIREBASE), true))
        assertNull(KargaNotificationState.of(null, DeliveryMode.PushInstant, false))
    }

    @Test
    fun `a blocked phone reads blocked by android for an enabled mode and leaves off alone`() {
        assertEquals(
            KargaNotificationState.BLOCKED_BY_ANDROID,
            KargaNotificationState.of(ServerNotifications(ServerNotificationMode.TIME, 30), DeliveryMode.Periodic(30), false),
        )
        assertEquals(KargaNotificationState.BLOCKED_BY_ANDROID, KargaNotificationState.of(ready(), DeliveryMode.PushInstant, false))
        assertEquals(KargaNotificationState.OFF, KargaNotificationState.of(ServerNotifications(ServerNotificationMode.OFF, 15), DeliveryMode.Off, false))
    }

    @Test
    fun `each finding of an instant server names its sheet`() {
        assertEquals(KargaNotificationAttention.KEY_REJECTED, KargaNotificationState.attention(instant(InstantStatus.KEY_REJECTED), null))
        assertEquals(KargaNotificationAttention.MESSAGING, KargaNotificationState.attention(instant(InstantStatus.MESSAGING_DISABLED), null))
        assertEquals(
            KargaNotificationAttention.THIS_PHONE_UNREGISTERED,
            KargaNotificationState.attention(instant(InstantStatus.READY, registered = false), DeliveryMode.PushInstant),
        )
        assertEquals(
            KargaNotificationAttention.THIS_PHONE_CANNOT_RECEIVE,
            KargaNotificationState.attention(ready(), DeliveryMode.Fallback(DeliveryMode.Reason.NO_PLAY_SERVICES)),
        )
        for (status in listOf(InstantStatus.KEY_MISSING, InstantStatus.UNVERIFIED, InstantStatus.APP_NOT_REGISTERED)) {
            assertEquals(status.toString(), KargaNotificationAttention.SETUP, KargaNotificationState.attention(instant(status), null))
        }
        assertNull(KargaNotificationState.attention(ready(), DeliveryMode.PushInstant))
        assertNull(KargaNotificationState.attention(ready(), DeliveryMode.Checking))
        assertNull("Off has no Instant problem", KargaNotificationState.attention(ServerNotifications(ServerNotificationMode.OFF, 15), null))
    }

    @Test
    fun `a server's finding comes before the phone's permission`() {
        assertEquals(KargaNotificationState.NEEDS_ATTENTION, KargaNotificationState.of(instant(InstantStatus.KEY_REJECTED), DeliveryMode.PushInstant, false))
        assertEquals("with nothing blocked it is simply Instant", KargaNotificationState.INSTANT, KargaNotificationState.of(ready(), null, true))
    }

    @Test
    fun `the row wears the badge of its state and offers nothing when there is no answer`() {
        compose.setContent {
            Column {
                KargaNotificationsRow(KargaNotificationState.INSTANT, onClick = {})
                KargaNotificationsRow(KargaNotificationState.NEEDS_ATTENTION, onClick = {})
                KargaNotificationsRow(null, onClick = null)
            }
        }
        compose.onNodeWithText("Instant").assertIsDisplayed()
        compose.onNodeWithText("Needs attention").assertIsDisplayed()
        compose.onNodeWithText(KargaSettingsCopy.NOT_REPORTED).assertIsDisplayed()
        compose.onAllNodesWithText(KargaSettingsCopy.NOTIFICATIONS)[0].assertHasClickAction()
        compose.onAllNodesWithText(KargaSettingsCopy.NOTIFICATIONS)[2].assertHasNoClickAction()
    }

    // ---- the sheets --------------------------------------------------------------------------------------------

    @Test
    fun `the instant sheet speaks the server's words and how this works replaces them with hide details`() {
        stage { sheet = KargaNotificationSheet.INSTANT; notifications = ready() }
        compose.onNodeWithText(c.INSTANT_TITLE).assertIsDisplayed()
        compose.onNodeWithText(c.INSTANT_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.SEND_A_TEST).assertIsDisplayed()
        compose.onNodeWithText(c.HOW_IT_WORKS).performClick()
        compose.onNodeWithText(c.DETAILS).assertIsDisplayed()
        compose.onNodeWithText(c.INSTANT_BODY).assertDoesNotExist()
        compose.onNodeWithText(c.HIDE_DETAILS).performClick()
        compose.onNodeWithText(c.INSTANT_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.DETAILS).assertDoesNotExist()
    }

    @Test
    fun `the time-based sheet names the server's own interval`() {
        stage { sheet = KargaNotificationSheet.TIME_BASED; notifications = ServerNotifications(ServerNotificationMode.TIME, 30) }
        compose.onNodeWithText("Notifications · Time-based").assertIsDisplayed()
        compose.onNodeWithText(c.timeBasedBody(30, "studio")).assertIsDisplayed()
        compose.onNodeWithText(c.DONE).performClick()
        compose.onNodeWithText("Notifications · Time-based").assertDoesNotExist()
    }

    @Test
    fun `off leads to how to turn on and from there to the guide`() {
        val s = stage { sheet = KargaNotificationSheet.OFF; notifications = ServerNotifications(ServerNotificationMode.OFF, 15) }
        compose.onNodeWithText("Notifications · Off").assertIsDisplayed()
        compose.onNodeWithText(c.offBody("studio")).assertIsDisplayed()
        compose.onNodeWithText(c.HOW_TO_TURN_ON).performClick()
        compose.onNodeWithText(c.TURN_ON_TITLE).assertIsDisplayed()
        compose.onNodeWithText(c.turnOnBody("studio")).assertIsDisplayed()
        compose.onNodeWithText(c.FIREBASE_GUIDE).performClick()
        assertEquals("the guide is opened once", 1, s.guides)
        assertNull("and the sheet is closed", s.sheet)
    }

    @Test
    fun `each attention finding gets its own words and this phone can register again`() {
        val s = stage { sheet = KargaNotificationSheet.ATTENTION; notifications = ready() }
        val words = mapOf(
            KargaNotificationAttention.KEY_REJECTED to c.attentionKeyBody("studio"),
            KargaNotificationAttention.MESSAGING to c.attentionMessagingBody("studio"),
            KargaNotificationAttention.SETUP to c.attentionSetupBody("studio"),
            KargaNotificationAttention.THIS_PHONE_CANNOT_RECEIVE to c.ATTENTION_CANNOT_RECEIVE_BODY,
        )
        for ((finding, body) in words) {
            s.attention = finding
            compose.waitForIdle()
            compose.onNodeWithText(c.ATTENTION_TITLE).assertIsDisplayed()
            compose.onNodeWithText(body).assertIsDisplayed()
            compose.onNodeWithText(c.REGISTER_THIS_PHONE_AGAIN).assertDoesNotExist()
        }
        s.attention = KargaNotificationAttention.THIS_PHONE_UNREGISTERED
        s.notifications = instant(InstantStatus.READY, registered = false)
        compose.waitForIdle()
        compose.onNodeWithText(c.ATTENTION_PHONE_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.NOT_NOW).assertIsDisplayed()
        compose.onNodeWithText(c.REGISTER_THIS_PHONE_AGAIN).performClick()
        assertEquals("the server is asked again", 1, s.registrations)
        assertNull(s.sheet)
    }

    @Test
    fun `a blocked sheet offers only the system settings and names the configured mode`() {
        val s = stage {
            sheet = KargaNotificationSheet.BLOCKED
            notifications = ServerNotifications(ServerNotificationMode.TIME, 30)
        }
        compose.onNodeWithText(c.BLOCKED_TITLE).assertIsDisplayed()
        compose.onNodeWithText(c.blockedBody("studio", ServerNotificationMode.TIME)).assertIsDisplayed()
        compose.onNodeWithText(c.NOT_NOW).performClick()
        assertNull("not now closes and opens nothing", s.sheet)
        assertEquals(0, s.settingsOpened)

        s.sheet = KargaNotificationSheet.BLOCKED
        s.notifications = ready()
        compose.waitForIdle()
        compose.onNodeWithText(c.blockedBody("studio", ServerNotificationMode.INSTANT)).assertIsDisplayed()
        compose.onNodeWithText(c.OPEN_ANDROID_SETTINGS).performClick()
        assertEquals("Android's own settings, once", 1, s.settingsOpened)
        assertNull(s.sheet)
    }

    // ---- the test flow -----------------------------------------------------------------------------------------

    @Test
    fun `an accepted test waits for it and the wake itself closes the sheet`() {
        val s = stage { sheet = KargaNotificationSheet.INSTANT; notifications = ready() }
        compose.onNodeWithText(c.SEND_A_TEST).performClick()
        compose.onNodeWithText(c.TEST_SENT_TOAST).assertIsDisplayed()
        compose.onNodeWithText(c.TEST_SENT_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.DONE).assertIsDisplayed()
        compose.onNodeWithText(c.SEND_A_TEST).assertDoesNotExist()
        s.received.value = 1L
        compose.waitForIdle()
        assertNull("the notification (F30.16) is the confirmation", s.sheet)
        compose.onNodeWithText(c.DONE).assertDoesNotExist()
    }

    @Test
    fun `no wake within a minute says so and leads back to the status`() {
        stage { sheet = KargaNotificationSheet.INSTANT; notifications = ready() }
        compose.onNodeWithText(c.SEND_A_TEST).performClick()
        compose.onNodeWithText(c.TEST_SENT_BODY).assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(60_001L)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(c.TEST_TIMEOUT_TITLE).assertIsDisplayed()
        compose.onNodeWithText(c.TEST_TIMEOUT_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.TEST_SENT_BODY).assertDoesNotExist()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText(c.CHECK_NOTIFICATION_STATUS).performClick()
        compose.onNodeWithText(c.SEND_A_TEST).assertIsDisplayed()
        compose.onNodeWithText(c.TEST_TIMEOUT_TITLE).assertDoesNotExist()
    }

    @Test
    fun `a refused test is never reported as sent`() {
        stage {
            sheet = KargaNotificationSheet.INSTANT
            notifications = ready()
            sendTest = { NotificationsHttp.TestResult.Refused(409, "not ready on this server") }
        }
        compose.onNodeWithText(c.SEND_A_TEST).performClick()
        compose.onNodeWithText("not ready on this server").assertIsDisplayed()
        compose.onNodeWithText(c.TEST_SENT_TOAST).assertDoesNotExist()
        compose.onNodeWithText(c.TEST_SENT_BODY).assertDoesNotExist()
        compose.onNodeWithText(c.SEND_A_TEST).assertIsDisplayed()
    }

    @Test
    fun `done closes the waiting sheet`() {
        val s = stage { sheet = KargaNotificationSheet.INSTANT; notifications = ready() }
        compose.onNodeWithText(c.SEND_A_TEST).performClick()
        compose.onNodeWithText(c.DONE).performClick()
        assertNull(s.sheet)
    }

    // ---- the guide ---------------------------------------------------------------------------------------------

    @Test
    fun `the guide shows three steps copies and no destination v has not assigned`() {
        var backs = 0
        compose.setContent { KargaNotificationsGuideScreen(server = "studio", onBack = { backs += 1 }) }
        compose.onNodeWithText(c.GUIDE_TITLE).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_1).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_1_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_1_CODE).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_2).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_2_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_2_CODE).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_3).assertIsDisplayed()
        compose.onNodeWithText(c.GUIDE_STEP_3_BODY).assertIsDisplayed()
        compose.onNodeWithText(c.guideClosing("studio")).assertIsDisplayed()
        compose.onNodeWithText("Open the full guide").assertDoesNotExist()
        compose.onNodeWithText(KargaAgentCopy.COPIED).assertDoesNotExist()
        compose.onAllNodesWithText(KargaAgentCopy.COPY)[0].performClick()
        compose.onNodeWithText(KargaAgentCopy.COPIED).assertIsDisplayed()
    }

    // ---- the rationale after pairing (F30.01, F30.19) ---------------------------------------------------------

    @Test
    fun `the rationale speaks for an enabled mode only`() {
        val instantWords = KargaNotificationRationale.words("studio", ready())!!
        assertEquals("Allow instant notifications?", instantWords.first)
        assertEquals("studio is set up for instant notifications. Google only wakes Karga; replies come from your server.", instantWords.second)
        val timeWords = KargaNotificationRationale.words("studio", ServerNotifications(ServerNotificationMode.TIME, 30))!!
        assertEquals("Allow time-based notifications?", timeWords.first)
        assertEquals(
            "studio is set up to check for replies about every 30 minutes. Allow Android to show a notification when a check finds a new reply.",
            timeWords.second,
        )
        assertNull("no answer yet", KargaNotificationRationale.words("studio", null))
        assertNull("Off", KargaNotificationRationale.words("studio", ServerNotifications(ServerNotificationMode.OFF, 15)))
        assertNull("Instant that is not ready", KargaNotificationRationale.words("studio", instant(InstantStatus.KEY_MISSING)))
    }

    @Test
    fun `the rationale is asked once per server and only where android asks at runtime`() {
        assertTrue(KargaNotificationRationale.shouldShow(ready(), answered = false, notificationsAllowed = false, sdkInt = 34))
        assertFalse("already answered", KargaNotificationRationale.shouldShow(ready(), answered = true, notificationsAllowed = false, sdkInt = 34))
        assertFalse("Android already allows", KargaNotificationRationale.shouldShow(ready(), answered = false, notificationsAllowed = true, sdkInt = 34))
        assertFalse("granted at install before API 33", KargaNotificationRationale.shouldShow(ready(), answered = false, notificationsAllowed = false, sdkInt = 32))
        assertFalse(
            "Off never prompts",
            KargaNotificationRationale.shouldShow(ServerNotifications(ServerNotificationMode.OFF, 15), answered = false, notificationsAllowed = false, sdkInt = 34),
        )
    }

    @Test
    fun `allow remembers the answer and asks android once`() {
        val done = mutableStateOf(false)
        var asked = 0
        compose.setContent {
            KargaNotificationRationale(
                server = "studio", notifications = ready(), answered = done.value, notificationsAllowed = false,
                onAnswered = { done.value = true }, onAllow = { asked += 1 },
            )
        }
        compose.onNodeWithText("Allow instant notifications?").assertIsDisplayed()
        compose.onNodeWithText("studio is set up for instant notifications. Google only wakes Karga; replies come from your server.").assertIsDisplayed()
        compose.onNodeWithText(KargaNotificationRationale.ALLOW).performClick()
        assertEquals("Android's dialog, once", 1, asked)
        compose.waitForIdle()
        compose.onNodeWithText("Allow instant notifications?").assertDoesNotExist()
    }

    @Test
    fun `not now remembers the answer and asks nothing`() {
        val done = mutableStateOf(false)
        var asked = 0
        compose.setContent {
            KargaNotificationRationale(
                server = "studio", notifications = ready(), answered = done.value, notificationsAllowed = false,
                onAnswered = { done.value = true }, onAllow = { asked += 1 },
            )
        }
        compose.onNodeWithText(KargaNotificationRationale.NOT_NOW).performClick()
        assertEquals(0, asked)
        compose.waitForIdle()
        compose.onNodeWithText(KargaNotificationRationale.ALLOW).assertDoesNotExist()
    }

    @Test
    fun `a server that may not prompt shows nothing`() {
        compose.setContent {
            KargaNotificationRationale(
                server = "studio", notifications = ServerNotifications(ServerNotificationMode.OFF, 15), answered = false,
                notificationsAllowed = false, onAnswered = {}, onAllow = {},
            )
        }
        compose.onNodeWithText(KargaNotificationRationale.ALLOW).assertDoesNotExist()
    }
}
