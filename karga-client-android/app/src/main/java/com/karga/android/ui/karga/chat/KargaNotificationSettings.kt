package com.karga.android.ui.karga.chat

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.karga.android.R
import com.karga.android.net.DeliveryMode
import com.karga.android.net.InstantStatus
import com.karga.android.net.NotificationsHttp
import com.karga.android.net.ServerNotificationMode
import com.karga.android.net.ServerNotifications
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaPill
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaTopBar
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * K44: the Notifications row under the server card (F24; F30.03–06, F30.20) and what it opens (F30.07–17, F30.21–22).
 *
 * The server owns the mode (`karga setup` › Manage notifications). This phone reports it and acts on it; nothing
 * here changes it, and no state is ever shown as another one: a server that has not answered is "Not reported".
 */
internal object KargaNotificationsCopy {
    const val INSTANT_TITLE = "Notifications · Instant"
    const val INSTANT_BODY =
        "Hermes replies can reach this phone even when Karga is closed. Google only carries a wake-up signal; messages come from your server."
    /** F30.08 replaces the body with these two lines. */
    const val DETAILS = "Google tells Karga to wake up.\nKarga connects directly to your server to fetch replies."
    const val SEND_A_TEST = "Send a test notification"
    const val HOW_IT_WORKS = "How this works"
    const val HIDE_DETAILS = "Hide details"
    const val DONE = "Done"
    const val NOT_NOW = "Not now"
    fun timeBasedBody(intervalMinutes: Int, server: String): String =
        "Karga checks for replies about every $intervalMinutes minutes. Android may delay checks. Replies also sync when you open Karga." +
            "\n\nTo change the interval, run karga setup on $server and choose Manage notifications."
    fun offBody(server: String): String =
        "Notifications are off on $server. Karga doesn’t check for notifications in the background. Replies still sync when you open Karga."
    const val HOW_TO_TURN_ON = "How to turn on"
    const val TURN_ON_TITLE = "Turn on notifications"
    fun turnOnBody(server: String): String =
        "On the computer running $server, run karga setup and choose Manage notifications." +
            "\n\nInstant uses your own Firebase project. Time-based checks for replies at the interval you choose, without Firebase."
    const val FIREBASE_GUIDE = "Firebase guide"
    const val ATTENTION_TITLE = "Notifications need attention"
    fun attentionKeyBody(server: String): String =
        "Google did not accept the key. On $server, run karga setup, choose Manage notifications, then Replace the key."
    fun attentionMessagingBody(server: String): String =
        "Messaging is not switched on. On $server, run karga setup and choose Manage notifications for the Cloud Messaging link."
    const val ATTENTION_PHONE_BODY =
        "This phone is no longer registered with your server for notifications. Register it again; there’s no need to pair again."
    const val REGISTER_THIS_PHONE_AGAIN = "Register this phone again"
    /** A finding with no frame of its own yet: the designed instruction (F30.22), with no new words. Open for V (task 44). */
    fun attentionSetupBody(server: String): String =
        "On the computer running $server, run karga setup and choose Manage notifications."
    /** This phone could not start Firebase. Interim: F30.22's second paragraph, which names the dependency. Open for V (task 44). */
    const val ATTENTION_CANNOT_RECEIVE_BODY =
        "Instant uses your own Firebase project. Time-based checks for replies at the interval you choose, without Firebase."
    const val BLOCKED_TITLE = "Notifications blocked by Android"
    fun blockedBody(server: String, mode: ServerNotificationMode): String {
        val words = if (mode == ServerNotificationMode.INSTANT) "instant" else "time-based"
        return "$server is set up for $words notifications, but Android isn’t allowing Karga to show them. " +
            "You can allow notifications in Android settings."
    }
    const val OPEN_ANDROID_SETTINGS = "Open Android settings"
    const val TEST_SENT_BODY = "Check for a test notification on this phone. Sending it doesn’t confirm it arrived."
    const val TEST_SENT_TOAST = "Test notification sent"
    const val TEST_TIMEOUT_TITLE = "No test notification yet"
    const val TEST_TIMEOUT_BODY =
        "The test didn’t reach this phone within 1 minute. Check Android permission and your server’s notification status."
    const val CHECK_NOTIFICATION_STATUS = "Check notification status"
    /** The frame's own title. The handoff's table says "Set up notifications"; the frame is what V reviewed (task 44). */
    const val GUIDE_TITLE = "Set up instant notifications"
    const val GUIDE_STEP_1 = "1. Create a Firebase project"
    const val GUIDE_STEP_1_BODY = "On your computer, choose Add project. Turn off Google Analytics before you create it."
    const val GUIDE_STEP_1_LABEL = "Firebase console"
    const val GUIDE_STEP_1_CODE = "https://console.firebase.google.com"
    const val GUIDE_STEP_2 = "2. Register the Android app"
    const val GUIDE_STEP_2_BODY =
        "Project settings → Your apps → Add app → Android. Enter this package name and choose Register app. Skip the configuration file it offers."
    const val GUIDE_STEP_2_LABEL = "Android package name"
    const val GUIDE_STEP_2_CODE = "com.karga.android"
    const val GUIDE_STEP_3 = "3. Download a key file"
    const val GUIDE_STEP_3_BODY =
        "Project settings → Service accounts → Generate new private key. Keep the file on your computer."
    fun guideClosing(server: String): String = "Run karga setup on $server. Choose Manage notifications, then Instant."
}

