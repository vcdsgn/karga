package com.karga.android

import android.Manifest
import android.content.Context
import com.karga.android.ui.chat.KeptInPreferences
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.generated.SessionListParams
import com.karga.android.net.AndroidDeviceKey
import com.karga.android.net.DataStoreWatermarks
import com.karga.android.net.DeviceKeySigner
import com.karga.android.net.GatewayClient
import com.karga.android.net.OkHttpTransport
import com.karga.android.net.TransportStatus
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.ConnectionConfigStore
import com.karga.android.net.ConnectionOwner
import com.karga.android.service.BackgroundHold
import com.karga.android.service.ConnectionForegroundService
import com.karga.android.service.ForegroundServicePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.security.MessageDigest

/**
 * Application-scoped transport stack: config store → device key →
 * transport → [GatewayClient]. Rebuilt when pairing saves a new config;
 * consumers (ViewModel) observe [clients] and rebind. The foreground
 * service (later phase) will hold the same instance.
 */
class ClientRuntime(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val appContext = context.applicationContext

    val configStore = ConnectionConfigStore(appContext)

    /**
     * A11: staged init with fallback chain — sealed (Keystore-AES) →
     * unsealed plain file (platform KPG, then i2p ed25519). NEVER throws
     * (A10); every failure is layer-tagged, logged (`KargaDeviceKey`)
     * and surfaced via [deviceKeyDiagnostics].
     *
     * FX1-6 (AUD1 F8): the chain runs on Dispatchers.Default, not on the
     * constructor's thread — cold start pays no Keystore cost before the
     * first frame. Reads latch (the transport races init only when a
     * connect fires within the first few hundred ms; the pairing/settings
     * surfaces find it complete).
     */
    private val key: com.karga.android.net.AsyncDeviceKeySource =
        com.karga.android.net.AsyncDeviceKeySource(
            { com.karga.android.net.AndroidDeviceKey.init(appContext) },
            scope,
        )

    private val keyOutcome: com.karga.android.net.DeviceKeyChain.Outcome
        get() = key.awaitOutcome()

    /** What the pairing screen shows: ok / degraded-unsealed warn / failure lines. */
    val deviceKeyDiagnostics: com.karga.android.net.DeviceKeyDiagnostics
        get() = if (keyOutcome.key != null) {
            com.karga.android.net.DeviceKeyDiagnostics.from(keyOutcome)
        } else {
            com.karga.android.net.DeviceKeyDiagnostics.unavailable(keyOutcome)
        }

    /** Non-null when the device key failed to initialize (diagnostics + pairing screen). */
    val deviceKeyUnavailable: Boolean get() = keyOutcome.key == null

    /** Foreground knowledge for notification suppression + service control (A9). */
    val foregroundTracker = com.karga.android.notify.ForegroundTracker()

    /** Created by the Application after channels exist; nullable for tests/previews. */
    var notificationCoordinator: com.karga.android.notify.NotificationCoordinator? = null
        internal set

    private val _clients = MutableStateFlow<GatewayClient?>(null)
    val clients: StateFlow<GatewayClient?> = _clients.asStateFlow()

    /**
     * KARGA-LINK (performance plan §1): the one owner of the chat connection. [applyConfig], the wake's
     * [ensureClientForWake], [retryConnection], [parkClient] and unpairing all go through it: it is where a
     * client is retired, started and published, so the entries that can start one on a cold wake (the config
     * observer, the foreground return, the wake) decide from the owner's state, not from a snapshot of it.
     */
    private val owner: ConnectionOwner<GatewayClient> =
        ConnectionOwner(
            publish = { _clients.value = it },
            retire = { statusWatchers.release(it) }, // PF3-4: a replaced or parked client's collectors end with it
            started = ::onClientStarted,
        )

    /**
     * The config the runtime serves: the last one applied, written under the owner's lock. It outlives a park
     * (the signed REST clients keep the server while the socket is down) and ends with unpairing.
     */
    @Volatile
    private var activeConfig: ConnectionConfig? = null

    /**
     * X1-B (HQ10-03): the app's only challenge mint point. The chat socket gets the
     * unqueued lane; the connect-time REST (menu, stt-config, stop-notice) gets the
     * leased one, so a connect stops paying a separate `GET /challenge` in front of
     * every signed request and cannot stack a burst against the per-IP bucket that
     * the handshake also spends from.
     */
    private val challenges = com.karga.android.net.ChallengeBroker(
        scope = scope,
        log = { android.util.Log.d(TAG, it) },
    )

    /** The sidecar's signed REST passthrough: Hermes' memory status for the Memory tab, read only (K84). */
    private val hermesMemoryHttp = com.karga.android.net.HermesMemoryHttp(config = { activeConfig ?: ConnectionConfig() }, key = key)

    /**
     * BL-11: the messages Hermes is not known to have, in one file of this phone. What an older version kept in the
     * preferences for its chats is part of the file's first load, once, under the server paired at that moment.
     */
    private val messageOutbox by lazy {
        com.karga.android.net.FileMessageOutbox.from(
            appContext.noBackupFilesDir,
            legacy = KeptInPreferences(appContext.getSharedPreferences(com.karga.android.ui.karga.chat.KARGA_CHAT_PREFS, Context.MODE_PRIVATE), server = { activeConfig?.host.orEmpty() }),
        )
    }

    /**
     * N11.5 (6.x): agent media — the delivery engine over the M1/M2 client
     * (claim + stream through the sidecar, docs/contracts/media.md). The
     * byte cache is keyed (session, path) under cache/agent-media/.
     */
    val mediaDelivery: com.karga.android.domain.MediaDelivery by lazy {
        val dir = java.io.File(appContext.cacheDir, "agent-media").apply { mkdirs() }
        com.karga.android.domain.MediaDelivery(
            gateway = com.karga.android.ui.media.SidecarMediaGateway(
                com.karga.android.net.MediaClient(config = { activeConfig ?: ConnectionConfig() }, key = key),
            ),
            cacheFile = { key -> java.io.File(dir, key) },
        ).also { attachMediaLog() }
    }

    /**
     * N18-C: the media record — every claim/fetch/install outcome goes BOTH
     * to logcat (tag KargaMedia) AND into the N14 in-app push log, one
     * content-free line: time, kind, status (never a path). Same one-call,
     * two-traces shape as logWake; a log failure never breaks the delivery.
     */
    private fun attachMediaLog() {
        com.karga.android.domain.MediaLog.attach { kind, status, detail ->
            android.util.Log.i(
                com.karga.android.domain.MediaLog.TAG,
                "$kind $status" + if (detail.isEmpty()) "" else " — $detail",
            )
            runCatching {
                pushLog.append(
                    com.karga.android.notify.PushLogEntry(
                        System.currentTimeMillis(), kind, status, detail,
                    ),
                )
            }.onFailure { android.util.Log.w(com.karga.android.domain.MediaLog.TAG, "media log write failed: ${it.message}") }
        }
    }

    /** B0: STT endpoint+token delivery — `GET /v1/stt/config` from the sidecar itself. */
    private val sttConfigHttp = com.karga.android.net.SttConfigHttp(
        config = { activeConfig ?: ConnectionConfig() },
        key = key,
        fetchChallenge = challenges.rest,
    )

    /** F25.05: what the server reports about its speech. */
    suspend fun dictationInfo(): com.karga.android.ui.karga.chat.DictationInfo? {
        val current = configStore.stt.first()
        return com.karga.android.stt.DictationInfoHttp({ current }).fetch()
    }

    /** F25.05 "Test speech": the server's speech engine answers now (`GET <dictation base>/health`). */
    suspend fun testSpeech(): Boolean {
        val current = configStore.stt.first()
        val http = okhttp3.OkHttpClient.Builder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
        return runCatching { com.karga.android.stt.SttHealthProbe({ current }, http).confirmReady() }.getOrDefault(false)
    }

    /** Work that must outlive a screen (file downloads). */
    val backgroundScope: CoroutineScope get() = scope

    /** Flow 27: every server this phone paired with; the current one is [configStore]'s config. */
    val pairedServers = com.karga.android.net.PairedServersStore(appContext)

    /** Flow 27: the phones on a server and "Unpair this phone", against any paired server. */
    private val devicesHttp = com.karga.android.net.DevicesHttp(key = key, fetchChallenge = challenges.rest)

    /**
     * Bots (Flows 37–43, karga-dev #15): the bots of the server the app is on, from its `/health`, this phone's
     * choices about them (D5), and the bot on screen, which every frame names.
     */
    val bots = com.karga.android.net.BotsController(
        scope = scope,
        store = com.karga.android.net.SharedPrefsBotChoicesStore(appContext),
        health = { devicesHttp.health(it) },
    )

    /** Attention across bots (F38–F39): what each bot's sessions are doing, as the socket says. */
    val botMarks = com.karga.android.net.BotMarks()

    /** The bot a session belongs to: the one the phone learned, else the default bot. */
    fun botOfSession(sessionId: String?): String =
        bots.routing.botOf(sessionId) ?: bots.roster.value?.defaultName ?: gatewayProfile.value

    /** F42: the bot a notice names (none on a server with one bot) and the per-bot mute (D4). */
    val botNotices: com.karga.android.notify.BotNotices = object : com.karga.android.notify.BotNotices {
        override fun botFor(sessionId: String?): String? =
            if (bots.roster.value?.several == true) botOfSession(sessionId) else null
        override fun isMuted(bot: String): Boolean = bots.isMuted(bot)
        override fun storedOf(sessionId: String): String = bots.routing.storedOf(sessionId)
    }

    /** The default bot's name: the server's word, else the profile stored at pairing. */
    fun defaultBotName(): String = bots.roster.value?.defaultName ?: gatewayProfile.value

    /** F27.02: the phones paired with [server], this phone first. */
    /** The phones on [server], this phone first. */
    suspend fun devicesOn(server: com.karga.android.net.PairedServer): List<com.karga.android.net.PairedDevice> =
        devicesHttp.list(server.asConfig())

    /** K68: the Hermes profile [server] names in its health route; null when it cannot be reached or does not say. */
    suspend fun ownProfileOn(server: com.karga.android.net.PairedServer): String? = devicesHttp.ownProfile(server.asConfig())

    /** F27.04: makes [server] the current one. The config change reconnects; its chats and settings come from it. */
    suspend fun switchTo(server: com.karga.android.net.PairedServer) {
        configStore.save(server.host, server.port, server.deviceName, profile = server.profile)
    }

    /**
     * F27.03: revokes this phone's key on [server] and forgets it here. Unpairing the current server moves to the
     * next paired one, or back to pairing when it was the last. False when the server did not confirm.
     */
    suspend fun unpairThisPhone(server: com.karga.android.net.PairedServer): Boolean {
        if (!devicesHttp.unpairSelf(server.asConfig())) return false
        pairedServers.forget(server)
        // BL-11: the messages kept for that server go with its pairing
        messageOutbox.removeServer(server.host)
        val current = configStore.current()
        if (current != null && current.host == server.host && current.port == server.port) {
            val next = pairedServers.servers.first().firstOrNull()
            if (next != null) {
                switchTo(next)
            } else {
                owner.park()
                activeConfig = null
                configStore.clear()
            }
        }
        return true
    }

    /** K44: the server's notification choice and its test wake — `GET|POST /v1/notifications[/test]`. */
    private val notificationsHttp = com.karga.android.net.NotificationsHttp(
        config = { activeConfig ?: ConnectionConfig() },
        key = key,
        fetchChallenge = challenges.rest,
    )

    /** B1: Telegram's Stop-notice copy from the INSTALLED Hermes — `GET /v1/locale/stop-notice`
     *  from the sidecar, like B0's stt-config, so the strings follow Hermes
     *  updates. Bundled copy until the server answers; transport failures
     *  keep the last good value. */
    private val stopNoticeHttp = com.karga.android.net.StopNoticeHttp(
        config = { activeConfig ?: ConnectionConfig() },
        key = key,
        fetchChallenge = challenges.rest,
    )

    /** C1: Telegram's command menu from the INSTALLED Hermes — `GET /v1/commands/menu`,
     *  built by Hermes' own telegram_menu_commands in the sidecar. Handed to the
     *  conversation ViewModel; a failed fetch leaves the catalog menu in place. */
    val telegramMenu: com.karga.android.domain.TelegramMenuSource =
        com.karga.android.net.CommandsMenuHttp(
            config = { activeConfig ?: ConnectionConfig() },
            key = key,
            fetchChallenge = challenges.rest,
        )

    /**
     * C3: the command menu, runtime-scoped — cached on disk, refreshed on config /
     * online transitions / stale foreground, forced after /update, never silently
     * empty. ViewModels only render its snapshot; no fetch lives in a session.
     */
    val commandMenu = com.karga.android.net.CommandMenuRepository(
        scope = scope,
        source = telegramMenu,
        store = com.karga.android.net.FileCommandMenuStore.fromContext(appContext),
        log = { android.util.Log.i(TAG, it) },
    ).also { repo ->
        // a stale (> 5 min) or missing snapshot refreshes when V comes back
        foregroundTracker.onForegroundGained { repo.noteForeground() }
        // every client-online transition (applyConfig, reconnect) is a fetch moment
        scope.launch {
            _clients.collect { if (it != null) repo.noteOnline() }
        }
    }

    /**
     * E1 — the cron channel (the canonical `Bot Chat` session): adopt-or-create on
     * every Online transport, kept resumed beside the chat V is viewing, deliveries
     * routed to store/unread/banner/notification. D2 and the ViewModel consume it.
     * The poster resolves through the coordinator the Application installs right
     * after construction (nullable = still-unset is fine: deliveries before then
     * re-route on the next bind).
     */
    val cronChannel: com.karga.android.net.CronChannelController =
        com.karga.android.net.CronChannelController(
            scope = scope,
            gateway = { _clients.value?.let { client -> com.karga.android.net.GatewayCronGateway(client) } },
            history = com.karga.android.net.DataStoreChatHistoryStore.fromContext(appContext),
            // the cron channel is the default bot's Bot Chat; its name is the server's when it said one (K79)
            profile = { defaultBotName() },
            poster = { notice ->
                notificationCoordinator?.postCronDelivery(notice)
                cronNoticePosted() // §5b: the cron lane's notification is a wake's content
            },
            appInForeground = { foregroundTracker.isForeground },
            log = { android.util.Log.i(TAG, it) },
        ).also { controller ->
            // E2: the foreground transition re-checks the stored transcript immediately —
            // CLI-fallback deliveries that landed while V was away surface on return.
            foregroundTracker.onForegroundGained { controller.onAppForegrounded() }
            // a Bot Chat turn the watch finds running is vouched for: the TURN hold keeps the socket for it
            controller.onTurnState = { running, runtimeId -> cronTurnState(running, runtimeId) }
            scope.launch {
                // E1 one-time migration: purge the local history cache (kept: pairing,
                // device key, STT config, settings) BEFORE anything reads it back.
                runCatching {
                    com.karga.android.net.HistoryCleanup.runOnce(
                        history = com.karga.android.net.DataStoreChatHistoryStore.fromContext(appContext),
                        sessionStore = com.karga.android.net.DataStoreSessionStore.fromContext(appContext),
                        // V1: the sent-image folder dies with the history rows it belongs to
                        images = com.karga.android.net.FileSentImageStore.fromContext(appContext),
                        log = { android.util.Log.i(TAG, it) },
                    )
                }
                controller.attach(_clients)
            }
        }

    /** The Stop-notice strings the conversation renders (BUNDLED until the server answers). */
    val stopNotices = kotlinx.coroutines.flow.MutableStateFlow(com.karga.android.domain.StopNotice.Strings.BUNDLED)

    /** The base64 ed25519 public key pasted into `karga pair <name>`. */
    val devicePublicKey: String get() = key.publicKeyBase64

    /** The signer itself — QR pairing signs locally (A13). */
    val deviceSigner: DeviceKeySigner get() = key

    /** Short sha256 fingerprint of the raw pubkey, grouped for eyeball comparison. */
    val deviceFingerprint: String
        get() {
            val pub = key.publicKeyBase64
            if (pub.isBlank()) return "UNAVAILABLE"
            return MessageDigest.getInstance("SHA-256")
                .digest(java.util.Base64.getDecoder().decode(pub))
                .take(8)
                .joinToString("") { "%02X".format(it) }
                .chunked(4)
                .joinToString(" ")
        }

    /** Signs a pairing nonce exactly like the handshake domain: "karga-hs1" || nonce. */
    fun signPairingNonce(nonce: String): String =
        java.util.Base64.getEncoder().encodeToString(
            key.sign(("karga-hs1" + nonce.trim()).encodeToByteArray()),
        )

    /** Gateway profile for session.create (identity ask): the profile
     *  carries soul/memories/skills. Live from the config store so pairing
     *  can retarget it without a restart. */
    val gatewayProfile: kotlinx.coroutines.flow.StateFlow<String> =
        kotlinx.coroutines.flow.MutableStateFlow(
            com.karga.android.net.ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
        ).also { latest ->
            scope.launch { configStore.profile.collect { latest.value = it } }
        }

    val voice: com.karga.android.stt.SttController by lazy {
        val latestStt = kotlinx.coroutines.flow.MutableStateFlow(com.karga.android.net.SttSettings())
        scope.launch { configStore.stt.collect { latestStt.value = it } }
        // R5a: capture failures (read errors, handler catches) reach the
        // controller as errors → visible Failed state, never a crash
        val micCapture = com.karga.android.audio.AudioRecordCapture(appContext, scope)
        com.karga.android.stt.SttController(
            capture = micCapture,
            // A6b: per-utterance engine selection — HttpSttEngine against
            // the B9 contract when configured. B0: unconfigured is an error
            // state, never a silent stub; readiness drives mic availability.
            // K75: under Auto, every take also carries the phone's locale as a hint.
            engine = com.karga.android.stt.SettingsBackedEngine(
                languageHint = { com.karga.android.stt.systemLanguageHint() },
            ) { latestStt.value },
            scope = scope,
            hasMicrophonePermission = {
                appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            },
            engineReadiness = latestStt.map { it.isEnabled },
            captureErrors = micCapture.errors,
        )
    }

    /**
     * karga #29: the app back in the foreground, as the chat port hears it. MainActivity.onStart tells the tracker, the
     * tracker tells its listeners; each return asks the open chat what the server holds now (GatewayChatPort).
     */
    private val foregroundReturns = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1).also { returns ->
        foregroundTracker.onForegroundGained { returns.tryEmit(Unit) }
    }

    /** The Karga chat host (todo #82): the real speech controller and the stored speech settings. */
    internal val karga: com.karga.android.ui.karga.chat.KargaLiveChat by lazy {
        val latestStt = kotlinx.coroutines.flow.MutableStateFlow(com.karga.android.net.SttSettings())
        scope.launch { configStore.stt.collect { latestStt.value = it } }
        // BL-06: the chat's one scope, the main thread's, a child of the runtime's: the controller, the dictation host
        // and the port change the chat's state there only. Everything else here keeps the runtime's scope.
        val chat = com.karga.android.ui.karga.chat.chatScope(scope)
        val onOwnThread = com.karga.android.ui.karga.chat.chatOnMainThread()
        com.karga.android.ui.karga.chat.KargaLiveChat(
            scope = chat,
            voice = voice,
            settings = { latestStt.value },
            // karga-dev #19: the launch speech check starts once this phone holds speech settings, which a phone
            // paired a moment ago receives seconds after its first chat opens
            settingsArrived = { configStore.stt.first { it.isEnabled } },
            onOwnThread = onOwnThread,
            port = com.karga.android.ui.karga.chat.GatewayChatPort(
                clients = _clients,
                sessions = com.karga.android.net.DataStoreSessionStore.fromContext(appContext),
                readMemory = { hermesMemoryHttp.readMemory() },
                pins = com.karga.android.net.ChatPinsHttp(config = { activeConfig ?: ConnectionConfig() }, key = key),
                scope = chat,
                // BL-06: no large answer is parsed on the chat's thread
                compute = kotlinx.coroutines.Dispatchers.Default,
                onOwnThread = onOwnThread,
                // F19.05: the pictures sent with a message, kept by its row so the reopened chat shows them again
                sentPictures = com.karga.android.net.FileSentImageStore.fromContext(appContext),
                profile = { bots.activeName() ?: gatewayProfile.value },
                onDefaultBot = { bots.activeName().let { it == null || it == bots.roster.value?.defaultName } },
                // karga #29: back in the app, the open chat is asked what the server holds now, socket up or not
                returns = foregroundReturns,
                // BL-30: when the port has settled the chat on screen, for the screen's `return` line
                settled = paint::settled,
                // BL-11: a message is sent once: what waits or went without an answer is kept here and sent again under its id
                outbox = messageOutbox,
                server = { activeConfig?.host.orEmpty() },
            ).also { port ->
                chatPort = port
                // A5: the chat last open in each bot is where a switch back opens
                scope.launch {
                    port.openStoredChat.collect { stored ->
                        openChatMirror.value = stored
                        if (bots.roster.value != null) bots.rememberChat(bots.activeName() ?: defaultBotName(), stored)
                        if (stored != null) botMarks.chatOpened(setOf(stored))
                    }
                }
            },
        ).also { live -> live.chat.opensTold = paint::told }
    }

    /** The chat on screen's stored id, as the port last said: the bots' view follows it. */
    private val openChatMirror = MutableStateFlow<String?>(null)

    /** Flows 37–43: the bots as the chat screens see them. */
    internal val botsPort: com.karga.android.ui.karga.chat.KargaBotsPort by lazy {
        com.karga.android.ui.karga.chat.LiveBotsPort(
            scope = scope,
            controller = bots,
            marks = botMarks,
            server = kotlinx.coroutines.flow.MutableStateFlow("").also { name ->
                scope.launch { configStore.config.collect { name.value = it?.host.orEmpty() } }
            },
            fallbackProfile = { gatewayProfile.value },
            onScreen = { chatPort?.onScreenIds().orEmpty() },
            openChat = openChatMirror,
        )
    }

    /**
     * BL-14: the chat a tapped notice opens, from the tap until the route takes it; null once taken or dropped. The newest
     * tap wins. It is kept here, not on an intent, so a cold start keeps it until the roster and the route are there.
     */
    private val _noticeOpen = MutableStateFlow<com.karga.android.notify.NoticeOpen?>(null)
    val noticeOpen: StateFlow<com.karga.android.notify.NoticeOpen?> = _noticeOpen.asStateFlow()

    /** BL-14: a notice was tapped; its request waits here until it can be carried out. */
    fun requestNoticeOpen(open: com.karga.android.notify.NoticeOpen) {
        _noticeOpen.value = open
    }

    /** BL-14: the route took [open], or dropped it. A request replaced by a newer tap is not this one and stays. */
    fun noticeOpened(open: com.karga.android.notify.NoticeOpen) {
        _noticeOpen.compareAndSet(open, null)
    }

    /** The live chat's port, once the chat exists: the marks leave out the chat on screen (A4). */
    @Volatile internal var chatPort: com.karga.android.ui.karga.chat.GatewayChatPort? = null
        private set

    /** The demo (K58): the same chat screens over a ready-made conversation, with no server. Built the first time it is entered. */
    internal val demo: com.karga.android.ui.karga.demo.DemoChat by lazy {
        com.karga.android.ui.karga.demo.DemoChat(scope = scope, voice = voice, cacheDir = appContext.cacheDir, onOwnThread = com.karga.android.ui.karga.chat.chatOnMainThread())
    }

    // ── N14 (R4c): push-wake — delivery mode, register, the hold machine ──

    /** The wake/hold machine (R4c §1) — pure; the matrix is JVM-proven (PushWakeMachineTest). */
    private val wakeMachine = com.karga.android.notify.PushWakeMachine()

    /** N14.1 (R4f §5): the content-free push log — last 50 wake events, survives process death. */
    val pushLog: com.karga.android.notify.PushLogStore =
        com.karga.android.notify.FilePushLogStore(java.io.File(appContext.filesDir, "push-log.tsv"))

    /** N14.2: per-session high-water marks — what a wake's `session.list` compares against. */
    private val wakeMarks: com.karga.android.notify.WakeMarksStore =
        com.karga.android.notify.SharedPrefsWakeMarksStore(appContext)

    /** N14.2: the most recent wake's trigger — the generic notice logs its reason with it. */
    private var lastWakeTrigger: com.karga.android.notify.WakeTrigger? = null

    /** N14.2: how the last digest ended — the §5b generic notice's push-log entry says why. */
    private var lastDigestNote: String = "digest not run"

    /** N14: signed `/v1/push/register|unregister` over the `?for=push` nonce pool (contract §2). */
    private val pushHttp = com.karga.android.net.PushRegisterHttp(
        config = { activeConfig ?: ConnectionConfig() },
        key = key,
    )

    /** N14: token bootstrap → register on every Online until a 200 → Settings mode + fallback scheduling. */
    val pushController = com.karga.android.net.PushController(
        scope = scope,
        store = com.karga.android.net.SharedPrefsPushTokenStore(appContext),
        bootstrap = com.karga.android.notify.AndroidFirebaseBootstrap(),
        http = { if (activeConfig?.isConfigured == true) pushHttp else null },
        fallbackScheduler = { schedule ->
            if (schedule) com.karga.android.net.FallbackSync.schedule(appContext)
            else com.karga.android.net.FallbackSync.cancel(appContext)
        },
        log = { android.util.Log.i(TAG, it) },
        // K44: a Time-based server's own interval, or no periodic check.
        periodicScheduler = { minutes ->
            if (minutes == null) com.karga.android.net.FallbackSync.cancel(appContext)
            else com.karga.android.net.FallbackSync.schedule(appContext, minutes)
        },
    )

    /** What the Settings "Delivery" row shows: Push / Fallback + reason — visible, never silent. */
    val delivery: kotlinx.coroutines.flow.StateFlow<com.karga.android.net.DeliveryMode>
        get() = pushController.mode

    /** K44: the paired server's notification choice as last answered; null until it answers. */
    val serverNotifications: kotlinx.coroutines.flow.StateFlow<com.karga.android.net.ServerNotifications?>
        get() = pushController.server

    /** K44: how many test wakes (F30.16) this process has received. */
    private val _testNotifications = MutableStateFlow(0L)
    val testNotifications: StateFlow<Long> = _testNotifications.asStateFlow()

    /** K44 (F30.16): the server's test wake reached this phone. */
    fun onTestNotification() {
        _testNotifications.value = _testNotifications.value + 1L
    }

    /** K44 (F30.15): asks the server for one test wake. Its "accepted" is Google taking it, never this phone's receipt. */
    suspend fun sendTestNotification(): com.karga.android.net.NotificationsHttp.TestResult = try {
        notificationsHttp.sendTest()
    } catch (e: Exception) {
        com.karga.android.net.NotificationsHttp.TestResult.Refused(0, e.message ?: "")
    }

    /** K44 (F30.14): the phone asks its server to register it again. */
    fun registerThisPhoneAgain() = pushController.registerAgain()

    /**
     * N14 (R4c) + K53: the background hold — the machine, the service, the park and the §5b notice behind one
     * arbiter. Pure ([BackgroundHold] is JVM-proven); these are the production ports. The runtime is the service's
     * one writer: every background start and stop goes through the hold, so the service runs exactly while a
     * legitimate hold does.
     */
    private val hold = BackgroundHold(
        machine = wakeMachine,
        isForeground = { foregroundTracker.isForeground },
        service = object : ForegroundServicePort {
            override fun start() = ConnectionForegroundService.start(appContext)
            override fun stop() = ConnectionForegroundService.stop(appContext)
        },
        park = ::parkClient,
        postGenericNotice = ::postGenericNotice,
        onServiceStartRefused = { refused ->
            android.util.Log.w(TAG, "N14 FGS start rejected: ${refused.message}")
            logWake(lastWakeTrigger ?: com.karga.android.notify.WakeTrigger.DOORBELL, "fgs-rejected", refused.javaClass.simpleName)
        },
        onServiceRestartWake = {
            android.util.Log.i(TAG, "N14: service started with no hold — treating as a wake")
            onPushWake(com.karga.android.notify.WakeTrigger.SERVICE_RESTART)
        },
        scope = scope,
    )

    // ── PF3-2 (docs/briefs/PF3-2-quiet-tick.md): the quiet tick ──

    /** True while a quiet-eligible wake's connect/digest is in flight — syncConnectRest's stt leg defers to the settle. */
    @Volatile private var quietWakeInFlight = false

    /** True when the quiet wake's own Online transition fired (only then may the settle fetch stt — today fetches ride Online transitions only). */
    @Volatile private var quietWakeOnlineSeen = false

    /**
     * PF3-2: the quiet window for stt-config on clean fallback ticks — the
     * stop-notice TTL pattern ([com.karga.android.net.FetchTtl]). Foreground
     * and doorbell connects NEVER consult it (stt-config runs on every Online
     * there, exactly as before); a clean tick inside the window pays nothing,
     * an expired one re-pays, and any definitive fetch (either path) re-arms it.
     */
    private val sttQuietTtl = com.karga.android.net.FetchTtl(
        ttlMs = com.karga.android.notify.QuietTickPolicy.STT_QUIET_TTL_MS,
    )

    /** PF3-2: how a wake's digest ended — drives the quiet settle ([settleQuietStt]). */
    private enum class QuietDigestOutcome { CLEAN, FOREIGN, NOTIFIED, FAILED }

    /** PF3-2: the digest's answer to the quiet lane — the outcome plus the shared cron row from its ONE listing. */
    private data class WakeDigestRun(
        val outcome: QuietDigestOutcome,
        val cronRow: com.karga.android.net.CronWatchRow?,
    )

    init {
        // K44: the server's last answer is read first (in the Online collector
        // below); its choice decides what starts here. N14's build-time
        // Firebase init, token fetch and fallback schedule apply only while
        // no server has answered.
        // The hold machine's feeds: turns (message.start..terminal), prompts,
        // and Online transitions (register per contract §2.2 (a)).
        scope.launch {
            _clients.flatMapLatest { it?.events ?: emptyFlow() }.collect { frame ->
                hold.onGatewayEvent(frame.frame.params.type, frame.frame.params.sessionId)
            }
        }
        scope.launch {
            _clients.flatMapLatest { it?.prompts ?: emptyFlow() }.collect { prompt -> hold.onPrompt(prompt) }
        }
        // F38–F39: the marks across bots, from the same socket
        scope.launch {
            _clients.flatMapLatest { it?.events ?: emptyFlow() }.collect { frame ->
                val sid = frame.frame.params.sessionId ?: return@collect
                when (frame.frame.params.type) {
                    com.karga.android.contract.generated.GatewayEvents.MESSAGE_START -> botMarks.turnStarted(botOfSession(sid), sid)
                    com.karga.android.contract.generated.GatewayEvents.MESSAGE_COMPLETE -> {
                        val onScreen = chatPort?.onScreenIds().orEmpty()
                        botMarks.turnEnded(botOfSession(sid), sid, onScreen = sid in onScreen || bots.routing.storedOf(sid) in onScreen)
                    }
                }
            }
        }
        scope.launch {
            _clients.flatMapLatest { it?.prompts ?: emptyFlow() }.collect { prompt ->
                when (prompt) {
                    is com.karga.android.net.AgentPrompt.Active -> {
                        val sid = prompt.sessionId ?: return@collect
                        if (prompt !is com.karga.android.net.AgentPrompt.Generic) botMarks.asked(botOfSession(sid), sid, prompt.srqId)
                    }
                    is com.karga.android.net.AgentPrompt.Cancelled -> botMarks.answered(prompt.srqId)
                }
            }
        }
        scope.launch {
            pushController.bootstrap(appContext, configStore.notifications.first())
            _clients.flatMapLatest { it?.status ?: emptyFlow() }.collect { status ->
                if (status is TransportStatus.Online) pushController.onGatewayOnline()
            }
        }
        // K44 (F30.14): a read that raced the first registration can say "not registered"; read again once accepted.
        scope.launch { pushController.registered.collect { if (pushController.server.value != null) fetchNotifications() } }
        // unpair → best-effort unregister (contract §2.3)
        scope.launch {
            configStore.config.collect { if (it == null) pushController.onUnpaired() }
        }
        // R4c §1 row 1: foreground always has its socket; a parked client returns now.
        foregroundTracker.onForegroundGained {
            hold.onForegroundGained()
            if (_clients.value == null) {
                scope.launch {
                    val config = activeConfig ?: configStore.current() ?: return@launch
                    applyConfig(config)
                }
            }
        }
    }

    /** Applies a saved config (idempotent for the same values): the client serving it stays, any other is replaced. */
    fun applyConfig(config: ConnectionConfig) {
        if (!config.isConfigured) return
        owner.serve(config, ::buildClient)
    }

    /**
     * The client for [config], built inside the owner's transition: a fresh timing per build (FX1-8: the
     * transport's and the client's phases feed one line), its own transport on the runtime's key and broker.
     */
    private fun buildClient(config: ConnectionConfig): GatewayClient {
        connectTiming = com.karga.android.net.ConnectTiming()
        connectAwaitingPaint = false
        connectPainted = false
        val transport = OkHttpTransport(config, key, challenges.handshake, onPhase = connectTiming::mark)
        val client = GatewayClient(
            transport = transport,
            watermarks = DataStoreWatermarks.fromContext(appContext),
            config = config,
            scope = scope,
            // N8: quiet background — network-aware reconnect (P3) and
            // foreground-aware heartbeat/backoff (P1), both fed by the
            // existing ForegroundTracker (no second lifecycle observer).
            network = networkMonitor,
            isForeground = { foregroundTracker.isForeground },
            onForegroundGained = foregroundTracker::onForegroundGained,
            onPhase = connectTiming::mark,
            routing = bots.routing,
            // BL-06: a resume's rows, a listing or a replay is read off the caller's thread, the chat's when the port asks
            compute = kotlinx.coroutines.Dispatchers.Default,
        )
        botMarks.reset()
        activeConfig = config
        // C3: the runtime now has a config — the menu route is fetchable
        commandMenu.noteConfigured()
        return client
    }

    /** A started, published client: the connect-REST driver and the VxConnect line watch it from here. */
    private fun onClientStarted(client: GatewayClient) {
        syncConnectRest(client)
        // FX1-8 + X1-D: arm the VxConnect line. It logs a line at every milestone
        // that adds something — online, cache paint, seed paint — and one when a
        // connect dies before painting (HQ10-08: an unpainted connect was silent).
        connectTiming.anchor("tap", tapElapsedMs())
        statusWatchers.watch(client) { status ->
            when {
                status is com.karga.android.net.TransportStatus.Online -> {
                    logConnect("online")
                    // BL-30: a chat already on screen is painted at once; one still coming marks the line when it is drawn
                    if (paint.onScreen()) markPaint("paint")
                    com.karga.android.net.FallbackHalt.mark(appContext, halted = false)
                }
                status is com.karga.android.net.TransportStatus.Connecting -> {
                    endConnectLine("retry") // a previous attempt ended without painting
                    connectTiming.reset()
                    connectTiming.anchor("tap", tapElapsedMs())
                }
                status is com.karga.android.net.TransportStatus.Halted -> {
                    endConnectLine("halted")
                    com.karga.android.net.FallbackHalt.mark(appContext, halted = true)
                }
                status is com.karga.android.net.TransportStatus.Stopped -> endConnectLine("stopped")
            }
        }
    }

    /** N16 P4 (R4e C4): HALT revival — rebuild the client from the active
     *  config, bypassing the same-config early return. HALT is terminal and
     *  kick-blind by design; only this explicit retry starts it again. */
    fun retryConnection() {
        val config = activeConfig ?: return
        owner.ensureLive(config, ::buildClient)
    }

    /**
     * N16 P3 (R4e C2): the client starts the moment a usable config exists
     * — no UI, no composition. N14 (R4c §1) gates it: a backgrounded idle
     * process parks instead — the foreground transition or a wake starts
     * the client when delivery actually needs the socket.
     */
    fun startWhenConfigured() {
        // Flow 27: every configured server joins the paired list, including the one paired before the list existed.
        scope.launch {
            kotlinx.coroutines.flow.combine(configStore.config, configStore.profile) { c, p -> c?.let { it to p } }
                .collect { pair ->
                    val (c, p) = pair ?: return@collect
                    pairedServers.remember(com.karga.android.net.PairedServer(c.host, c.port, c.deviceName, p))
                }
        }
        scope.launch { configStore.config.collect { bots.onServer(it) } }
        scope.launch {
            launchClientWhenConfigured(configStore.config, ::applyConfig) {
                foregroundTracker.isForeground || hold.isHeld()
            }
        }
    }

    /**
     * FX1-4 (AUD1 F5): stop-notice strings TTL — locale text cannot change
     * between reconnects; one fetch per window heals locale updates without
     * re-paying challenge+GET on every Online (41 sessions/day in the journal).
     */
    private val stopNoticeTtl = com.karga.android.net.FetchTtl(ttlMs = 5 * 60_000L)

    /**
     * PF1-3b: the stop-notice validator — held IN MEMORY beside the body it
     * validates (`stopNotices`), per PROTOCOL.md's "store the body together
     * with its ETag". A disk ETag without the disk strings it names would be
     * a validator for a representation we do not hold: after process death
     * the first fetch goes out bare (a 200, exactly today) and re-pairs body
     * and tag. A 404 clears it; a 200 replaces it.
     */
    @Volatile private var stopNoticeEtag: String? = null

    /**
     * FX1-4 (AUD1 F5): the connect-time REST pulls (stt-config, stop-notice,
     * command menu) run CONCURRENTLY off the UI path, each self-gated:
     * stt-config on every Online (a token rotation heals at the next
     * reconnect — B0), stop-notice and menu TTL-gated. The old shape paid
     * 3 challenge+GET round trips per connect, serialized behind per-client
     * collectors; the challenge burst is shared with the WS handshake.
     *
     * PF3-2: on a quiet-eligible wake (fallback tick / service restart) the
     * stt-config leg is DEFERRED past the digest — a clean tick inside the
     * quiet window pays nothing for it, everything else pays as today via
     * [settleQuietStt]. Stop-notice and menu keep their own FX1-4/PF1-3
     * gates at Online on every wake.
     */
    private fun syncConnectRest(client: GatewayClient) {
        statusWatchers.watch(client) { status ->
            if (status is com.karga.android.net.TransportStatus.Online) {
                    val quiet = quietWakeInFlight // PF3-2
                    if (quiet) quietWakeOnlineSeen = true
                    // X1-B: pay for this burst from the connect's own challenge moment —
                    // the nonces these three are about to spend are minted here, once,
                    // off the critical path, instead of one GET /challenge per request.
                    activeConfig?.let { cfg ->
                        val due = (if (quiet) 0 else 2) + // stt-config and notifications: deferred on a quiet wake, else every Online
                            (if (stopNoticeTtl.shouldFetch()) 1 else 0) +
                            (if (commandMenu.onlineDue()) 1 else 0)
                        challenges.prefetch(cfg.challengeUrl, due)
                    }
                    if (!quiet) {
                        scope.launch { fetchSttConfig() }
                        scope.launch { fetchNotifications() }
                    }
                    scope.launch {
                        if (!stopNoticeTtl.shouldFetch()) return@launch
                        try {
                            when (
                                val fetched = stopNoticeHttp.fetchValidated(stopNoticeEtag)
                            ) {
                                is com.karga.android.net.StopNoticeFetch.NotModified -> {
                                    // PF1-3b: the held strings are current — keep them
                                    // (no re-parse, no state churn); the window is served.
                                    stopNoticeTtl.markFetched()
                                    android.util.Log.i(TAG, "stop-notice not modified (304) — keeping current strings")
                                }
                                is com.karga.android.net.StopNoticeFetch.Fresh -> {
                                    if (fetched.strings != null) {
                                        stopNotices.value = fetched.strings
                                        stopNoticeEtag = fetched.etag
                                        stopNoticeTtl.markFetched()
                                        android.util.Log.i(TAG, "stop-notice strings stored from server")
                                    } else {
                                        // 404: the validator no longer names anything
                                        stopNoticeEtag = null
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            android.util.Log.w(TAG, "stop-notice fetch failed: ${e.message}")
                        }
                    }
                    scope.launch { commandMenu.noteOnline() }
                    scope.launch { bots.refresh() }
            }
        }
    }

    /**
     * B0's stt-config fetch-and-store, shared by the unconditional Online leg
     * and the PF3-2 quiet settle. A definitive server answer (config, or STT
     * off) closes the quiet window; a transport failure never does —
     * [com.karga.android.net.FetchTtl]'s own rule, so the next chance retries.
     */
    private suspend fun fetchSttConfig() {
        try {
            val fetched = sttConfigHttp.fetch()
            if (fetched != null) {
                configStore.saveServerStt(fetched.baseUrl, fetched.token)
                sttQuietTtl.markFetched()
                android.util.Log.i(TAG, "stt config stored from server")
            } else {
                configStore.clearServerStt()
                sttQuietTtl.markFetched() // STT-off is a definitive answer, not a failure
                android.util.Log.i(TAG, "stt disabled server-side; cleared stored config")
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "stt config fetch failed: ${e.message}")
        }
    }

    /**
     * F25.02 "Check again": asks the server for its dictation config now, instead of on the next connect.
     * True when this phone can dictate afterwards.
     */
    suspend fun recheckDictation(): Boolean {
        fetchSttConfig()
        return configStore.stt.first().isEnabled
    }

    /**
     * K44: the server's notification choice, read on every Online. A server
     * without the route (404) keeps the delivery it had; a failed read keeps
     * the last answer. Only the mode and the Instant status reach the log.
     */
    private suspend fun fetchNotifications() {
        try {
            val answer = notificationsHttp.fetch() ?: return
            configStore.saveServerNotifications(answer)
            pushController.onServerNotifications(answer)
            android.util.Log.i(
                TAG,
                "notifications from server: ${answer.mode}" + (answer.instant?.let { " · ${it.status}" } ?: ""),
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "notifications fetch failed: ${e.message}")
        }
    }

    /**
     * PF3-2 — the quiet wake's stt settle, after its digest ran: a clean tick
     * serves the window from the last fetch; a wake that found something (or
     * a failed digest, whose Online-time fetch would have run today) pays the
     * fetch regardless, through the broker's lease lane (the quiet connect
     * prefetched no stt nonce — a lease miss mints its own, spaced).
     */
    private fun settleQuietStt(outcome: QuietDigestOutcome) {
        val foundSomething = outcome == QuietDigestOutcome.NOTIFIED || outcome == QuietDigestOutcome.FAILED
        if (!com.karga.android.notify.QuietTickPolicy.sttSettleFetchDue(quietWakeOnlineSeen, foundSomething, sttQuietTtl)) {
            if (quietWakeOnlineSeen) {
                android.util.Log.i(TAG, "PF3-2 quiet tick: stt-config served from the last fetch (window ${com.karga.android.notify.QuietTickPolicy.STT_QUIET_TTL_MS / 60_000} min)")
            }
            return
        }
        scope.launch { fetchSttConfig() }
    }

    /**
     * N14 (R4c §1) + K53: MainActivity.onStop at the backgrounding edge (never on a recreate). The hold
     * evaluates the background state and does what it says: row 2 — nothing runs — parks the client; rows 3/4 —
     * a live turn, a wake's fetch window, a grace — start the foreground service and arm the teardown
     * countdowns. Returns whether the app holds.
     */
    fun onBackgrounded(): Boolean {
        paint.backgrounded()
        return hold.onBackgrounded()
    }

    /** R4c §5b: a wake may never end notification-less — the generic content-free notice stands in when no event
     *  produced one. The push-log entry names the trigger and how the digest ended. */
    private fun postGenericNotice() {
        com.karga.android.notify.WakeNotifier.postGeneric(appContext)
        android.util.Log.i(TAG, "N14 wake: generic notice posted (no event produced a notification)")
        logWake(lastWakeTrigger ?: com.karga.android.notify.WakeTrigger.DOORBELL, "generic", lastDigestNote)
    }

    /**
     * N14 (R4c §5): the wake path entry — the FCM doorbell, the D fallback's
     * 15-min tick, or a sticky service restart. N14.1 (R4f M1): foreground is
     * the LIFECYCLE FACT (the started-activity tracker) passed at the moment
     * of the wake — never machine state — so a process born without a started
     * activity (push cold start, fallback worker, service restart) WAKES.
     * Then: FGS start (the high-priority-FCM / WorkManager background-start
     * exemptions), connect (the client's own connect sequence — epoch check,
     * `session.events.since` replay per stored watermarks, outbox flush), kick
     * the cron watch, arm the teardown countdowns. Every wake-path exit
     * writes a content-free push-log entry (N14.1: never silent again).
     */
    fun onPushWake(trigger: com.karga.android.notify.WakeTrigger) {
        // The server refused this phone and the connection halted: the periodic fallback must not reconnect
        // it every 15 min (each attempt wakes the radio). Opening the app still connects.
        if (com.karga.android.net.FallbackPolicy.skipsWake(trigger, com.karga.android.net.FallbackHalt.isHalted(appContext))) {
            logWake(trigger, "ignored", "halted: open Karga to reconnect")
            return
        }
        lastWakeTrigger = trigger
        when (val outcome = hold.onWake(trigger)) {
            is com.karga.android.notify.WakeOutcome.Opened ->
                android.util.Log.i(TAG, "N14 wake (${trigger.name.lowercase()}): ${outcome.reason}")
            is com.karga.android.notify.WakeOutcome.Ignored -> {
                logWake(trigger, "ignored", outcome.reason)
                return
            }
        }
        // PF3-2: fallback-class wakes take the quiet lane — a nothing-new tick
        // serves stt-config from its window and stands the cron watch down on
        // the digest's own listing; doorbell wakes always pay today's full path.
        val quiet = com.karga.android.notify.QuietTickPolicy.eligible(trigger)
        scope.launch {
            var run = WakeDigestRun(QuietDigestOutcome.FAILED, null)
            if (quiet) {
                quietWakeInFlight = true
                quietWakeOnlineSeen = false
                cronChannel.beginQuietWake() // the Online kick is held until the digest decides
            }
            try {
                ensureClientForWake(trigger)
                run = runWakeDigest(trigger)
                if (!quiet) cronChannel.onWake()
            } finally {
                if (quiet) {
                    quietWakeInFlight = false // a racing reconnect's Online kicks normally from here on
                    cronChannel.endQuietWake(run.cronRow)
                    settleQuietStt(run.outcome)
                }
                hold.onWakeSettled()
            }
        }
    }

    /** The cron lane posted its notification: it serves an open wake (R4c §5b), like any other content would. */
    private fun cronNoticePosted() = hold.onNotified()

    /** The cron watch vouches for a Bot Chat turn no event of reaches the socket (BackgroundHold.onCronTurn). */
    private fun cronTurnState(running: Boolean, runtimeId: String) = hold.onCronTurn(running, runtimeId)

    /** `FirebaseMessagingService.onNewToken` → store + register (contract §2.2 (b)). */
    fun onPushToken(token: String) {
        pushController.onToken(token)
    }

    /** N14: the FGS started while nothing holds — a sticky system restart: fetch once, then park. */
    fun onServiceStarted() = hold.onServiceStarted()

    /**
     * A live/Online or Connecting client serves the wake; anything else is replaced for an immediate attempt
     * (KARGA-LINK: decided by the owner under its lock, from the client it finds there — a wake that read a
     * stale client a moment earlier keeps the one that replaced it since). The line names the generation, so
     * the device log can be read beside karga-core's per-connection counters (K76); never a payload.
     */
    private suspend fun ensureClientForWake(trigger: com.karga.android.notify.WakeTrigger) {
        val config = activeConfig ?: configStore.current() ?: run {
            logWake(trigger, "no-config", "no paired config to connect with")
            return
        }
        val outcome = owner.ensureLive(config, ::buildClient)
        val what = when (outcome) {
            ConnectionOwner.Outcome.KEPT -> "kept"
            ConnectionOwner.Outcome.STARTED, ConnectionOwner.Outcome.REPLACED -> "rebuilt"
            ConnectionOwner.Outcome.PARKED, ConnectionOwner.Outcome.NOTHING -> outcome.name.lowercase()
        }
        val status = owner.current?.status?.value?.javaClass?.simpleName ?: "none"
        android.util.Log.i(TAG, "N14 wake (${trigger.name.lowercase()}): link #${owner.currentGeneration} $what ($status)")
    }

    /**
     * N14.2: on a wake, find what is NEW — `session.list` vs the stored
     * high-water marks; for every chat that grew (or was never seen with
     * messages), fetch the tail (`session.resume`) and post a per-chat
     * message notification: chat title + the latest assistant reply, tap
     * opens that chat. N14.3 (V's 8 Oct decision): only `source=karga`
     * chats notify — foreign growth advances its mark silently. Marks are
     * adopted either way, so the next wake never re-notifies. Nothing new /
     * fetch failure → the §5b generic notice stays armed, and its push-log
     * entry says why. The cron/Bot Chat lane is excluded here — its
     * deliveries post on its own channel, as ever.
     *
     * PF3-2: the listing is taken with `include_hidden` — canonical chats are
     * ALWAYS hidden, so this one listing also feeds the cron watch's quiet
     * stand-down ([WakeDigestRun.cronRow]) instead of a second exact-title
     * lookup per wake; the cron row itself is excluded from news by title
     * (the bind may still be racing on a cold-process wake), and its mark
     * advances silently like any other row's.
     */
    private suspend fun runWakeDigest(trigger: com.karga.android.notify.WakeTrigger): WakeDigestRun {
        val client = _clients.value ?: return WakeDigestRun(QuietDigestOutcome.FAILED, null)
        val online = withTimeoutOrNull(15_000) {
            client.status.first { it is TransportStatus.Online }
        }
        if (online == null) {
            lastDigestNote = "not online within 15 s"
            logWake(trigger, "digest-failed", lastDigestNote)
            return WakeDigestRun(QuietDigestOutcome.FAILED, null)
        }
        // Bots (F42): every served bot's chats, each listed in its own bot; the default bot's alone with one bot
        val roster = bots.roster.value
        val wakeBots: List<String?> = if (roster != null && roster.several) {
            roster.bots.filter { it.served || it.name == roster.defaultName }
                .map { it.name.takeIf { n -> n != roster.defaultName } }
        } else listOf(null)
        val botOfRow = HashMap<String, String?>()
        val rows = runCatching {
            wakeBots.flatMap { bot ->
                val listed = kotlinx.coroutines.withContext(com.karga.android.net.BotPin(bot)) {
                    client.sessionList(SessionListParams(includeHidden = true)).sessions
                }
                listed.forEach { botOfRow[it.id] = bot }
                listed
            }
        }.getOrNull()
        if (rows == null) {
            lastDigestNote = "session.list failed"
            logWake(trigger, "digest-failed", lastDigestNote)
            return WakeDigestRun(QuietDigestOutcome.FAILED, null)
        }
        // the cron lane is the default bot's Bot Chat; another bot's Bot Chat is one more chat to notify (K79)
        val defaultRows = rows.filter { botOfRow[it.id] == null }
        val cronRow = com.karga.android.net.CronChannelPolicy.cronRowOf(defaultRows)
        val cronStored = cronChannel.cronStoredId.value
        val cronTitleIds = defaultRows.filter { it.title == com.karga.android.net.CRON_CHANNEL_TITLE }.map { it.id }.toSet()
        val digest = com.karga.android.notify.WakeDigest.changed(wakeMarks.snapshot(), rows)
        // E1: the cron lane owns its own notifications (PF3-2: by title too — the
        // bind may still be racing on a cold-process wake, cronStored alone is not enough)
        val news = digest.news.filterNot { it.storedId == cronStored || it.storedId in cronTitleIds }
        if (news.isEmpty() && digest.skipped.isEmpty()) {
            wakeMarks.setAll(rows.associate { it.id to it.messageCount }) // baseline / no-growth adopt
            lastDigestNote = if (rows.isEmpty()) "session.list returned nothing" else "no chat grew since the last wake"
            logWake(trigger, "nothing-new", lastDigestNote)
            return WakeDigestRun(QuietDigestOutcome.CLEAN, cronRow)
        }
        if (news.isEmpty()) {
            // N14.3: the growth was ALL non-karga — silent by design (V already
            // heard on Telegram/CLI); the §5b window is served so no generic noise.
            wakeMarks.setAll(rows.associate { it.id to it.messageCount }) // foreign marks advance too — no later burst
            // Not when the growth is the cron lane's: its watch decides inside this window, and holds a
            // still-running turn's notification — nothing was shown, so the must-post guarantee stays armed.
            val cron = com.karga.android.notify.WakeDigest.cronGrew(digest.skipped, cronStored, cronTitleIds)
            if (com.karga.android.notify.WakeDigest.served(emptyList(), digest.skipped, cronStored, cronTitleIds)) hold.onNotified()
            lastDigestNote = digest.skipped.joinToString(", ") { "${it.storedId} (${it.reason})" }
            logWake(trigger, if (cron) "held-cron" else "skipped-foreign", lastDigestNote)
            return WakeDigestRun(QuietDigestOutcome.FOREIGN, cronRow)
        }
        val notified = mutableListOf<String>()
        val skipped = digest.skipped.toMutableList()
        for (n in news) {
            if (notificationCoordinator?.hasPostedMessageFor(n.storedId) == true) {
                // the socket replay already notified this chat — no double. Served at once: a later chat's slow read
                // must not leave the must-post deadline armed
                hold.onNotified()
                notified += n.storedId
                continue
            }
            val rowBot = botOfRow[n.storedId]
            // D4: a muted bot's news is marked in the app and never notified (its mark advances below like any other)
            if (roster?.several == true && bots.isMuted(rowBot ?: roster.defaultName)) {
                skipped += com.karga.android.notify.WakeSkip(n.storedId, "bot muted on this phone", com.karga.android.notify.WakeSkipKind.MUTED)
                continue
            }
            val tail = runCatching {
                kotlinx.coroutines.withContext(com.karga.android.net.BotPin(rowBot)) { client.sessionResume(
                    com.karga.android.contract.generated.SessionResumeParams(
                        sessionId = n.storedId,
                        source = "karga",
                    ),
                ).result.messages }
            }.getOrNull()
            // a chat without an assistant reply is skipped; that there is one is all the notice is told
            if (tail?.let { com.karga.android.notify.WakeDigest.replyOf(it) }.isNullOrBlank()) {
                skipped += com.karga.android.notify.WakeSkip(n.storedId, "no assistant reply text", com.karga.android.notify.WakeSkipKind.NO_REPLY)
                continue
            }
            val botName = rowBot ?: defaultBotName()
            if (botName != bots.activeName() ?: defaultBotName()) botMarks.unreadIn(botName)
            notificationCoordinator?.postWakeMessage(n.storedId, bot = botName.takeIf { roster?.several == true })
            hold.onNotified() // §5b: the window is served with real content, at once
            notified += n.storedId
        }
        // BL-15: one verdict for the wake. A wake that posted nothing is served by what it skipped only when every skip
        // was a choice — another platform's growth, or a muted bot's (D4: the mute is silent, never the vaguer generic
        // notice). The cron lane's growth and a chat without a reply leave it to the generic notice (V4 is open on that).
        if (com.karga.android.notify.WakeDigest.served(notified, skipped, cronStored, cronTitleIds)) hold.onNotified()
        wakeMarks.setAll(rows.associate { it.id to it.messageCount }) // AFTER posting: a mid-wake death re-notifies, never loses
        // N14.3: the push log lists EXACTLY the notified ids, and the skipped ids with reasons.
        val skipLine = if (skipped.isEmpty()) "" else " — skipped: " + skipped.joinToString(", ") { "${it.storedId} (${it.reason})" }
        lastDigestNote = if (notified.isNotEmpty()) {
            "notified ${notified.size} chat(s): ${notified.joinToString(",")}$skipLine"
        } else {
            "growth found but nothing deliverable$skipLine"
        }
        logWake(trigger, if (notified.isNotEmpty()) "notified" else "nothing-new", lastDigestNote)
        return WakeDigestRun(QuietDigestOutcome.NOTIFIED, cronRow) // found-something class: the quiet settle pays the full fetch
    }

    /** N14.1 (R4f §5 + PM 8 Oct): every wake decision BOTH logs (Log.i, tag
     *  ClientRuntime) AND writes the content-free push log — one call, two
     *  traces; a log failure never breaks the wake. The push-log entry and the
     *  logcat line carry the same trigger/outcome/reason triple. */
    private fun logWake(trigger: com.karga.android.notify.WakeTrigger, outcome: String, reason: String) {
        android.util.Log.i(TAG, "N14.1 wake ${trigger.name.lowercase()}: $outcome — $reason")
        runCatching {
            pushLog.append(
                com.karga.android.notify.PushLogEntry(System.currentTimeMillis(), trigger.name, outcome, reason),
            )
        }.onFailure { android.util.Log.w(TAG, "N14.1 push log write failed: ${it.message}") }
    }

    /** FX1-5 (AUD1 F9): when the client was last parked — a foreground return
     *  after a park reconnects immediately (fresh client, attempt 0: no
     *  backoff floor), and the timestamp names how old the cached paint is. */
    @Volatile var lastParkedAtMs: Long = 0L
        private set

    /**
     * FX1-8 (AUD1 instrumentation) + X1-D (HQ10-08): per-connect phase timing.
     * One `VxConnect` logcat line per milestone — `tap → connect → challenge →
     * upgrade(socket) → ready → online → paint-cache → paint-seed`, each with its
     * ms offset from the tap. A connect that dies before anything is on screen
     * still gets its line, flagged `unpainted=true`: HQ10 could not measure what
     * never logged. No timers: lines fire on the status/paint events themselves.
     */
    private var connectTiming = com.karga.android.net.ConnectTiming()

    /** True from the moment a connect could still paint until it paints or dies. */
    @Volatile private var connectAwaitingPaint = false
    @Volatile private var connectPainted = false

    /** When the app last came to the foreground — X1-D's stand-in for the tap. */
    @Volatile private var lastForegroundAtMs = 0L

    /**
     * BL-30: the chat screen's speed, in `VxPaint` lines under [com.karga.android.ui.chat.PaintTiming.TAG]. The one
     * instance of the process: the controller tells it of each chat coming up ([com.karga.android.ui.chat.ChatOpening]),
     * the port of each settling, the activity of the foreground, and the chat route answers its frames. Its frames are
     * also the connect line's [markPaint].
     */
    val paint = com.karga.android.ui.chat.PaintTiming(
        now = android.os.SystemClock::uptimeMillis,
        processStart = android.os.Process.getStartUptimeMillis(),
        line = { android.util.Log.i(com.karga.android.ui.chat.PaintTiming.TAG, it) },
        painted = { markPaint("paint") },
    )

    init {
        foregroundTracker.onForegroundGained {
            lastForegroundAtMs = android.os.SystemClock.uptimeMillis()
            paint.returned()
        }
    }

    /**
     * X1-D: how long ago V opened the app, as far as the app can tell — the more
     * recent of process start and the last foreground transition. On a cold start
     * they are the same event; on a warm one the foreground wins, which is what
     * makes `tap` mean the same thing in both.
     */
    private fun tapElapsedMs(): Long {
        val sinceProcess = android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()
        val sinceForeground =
            if (lastForegroundAtMs > 0L) android.os.SystemClock.uptimeMillis() - lastForegroundAtMs else Long.MAX_VALUE
        return minOf(sinceProcess, sinceForeground)
    }

    /**
     * The paint hook (X1-D), as BL-30 wires it: `paint` is the moment a chat — its transcript or its greeting — is on
     * screen while a connect could still paint. Nothing is marked while none awaits: a mark outside a connect would
     * re-base the next one's line.
     */
    fun markPaint(phase: String) {
        if (!connectAwaitingPaint) return
        connectTiming.mark(phase)
        connectPainted = true
        connectAwaitingPaint = false
        logConnect(phase)
    }

    /** X1-D: log the connect line when it has something new to say. */
    private fun logConnect(reason: String) {
        if (reason == "online") connectAwaitingPaint = true
        val line = connectTiming.nextLine() ?: return
        android.util.Log.i(TAG_CONNECT, "[$reason] $line")
    }

    /** X1-D: a connect ended. If nothing ever painted, say so in the line. */
    private fun endConnectLine(reason: String) {
        if (!connectAwaitingPaint) return
        connectAwaitingPaint = false
        val line = connectTiming.line()
        if (line.isBlank()) return
        android.util.Log.i(TAG_CONNECT, "[$reason] $line" + if (connectPainted) "" else " unpainted=true")
        connectPainted = false
    }

    /**
     * PF3-4 (docs/research/PF3-battery-connection.md): the runtime's two
     * per-client status collectors (VxConnect line below + the connect-REST
     * driver in syncConnectRest) are tracked here and released at the two
     * lifecycle edges — parkClient() and applyConfig's replace — so a parked
     * or replaced client can never stay reachable through a live collector.
     */
    private val statusWatchers = com.karga.android.net.PerClientStatusWatchers(scope)

    /** R4c §1 row 2: background idle — the client stops (terminal), no socket, no timers. The hold forgets
     *  the hold with it ([BackgroundHold] resets the machine and its countdowns once this returns). */
    private fun parkClient() {
        if (foregroundTracker.isForeground) return
        if (owner.park() != ConnectionOwner.Outcome.PARKED) return
        lastParkedAtMs = System.currentTimeMillis()
        android.util.Log.i(TAG, "N14: background idle — client parked (no socket, no FGS, no timers)")
    }

    /**
     * N8 P3: default-network + VPN watcher for the reconnect loop; null when
     * the platform refuses registration (→ pre-N8 behaviour). Lazy: no
     * callbacks before the first pairing.
     */
    private val networkMonitor: com.karga.android.net.NetworkMonitor? by lazy {
        com.karga.android.net.AndroidNetworkMonitor.create(appContext)
    }

    private companion object {
        const val TAG = "ClientRuntime"

        /** X1-D (HQ10-08): the connect-timing tag the PM greps — `adb logcat -s VxConnect:*`. */
        const val TAG_CONNECT = "VxConnect"
    }
}

/**
 * N16 P3 (R4e C2): pure collector — the client starts as soon as the store
 * yields a usable config, with no UI and no composition involved. Kept
 * top-level so the no-UI start is JVM-provable; the app calls it from
 * [ClientRuntime.startWhenConfigured]. N14 adds [wanted]: a gate the caller
 * opens on foreground or wake (R4c §1 row 2 parks the idle background app).
 */
suspend fun launchClientWhenConfigured(
    configs: kotlinx.coroutines.flow.Flow<ConnectionConfig?>,
    apply: (ConnectionConfig) -> Unit,
    wanted: () -> Boolean = { true },
) {
    configs.collect { c -> if (c != null && c.isConfigured && wanted()) apply(c) }
}
