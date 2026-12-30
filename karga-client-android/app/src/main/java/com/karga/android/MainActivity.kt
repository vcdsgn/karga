package com.karga.android

import android.Manifest
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.karga.android.net.ConnectionConfig
import com.karga.android.theme.KargaThemeMode
import com.karga.android.ui.karga.chat.KARGA_CHAT_PREFS
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Single-screen app: the Karga chat. No navigation by design. */
class MainActivity : ComponentActivity() {
    /**
     * Applies the user's theme choice (K40) to THIS activity's context before anything reads it. A forced Light or
     * Dark overrides `uiMode`; System leaves the phone's value alone. Because the override sits on the context, every
     * existing path follows it with no second code path: the window and splash themes (`values-night`), the palette
     * chosen in [onCreate], and the status-bar style. A change recreates the activity, which is the same route the
     * phone's own theme toggle already takes.
     */
    override fun attachBaseContext(newBase: Context) {
        val mode = KargaThemeMode.load(newBase.getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE))
        val configuration = Configuration(newBase.resources.configuration)
        val current = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val wanted = when (mode) {
            KargaThemeMode.SYSTEM -> current
            KargaThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
            KargaThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
        }
        super.attachBaseContext(if (wanted == current) newBase else newBase.createConfigurationContext(configuration.apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or wanted
        }))
    }

    /** K44 (F30.01, F30.19): the system's own dialog, asked for only from the notification rationale. */
    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // a refusal is honoured in silence: the Settings row reads Blocked by Android and offers its settings
        }

    /** K44: Android's own dialog for notifications, asked for only from the rationale's Allow. */
    private fun askNotificationPermission() {
        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // the launch window (Theme.Karga.Starting, the Figma splash) ends here; the app theme is restored before
        // content is drawn (todo #102)
        setTheme(R.style.Theme_Karga)
        super.onCreate(savedInstanceState)
        // The palette follows this context's night setting, which attachBaseContext has already set from the user's
        // choice (K40). A change recreates this activity (uiMode is not in configChanges), so the palette is chosen
        // again before content is composed. Unknown night mode is Dark.
        val light = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_NO
        com.karga.android.theme.KargaTokenColors.select(light = light)
        enableEdgeToEdge(
            statusBarStyle = if (light) {
                SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
            } else {
                SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            },
            navigationBarStyle = if (light) {
                SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
            } else {
                SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            },
        )
        val runtime = (application as KargaApplication).runtime
        handleNoticeOpen(runtime, intent, redelivered = savedInstanceState != null)
        handleShareIntent(runtime, intent, redelivered = savedInstanceState != null)
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.LocalIndication provides com.karga.android.ui.karga.kit.KargaPressWash) {
                AppGate(runtime, onAllowNotifications = ::askNotificationPermission)
            }
        }
    }

    /**
     * BL-14: a tapped notice's intent carries the bot and the stored chat it announces; the runtime keeps the request
     * ([ClientRuntime.noticeOpen]) until the chat can be opened. One handler for every notice. A redelivered intent
     * opens nothing again: a recreate hands [onCreate] the intent the activity already had, and a return from the
     * recents list relaunches it with FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY.
     */
    private fun handleNoticeOpen(runtime: ClientRuntime, intent: android.content.Intent?, redelivered: Boolean) {
        if (intent == null || redelivered) return
        if (intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val open = com.karga.android.notify.noticeOpenOf(intent, cronStoredId = runtime.cronChannel.cronStoredId.value) ?: return
        runtime.requestNoticeOpen(open)
    }

    /**
     * BL-20: a share from another app (ACTION_SEND / ACTION_SEND_MULTIPLE) is read at once, while its URI's read grant
     * lasts, into [com.karga.android.ui.attach.ShareIntake], where the chat's route takes it into the composer; nothing
     * is sent. The intent is consumed here, and the read runs in the runtime's scope with the app's context, so a
     * recreate of the activity in the middle of it loses nothing. A redelivered intent shares nothing again, as a
     * tapped notice's does: a recreate hands [onCreate] the intent the activity already had, and a return from the
     * recents list relaunches it with FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY.
     *
     * BL-20: the read starts undispatched, so it takes [com.karga.android.ui.attach.ShareIntent]'s lock before this
     * returns: two shares one after the other are read, and offered, in the order they came. A coroutine started the
     * usual way reaches that lock only once its dispatcher runs it, and under load the second share's read could
     * take it first.
     */
    private fun handleShareIntent(runtime: ClientRuntime, intent: android.content.Intent?, redelivered: Boolean) {
        val action = intent?.action ?: return
        if (action != android.content.Intent.ACTION_SEND && action != android.content.Intent.ACTION_SEND_MULTIPLE) return
        intent.action = null // consume: a delivery of this intent again is not a share
        if (redelivered || intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val app = applicationContext
        runtime.backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            com.karga.android.ui.attach.ShareIntent.read(app, intent)
        }
    }

    /**
     * singleTask: relaunching from the launcher / a notification resumes THIS instance
     * (and its retained state) instead of stacking a second MainActivity that cold-starts
     * the gate and the transport again.
     */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNoticeOpen((application as KargaApplication).runtime, intent, redelivered = false)
        handleShareIntent((application as KargaApplication).runtime, intent, redelivered = false)
    }

    override fun onStart() {
        super.onStart()
        val runtime = (application as KargaApplication).runtime
        runtime.foregroundTracker.onActivityStarted()
        runtime.notificationCoordinator?.onForegrounded() // A17: clear stale pings on open
        com.karga.android.service.ConnectionForegroundService.stop(this)
    }

    override fun onStop() {
        val runtime = (application as KargaApplication).runtime
        runtime.foregroundTracker.onActivityStopped()
        // A recreate (the user picking a theme, K40, or the phone's own theme / locale / font change) is not a
        // background transition: the new activity starts within milliseconds. Handing the edge to the runtime on a
        // recreate made every recreate a startForegroundService() followed at once by onStart's counterpart,
        // onStart's stopService(). That start->stop race leaves the foreground-start requirement armed, and Android
        // then kills the app when it expires ("did not then call Service.startForeground()", found on the device).
        if (!isChangingConfigurations) {
            // The runtime's hold owns the service from here: it starts it when something legitimate runs (a live
            // turn, a wake's fetch window, a grace) and parks the client otherwise. A background-start refusal is
            // caught inside the hold and simply means Doze may pause us.
            runtime.onBackgrounded()
        }
        super.onStop()
    }
}