/** The badge tones of the row (F30.03–06, F30.20). Colour is never the only signal: the label changes with it. */
internal enum class KargaBadgeTone { SUCCESS, NEUTRAL, WARNING }

/** The sheets the row opens. [ATTENTION] is one layout for the server's several findings. */
internal enum class KargaNotificationSheet {
    INSTANT, TIME_BASED, OFF, TURN_ON, ATTENTION, BLOCKED;

    companion object {
        fun fromName(name: String?): KargaNotificationSheet? = values().firstOrNull { it.name == name }
    }
}

/** Why Instant cannot reach this phone (F30.12–14); each finds its words in the attention sheet. */
internal enum class KargaNotificationAttention {
    KEY_REJECTED, MESSAGING, THIS_PHONE_UNREGISTERED, SETUP, THIS_PHONE_CANNOT_RECEIVE,
}

/**
 * What the row reports, and the sheet it opens. The last two never change the server's mode.
 * (The sheet is part of the primary constructor: entries of an enumeration cannot call another one.)
 */
internal enum class KargaNotificationState(internal val badge: String, internal val tone: KargaBadgeTone, internal val sheet: KargaNotificationSheet) {
    INSTANT("Instant", KargaBadgeTone.SUCCESS, KargaNotificationSheet.INSTANT),
    TIME_BASED("Time-based", KargaBadgeTone.NEUTRAL, KargaNotificationSheet.TIME_BASED),
    OFF("Off", KargaBadgeTone.NEUTRAL, KargaNotificationSheet.OFF),
    NEEDS_ATTENTION("Needs attention", KargaBadgeTone.WARNING, KargaNotificationSheet.ATTENTION),
    BLOCKED_BY_ANDROID("Blocked by Android", KargaBadgeTone.WARNING, KargaNotificationSheet.BLOCKED);

    companion object {
        /**
         * Null while the server has not answered: the row reports "Not reported" and is never shown as off.
         * [notificationsAllowed] is false only when Android is known to be keeping this app from notifying.
         * A server's own finding comes first: its sheet does not depend on this phone's permission.
         */
        fun of(server: ServerNotifications?, delivery: DeliveryMode?, notificationsAllowed: Boolean): KargaNotificationState? {
            if (server == null) return null
            return when (server.mode) {
                ServerNotificationMode.OFF -> OFF
                ServerNotificationMode.TIME -> if (notificationsAllowed) TIME_BASED else BLOCKED_BY_ANDROID
                ServerNotificationMode.INSTANT -> when {
                    attention(server, delivery) != null -> NEEDS_ATTENTION
                    notificationsAllowed -> INSTANT
                    else -> BLOCKED_BY_ANDROID
                }
            }
        }

        /** The finding behind "Needs attention", or null when the server's Instant mode can reach this phone. */
        fun attention(server: ServerNotifications, delivery: DeliveryMode?): KargaNotificationAttention? {
            if (server.mode != ServerNotificationMode.INSTANT) return null
            val instant = server.instant ?: return KargaNotificationAttention.SETUP
            return when (instant.status) {
                InstantStatus.KEY_REJECTED -> KargaNotificationAttention.KEY_REJECTED
                InstantStatus.MESSAGING_DISABLED -> KargaNotificationAttention.MESSAGING
                InstantStatus.READY -> when {
                    // `registered` is about the asking phone (server contract)
                    !instant.registered -> KargaNotificationAttention.THIS_PHONE_UNREGISTERED
                    instant.firebase == null -> KargaNotificationAttention.SETUP
                    delivery is DeliveryMode.Fallback &&
                        (delivery.reason == DeliveryMode.Reason.NO_FIREBASE || delivery.reason == DeliveryMode.Reason.NO_PLAY_SERVICES) ->
                        KargaNotificationAttention.THIS_PHONE_CANNOT_RECEIVE
                    else -> null
                }
                // no key, a key not checked, no Android app in the project: no frame of their own yet
                InstantStatus.KEY_MISSING, InstantStatus.UNVERIFIED, InstantStatus.APP_NOT_REGISTERED -> KargaNotificationAttention.SETUP
            }
        }
    }
}

/** The Notifications row (Figma `Settings row / Status`): its own group, with a badge that names the state. */
@Composable
internal fun KargaNotificationsRow(state: KargaNotificationState?, onClick: (() -> Unit)?, modifier: Modifier = Modifier, loading: Boolean = false) {
    Row(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurface, KargaShapes.lg)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(
            painterResource(R.drawable.karga_icon_bell),
            null,
            Modifier.size(22.dp),
            colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary),
        )
        BasicText(KargaSettingsCopy.NOTIFICATIONS, Modifier.weight(1f), style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
        if (state == null && loading) {
            // the server's answer is on its way (it is read on every connect)
            com.karga.android.ui.karga.kit.KargaSkeletonLine(width = 64.dp, height = 12.dp)
        } else if (state == null) {
            BasicText(KargaSettingsCopy.NOT_REPORTED, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        } else {
            KargaStatusBadge(state.badge, state.tone)
            Image(
                painterResource(R.drawable.karga_chevron_right),
                null,
                Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary),
            )
        }
    }
}

/** Figma `Badge` with the tone set beside its label. The neutral tone sits on the row's own surface, as drawn. */
@Composable
internal fun KargaStatusBadge(text: String, tone: KargaBadgeTone) {
    val background = when (tone) {
        KargaBadgeTone.SUCCESS -> KargaTokenColors.bgSuccessSoft
        KargaBadgeTone.NEUTRAL -> KargaTokenColors.bgSurface
        KargaBadgeTone.WARNING -> KargaTokenColors.bgWarningSoft
    }
    val foreground = when (tone) {
        KargaBadgeTone.SUCCESS -> KargaTokenColors.statusOk
        KargaBadgeTone.NEUTRAL -> KargaTokenColors.textSecondary
        KargaBadgeTone.WARNING -> KargaTokenColors.textWarning
    }
    BasicText(
        text,
        Modifier
            .clip(KargaPill)
            .background(background, KargaPill)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        style = KargaTokenType.micro.copy(color = foreground),
    )
}

/** Android lets this app show notifications. Re-read on every resume, so returning from its settings updates the row. */
@Composable
internal fun rememberNotificationsAllowed(): Boolean {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var allowed by remember { mutableStateOf(notificationsAllowed(context)) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { allowed = notificationsAllowed(context) }
    }
    return allowed
}