/**
 * Launch, then the config gate: loading → pairing (first run) → chat. The F00.01 splash (K47) comes first on every
 * cold start.
 */
private sealed interface Gate {
    data object Loading : Gate
    data object NeedsPairing : Gate
    data class Ready(val config: ConnectionConfig) : Gate
}

/**
 * K47: the F00.01 splash is the launch identity, so every cold start shows it (V, 2026-11-26). Once per process: an
 * Activity recreate (a theme change, a rotation) is not a start and never replays it.
 */
private var splashShown = false

@Composable
private fun AppGate(runtime: ClientRuntime, onAllowNotifications: () -> Unit) {
    val gate by remember { runtime.configStore.config.map { c -> if (c == null) Gate.NeedsPairing else Gate.Ready(c) } }
        .collectAsState(Gate.Loading)
    val stt by remember { runtime.configStore.stt }.collectAsState(initial = com.karga.android.net.SttSettings())
    val delivery by remember { runtime.delivery }
        .collectAsState(initial = com.karga.android.net.DeliveryMode.Checking)
    // Flow 27 "Pair another server": pairing over the paired app; the current server stays until the new one is saved.
    var pairingAnother by remember { mutableStateOf(false) }
    // A recreate after the splash skips it; one during the splash starts it again, like any interrupted animation.
    var splashDone by remember { mutableStateOf(splashShown) }
    // K58: the demo shows the chat over a ready-made conversation while no server is paired. It ends when the user quits
    // it or pairs one; a saved server takes the Ready branch, and the demo keeps nothing to clean up.
    var demo by rememberSaveable { mutableStateOf(false) }
    // The step real pairing opens at when the demo's sheet sent the user there: the camera (F01.03) or the paste screen
    // (F02.02). Not saved across a recreate, so backing out to the welcome and rotating does not reopen the camera.
    var pairingStart by remember { mutableStateOf<com.karga.android.ui.onboarding.OnboardingFlow.Stage?>(null) }
    // K44: null until the server answered. "Answered" reads as true until the store has been read, so the
    // rationale never flashes on before it is known whether this phone already saw it.
    val serverNotifications by remember { runtime.serverNotifications }.collectAsState(initial = null)
    val rationaleAnswered by remember { runtime.configStore.notificationRationaleAnswered }.collectAsState(initial = true)

    // N16 P3 (R4e C2): the config → client start now lives in
    // KargaApplication.onCreate (runtime.startWhenConfigured) — the UI
    // composes and never gates the connection. This effect is gone.

    // The splash plays before either gate, while the saved server is read underneath, so no loading state follows it.
    if (!splashDone) {
        com.karga.android.ui.onboarding.SplashScreen(
            onDone = {
                splashShown = true
                splashDone = true
            },
        )
        return
    }

    when (val state = gate) {
        // The loading screen takes the theme's canvas (K40). The legacy token it used is always dark, which flashed
        // black between the paper launch window and the chat on every Light cold start (seen on the S9).
        Gate.Loading -> androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().background(com.karga.android.theme.KargaTokenColors.canvas),
        )
        Gate.NeedsPairing -> if (demo) {
            // K58: "Demo" stands in for the server's address, and dictation shows so the composer is whole; each of its
            // changes opens the call-to-action sheet, which offers real pairing below.
            com.karga.android.ui.karga.chat.KargaChatRoute(
                karga = runtime.demo.live,
                dictationOn = true,
                serverHost = com.karga.android.ui.karga.demo.KargaDemoCopy.STATUS,
                media = runtime.demo.media,
                demo = runtime.demo,
                bots = runtime.demo.bots,
                onQuitDemo = { demo = false },
                onPair = { stage ->
                    pairingStart = stage
                    demo = false
                },
                // K58: Settings, the only way to the three below, opens the call-to-action sheet in the demo, so none
                // can be asked for; each asks as Settings does, were a way to appear, and answers that nothing happened
                onCheckDictation = { runtime.demo.ask(); false },
                onSendTestNotification = {
                    runtime.demo.ask()
                    com.karga.android.net.NotificationsHttp.TestResult.Refused(0, "")
                },
                onRegisterThisPhoneAgain = { runtime.demo.ask() },
                // BL-14: a notice opens a chat only through noticeOpen, which the demo's route is never given: nothing to take
                onNoticeOpened = {},
            )
        } else com.karga.android.ui.onboarding.OnboardingRoute(
            runtime = runtime,
            sttBaseUrl = stt.baseUrl,
            sttToken = stt.token,
            onConnected = { /* the saved config flips the gate to Ready */ },
            start = pairingStart ?: com.karga.android.ui.onboarding.OnboardingFlow.Stage.CONNECTION,
            // The demo's way in, only while no server is paired: never on "Pair another server" (V, 2026-11-26).
            onTryDemo = {
                pairingStart = null
                demo = true
            },
        )
        is Gate.Ready -> if (pairingAnother) {
            androidx.activity.compose.BackHandler { pairingAnother = false }
            // Saving the new server makes it current; "Start chatting" then returns to the chat, on it.
            com.karga.android.ui.onboarding.OnboardingRoute(
                runtime = runtime,
                onConnected = { pairingAnother = false },
            )
        } else {
            // todo #38/#63: after pairing the Karga chat is the home screen. Dictation shows only when speech
            // is set up (the stored endpoint and token).
            com.karga.android.ui.karga.chat.KargaChatRoute(
                karga = runtime.karga,
                dictationOn = stt.isEnabled,
                serverHost = state.config.host,
                serverProfile = runtime.gatewayProfile.value,
                bots = runtime.botsPort,
                // K58: a paired server has no demo to quit, and the call-to-action sheet that offers pairing is the demo's alone
                onQuitDemo = {},
                onPair = {},
                noticeOpen = runtime.noticeOpen,
                onNoticeOpened = runtime::noticeOpened,
                serverNotifications = runtime.serverNotifications,
                delivery = runtime.delivery,
                testNotifications = runtime.testNotifications,
                onSendTestNotification = runtime::sendTestNotification,
                onRegisterThisPhoneAgain = runtime::registerThisPhoneAgain,
                onCheckDictation = runtime::recheckDictation,
                media = runtime.mediaDelivery,
                mediaScope = runtime.backgroundScope,
                // BL-30: the chat's speed, in VxPaint lines; the demo's route above gets none
                paint = runtime.paint,
                dictationPort = remember(runtime) {
                    object : com.karga.android.ui.karga.chat.KargaDictationPort {
                        override val settings = runtime.configStore.stt
                        override suspend fun info() = runtime.dictationInfo()
                        override suspend fun setLanguage(code: String) = runtime.configStore.saveDictationLanguage(code)
                        override suspend fun setCleanup(on: Boolean) = runtime.configStore.saveDictationCleanup(on)
                        override suspend fun test() = runtime.testSpeech()
                    }
                },
                serversPort = remember(runtime) {
                    object : com.karga.android.ui.karga.chat.KargaServersPort {
                        override val servers = runtime.pairedServers.servers
                        override suspend fun devices(server: com.karga.android.net.PairedServer) = runtime.devicesOn(server)
                        override suspend fun ownProfile(server: com.karga.android.net.PairedServer) = runtime.ownProfileOn(server)
                        override suspend fun switchTo(server: com.karga.android.net.PairedServer) = runtime.switchTo(server)
                        override suspend fun unpair(server: com.karga.android.net.PairedServer) = runtime.unpairThisPhone(server)
                        override fun pairAnother() { pairingAnother = true }
                    }
                },
            )
            // K44 (F30.01, F30.19): one rationale after pairing, for an enabled mode only.
            com.karga.android.ui.karga.chat.KargaNotificationRationale(
                server = state.config.host,
                notifications = serverNotifications,
                answered = rationaleAnswered,
                onAnswered = { runtime.configStore.markNotificationRationaleAnswered() },
                onAllow = onAllowNotifications,
            )
        }
    }
}