internal fun notificationsAllowed(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

/** Android's notification settings for this app (F30.21). False when the device has no such screen. */
internal fun Context.openNotificationSettings(): Boolean = runCatching {
    startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
}.getOrDefault(false)

/** How the test flow stands (F30.15, F30.17). */
internal sealed interface KargaTestFlow {
    /** Sent and accepted. [receivedBefore] is the count of test wakes when it was sent. */
    data class Waiting(val receivedBefore: Long) : KargaTestFlow
    data object TimedOut : KargaTestFlow
}

/**
 * The status sheets over Settings. One sheet is open at a time ([sheet] null draws nothing). The toast of the test
 * flow is drawn above the sheet, as in F30.15; the notification itself (F30.16) confirms arrival, so the sheet closes.
 */
@Composable
internal fun KargaNotificationsSheetHost(
    sheet: KargaNotificationSheet?,
    server: String,
    notifications: ServerNotifications?,
    attention: KargaNotificationAttention?,
    onSheet: (KargaNotificationSheet?) -> Unit,
    onSendTest: suspend () -> NotificationsHttp.TestResult,
    onRegisterAgain: () -> Unit,
    onOpenAndroidSettings: () -> Unit,
    onOpenGuide: () -> Unit,
    modifier: Modifier = Modifier,
    /** How many test wakes this process has received; the flow waits on the next one. */
    testReceived: StateFlow<Long>? = null,
    testTimeoutMs: Long = 60_000L,
) {
    var details by rememberSaveable { mutableStateOf(false) }
    var test by remember { mutableStateOf<KargaTestFlow?>(null) }
    var toast by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(sheet) {
        if (sheet != KargaNotificationSheet.INSTANT) {
            details = false
            test = null
            toast = null
        }
    }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(4_000)
            toast = null
        }
    }
    LaunchedEffect(test) {
        if (test is KargaTestFlow.Waiting) {
            delay(testTimeoutMs)
            if (test is KargaTestFlow.Waiting) test = KargaTestFlow.TimedOut
        }
    }
    LaunchedEffect(test, testReceived) {
        val waiting = test as? KargaTestFlow.Waiting ?: return@LaunchedEffect
        val counter = testReceived ?: return@LaunchedEffect
        counter.first { it > waiting.receivedBefore }
        test = null
        onSheet(null)
    }
    if (sheet == null) return

    BackHandler(onBack = { onSheet(null) })
    KargaScrim(onDismiss = { onSheet(null) })
    Box(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            toast?.let { KargaToast(it, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 20.dp)) }
            when (sheet) {
                KargaNotificationSheet.INSTANT -> when (test) {
                    KargaTestFlow.TimedOut -> BellSheet(
                        warning = true,
                        title = KargaNotificationsCopy.TEST_TIMEOUT_TITLE,
                        body = KargaNotificationsCopy.TEST_TIMEOUT_BODY,
                        primaryLabel = KargaNotificationsCopy.CHECK_NOTIFICATION_STATUS,
                        onPrimary = { test = null },
                    )
                    is KargaTestFlow.Waiting -> BellSheet(
                        warning = false,
                        title = KargaNotificationsCopy.INSTANT_TITLE,
                        body = KargaNotificationsCopy.TEST_SENT_BODY,
                        primaryLabel = KargaNotificationsCopy.DONE,
                        onPrimary = {
                            test = null
                            onSheet(null)
                        },
                    )
                    null -> BellSheet(
                        warning = false,
                        title = KargaNotificationsCopy.INSTANT_TITLE,
                        body = if (details) KargaNotificationsCopy.DETAILS else KargaNotificationsCopy.INSTANT_BODY,
                        primaryLabel = KargaNotificationsCopy.SEND_A_TEST,
                        onPrimary = {
                            scope.launch {
                                when (val result = onSendTest()) {
                                    is NotificationsHttp.TestResult.Accepted -> {
                                        test = KargaTestFlow.Waiting(testReceived?.value ?: 0L)
                                        toast = KargaNotificationsCopy.TEST_SENT_TOAST
                                    }
                                    is NotificationsHttp.TestResult.Refused -> if (result.error.isNotBlank()) toast = result.error
                                }
                            }
                        },
                        secondaryLabel = if (details) KargaNotificationsCopy.HIDE_DETAILS else KargaNotificationsCopy.HOW_IT_WORKS,
                        onSecondary = { details = !details },
                    )
                }
                KargaNotificationSheet.TIME_BASED -> BellSheet(
                    warning = false,
                    title = "Notifications · Time-based",
                    body = KargaNotificationsCopy.timeBasedBody(notifications?.intervalMinutes ?: 15, server),
                    primaryLabel = KargaNotificationsCopy.DONE,
                    onPrimary = { onSheet(null) },
                )
                KargaNotificationSheet.OFF -> BellSheet(
                    warning = false,
                    title = "Notifications · Off",
                    body = KargaNotificationsCopy.offBody(server),
                    primaryLabel = KargaNotificationsCopy.HOW_TO_TURN_ON,
                    onPrimary = { onSheet(KargaNotificationSheet.TURN_ON) },
                    secondaryLabel = KargaNotificationsCopy.DONE,
                    onSecondary = { onSheet(null) },
                )
                KargaNotificationSheet.TURN_ON -> BellSheet(
                    warning = false,
                    title = KargaNotificationsCopy.TURN_ON_TITLE,
                    body = KargaNotificationsCopy.turnOnBody(server),
                    primaryLabel = KargaNotificationsCopy.DONE,
                    onPrimary = { onSheet(null) },
                    secondaryLabel = KargaNotificationsCopy.FIREBASE_GUIDE,
                    onSecondary = {
                        onSheet(null)
                        onOpenGuide()
                    },
                )
                KargaNotificationSheet.ATTENTION -> when (attention) {
                    KargaNotificationAttention.THIS_PHONE_UNREGISTERED -> BellSheet(
                        warning = true,
                        title = KargaNotificationsCopy.ATTENTION_TITLE,
                        body = KargaNotificationsCopy.ATTENTION_PHONE_BODY,
                        primaryLabel = KargaNotificationsCopy.REGISTER_THIS_PHONE_AGAIN,
                        onPrimary = {
                            onRegisterAgain()
                            onSheet(null)
                        },
                        secondaryLabel = KargaNotificationsCopy.NOT_NOW,
                        onSecondary = { onSheet(null) },
                    )
                    KargaNotificationAttention.KEY_REJECTED -> AttentionSheet(KargaNotificationsCopy.attentionKeyBody(server), onSheet)
                    KargaNotificationAttention.MESSAGING -> AttentionSheet(KargaNotificationsCopy.attentionMessagingBody(server), onSheet)
                    // No frame of its own yet (task 44): the designed words, with nothing new.
                    KargaNotificationAttention.SETUP, null -> AttentionSheet(KargaNotificationsCopy.attentionSetupBody(server), onSheet)
                    KargaNotificationAttention.THIS_PHONE_CANNOT_RECEIVE -> AttentionSheet(KargaNotificationsCopy.ATTENTION_CANNOT_RECEIVE_BODY, onSheet)
                }
                KargaNotificationSheet.BLOCKED -> BellSheet(
                    warning = true,
                    title = KargaNotificationsCopy.BLOCKED_TITLE,
                    body = KargaNotificationsCopy.blockedBody(server, notifications?.mode ?: ServerNotificationMode.TIME),
                    primaryLabel = KargaNotificationsCopy.OPEN_ANDROID_SETTINGS,
                    onPrimary = {
                        onSheet(null)
                        onOpenAndroidSettings()
                    },
                    secondaryLabel = KargaNotificationsCopy.NOT_NOW,
                    onSecondary = { onSheet(null) },
                )
            }
        }
    }
}

/** The bell in its circle: neutral for a state, warning for one that needs the user. */
@Composable
private fun BellSheet(
    warning: Boolean,
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: () -> Unit = {},
) {
    KargaNoticeSheet(
        icon = R.drawable.karga_icon_bell,
        iconCircle = if (warning) KargaTokenColors.bgWarningSoft else KargaTokenColors.bgSurface,
        iconTint = if (warning) KargaTokenColors.iconWarning else KargaTokenColors.iconPrimary,
        title = title,
        body = body,
        primaryLabel = primaryLabel,
        onPrimary = onPrimary,
        secondaryLabel = secondaryLabel,
        onSecondary = onSecondary,
    )
}

@Composable
private fun AttentionSheet(body: String, onSheet: (KargaNotificationSheet?) -> Unit) {
    BellSheet(
        warning = true,
        title = KargaNotificationsCopy.ATTENTION_TITLE,
        body = body,
        primaryLabel = KargaNotificationsCopy.DONE,
        onPrimary = { onSheet(null) },
    )
}

/**
 * The Firebase guide (F30.10): a page with three steps and copyable blocks, closed with the top bar's back.
 * The frame's "Open the full guide" row is not built: its destination is not assigned (task 44).
 */
@Composable
internal fun KargaNotificationsGuideScreen(server: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val clipboard = LocalClipboardManager.current
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(4_000)
            toast = null
        }
    }
    val copy: (String) -> Boolean = { text ->
        clipboard.setText(AnnotatedString(text))
        toast = KargaAgentCopy.COPIED
        true
    }
    Box(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaTopBar(title = KargaNotificationsCopy.GUIDE_TITLE, onBack = onBack)
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                GuideStep(
                    KargaNotificationsCopy.GUIDE_STEP_1,
                    KargaNotificationsCopy.GUIDE_STEP_1_BODY,
                    KargaNotificationsCopy.GUIDE_STEP_1_LABEL to KargaNotificationsCopy.GUIDE_STEP_1_CODE,
                    copy,
                )
                GuideStep(
                    KargaNotificationsCopy.GUIDE_STEP_2,
                    KargaNotificationsCopy.GUIDE_STEP_2_BODY,
                    KargaNotificationsCopy.GUIDE_STEP_2_LABEL to KargaNotificationsCopy.GUIDE_STEP_2_CODE,
                    copy,
                )
                GuideStep(KargaNotificationsCopy.GUIDE_STEP_3, KargaNotificationsCopy.GUIDE_STEP_3_BODY, null, copy)
                BasicText(
                    KargaNotificationsCopy.guideClosing(server),
                    style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                )
            }
        }
        toast?.let { KargaToast(it, Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) }
    }
}

/** One numbered step (Figma `Text block`s 6 dp apart) and, when it has one, its copyable block. */
@Composable
private fun GuideStep(title: String, body: String, code: Pair<String, String>?, onCopy: (String) -> Boolean) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(title, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
        BasicText(body, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
        if (code != null) KargaCodeBlock(label = code.first, text = code.second, onCopy = onCopy)
    }

}

/**
 * F30.01 / F30.19: the one notification-permission rationale, shown after pairing. Only an enabled mode may prompt:
 * Instant once it is ready, or Time-based. [words] is null for every other server.
 */
internal object KargaNotificationRationale {
    const val ALLOW = "Allow"
    const val NOT_NOW = "Not now"

    /** The sheet's title and body for this server, or null when its mode may not prompt. */
    fun words(server: String, notifications: ServerNotifications?): Pair<String, String>? = when {
        notifications == null || notifications.mode == ServerNotificationMode.OFF -> null
        notifications.instantReady ->
            "Allow instant notifications?" to "$server is set up for instant notifications. Google only wakes Karga; replies come from your server."
        notifications.mode == ServerNotificationMode.TIME ->
            "Allow time-based notifications?" to
                "$server is set up to check for replies about every ${notifications.intervalMinutes} minutes. " +
                "Allow Android to show a notification when a check finds a new reply."
        else -> null
    }

    /**
     * Whether the sheet is due: once per server, never while Android already allows notifications, and only where
     * Android asks at runtime (before API 33 the permission is granted at install).
     */
    fun shouldShow(notifications: ServerNotifications?, answered: Boolean, notificationsAllowed: Boolean, sdkInt: Int): Boolean =
        !answered && !notificationsAllowed && sdkInt >= Build.VERSION_CODES.TIRAMISU && words("", notifications) != null
}

/**
 * The rationale over the chat (F30.01, F30.19). Either answer is remembered for this server; only Allow asks Android.
 * [notificationsAllowed] is a parameter so a test can state it, as the Settings row states the same fact.
 */
@Composable
internal fun KargaNotificationRationale(
    server: String,
    notifications: ServerNotifications?,
    answered: Boolean,
    onAnswered: suspend () -> Unit,
    onAllow: () -> Unit,
    notificationsAllowed: Boolean = rememberNotificationsAllowed(),
) {
    val words = KargaNotificationRationale.words(server, notifications)
    if (words == null || !KargaNotificationRationale.shouldShow(notifications, answered, notificationsAllowed, Build.VERSION.SDK_INT)) return
    val scope = rememberCoroutineScope()
    BackHandler(onBack = { scope.launch { onAnswered() } })
    KargaScrim(onDismiss = { scope.launch { onAnswered() } })
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.BottomCenter) {
        KargaNoticeSheet(
            icon = R.drawable.karga_icon_bell,
            iconCircle = KargaTokenColors.bgWarningSoft,
            iconTint = KargaTokenColors.iconWarning,
            title = words.first,
            body = words.second,
            primaryLabel = KargaNotificationRationale.ALLOW,
            onPrimary = {
                scope.launch { onAnswered() }
                onAllow()
            },
            secondaryLabel = KargaNotificationRationale.NOT_NOW,
            onSecondary = { scope.launch { onAnswered() } },
        )
    }
}
