package com.karga.android.net

import com.karga.android.net.ConnectionConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * N14 (R4c §2, `docs/contracts/push-wake.md`): the device's FCM token
 * registration with the sidecar. Every call draws a FRESH single-use nonce
 * from the dedicated push pool (`GET /challenge?for=push` — never the chat
 * or media pools) and signs it exactly like the `/ws` handshake, then posts
 * `{"token", "platform"}` to `/v1/push/register|unregister`.
 *
 * Outcome mapping (contract §2.2/§2.3 + the N12 sidecar):
 *  - 200 → [PushRegisterResult.Registered] / [PushRegisterResult.Unregistered]
 *  - 404 → [PushRegisterResult.Unavailable] — a sidecar WITHOUT the push
 *    routes (pre-N12): push can't work against this sidecar → D fallback.
 *  - 503 → [PushRegisterResult.Disabled] — routes exist but `[push].enabled`
 *    is off: keep the D fallback, retry on next connect.
 *  - 401/400/429 → [PushRegisterResult.Rejected] (retryable by policy).
 *  - transport failure → [IOException] (caller retries on the next Online).
 */
class PushRegisterHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {

    /** Registers [token]; the sidecar answers 200 with the device fingerprint. */
    @Throws(IOException::class)
    suspend fun register(token: String): PushRegisterResult {
        if (!validFcmToken(token)) return PushRegisterResult.Rejected(0, "token malformed")
        return post(PUSH_REGISTER_PATH, token)
    }

    /** Unregisters [token] (or the caller's whole entry when null); idempotent. */
    @Throws(IOException::class)
    suspend fun unregister(token: String?): PushRegisterResult = post(PUSH_UNREGISTER_PATH, token)

    private suspend fun post(path: String, token: String?): PushRegisterResult {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        val nonce = suspendCancellableCoroutine { cont ->
            fetchChallenge.fetch(cfg.challengeUrl + PUSH_CHALLENGE_QUERY) { r ->
                if (!cont.isActive) return@fetch
                r.fold(
                    onSuccess = { cont.resume(it) },
                    onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
                )
            }
        }
        return withContext(Dispatchers.IO) {
            val body = if (token != null) {
                buildJsonObject {
                    put("token", token)
                    if (path == PUSH_REGISTER_PATH) put("platform", "android")
                }.toString().toRequestBody("application/json".toMediaType())
            } else {
                "".toRequestBody(null)
            }
            val request = Request.Builder()
                .url("http://${cfg.host}:${cfg.port}$path")
                .post(body)
                .apply { SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                when {
                    response.isSuccessful -> when (path) {
                        PUSH_UNREGISTER_PATH -> PushRegisterResult.Unregistered(fingerprintOf(text))
                        else -> PushRegisterResult.Registered(
                            fingerprint = fingerprintOf(text),
                            project = projectOf(text),
                        )
                    }
                    response.code == 404 -> PushRegisterResult.Unavailable
                    response.code == 503 -> PushRegisterResult.Disabled
                    else -> PushRegisterResult.Rejected(response.code, errorOf(text))
                }
            }
        }
    }

    companion object {
        /** MUST match the routes registered in `sidecar/src/proxy.rs` (N12). */
        const val PUSH_REGISTER_PATH = "/v1/push/register"
        const val PUSH_UNREGISTER_PATH = "/v1/push/unregister"

        /** The dedicated single-use nonce pool (contract §2.1) — never the chat/media pools. */
        const val PUSH_CHALLENGE_QUERY = "?for=push"
        private const val CALL_TIMEOUT_SECONDS = 15L

        /** FCM registration tokens: 140..4096 chars, `[A-Za-z0-9:_-]` (contract §2.2). */
        fun validFcmToken(token: String): Boolean =
            token.length in 140..4096 && token.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == ':' || it == '_' || it == '-' }

        private fun parse(text: String): JsonObject =
            try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw IOException("malformed push response", e)
            }

        private fun fingerprintOf(text: String): String =
            parse(text)["fingerprint"]?.jsonPrimitive?.contentOrNull
                ?: throw IOException("push response missing fingerprint")

        private fun projectOf(text: String): String? =
            parse(text)["project"]?.jsonPrimitive?.contentOrNull

        private fun errorOf(text: String): String? = runCatching { parse(text)["error"]?.jsonPrimitive?.contentOrNull }.getOrNull()
    }
}

/** One register/unregister exchange outcome (N14, contract §2). */
sealed interface PushRegisterResult {
    /** 200 register: token stored; [project] is the sidecar's project id (may be null). */
    data class Registered(val fingerprint: String, val project: String?) : PushRegisterResult

    /** 200 unregister. */
    data class Unregistered(val fingerprint: String) : PushRegisterResult

    /** 404 — this sidecar has no push routes (pre-N12): push unavailable, D fallback. */
    data object Unavailable : PushRegisterResult

    /** 503 — `[push].enabled = false`: keep the fallback, retry on next connect. */
    data object Disabled : PushRegisterResult

    /** 401 (bad signature/nonce pool) / 400 (token malformed) / 429 (rate limited). */
    data class Rejected(val code: Int, val error: String?) : PushRegisterResult
}

/**
 * The Firebase presence seam (R4c §6): Firebase starts from the client
 * settings the paired server sends (K44) — NO `google-services` plugin, and
 * no project inside the app: nothing starts before a server answered, and
 * one that sends no settings gets no Firebase (push stays off).
 * The Android impl lives in `notify/PushMessageService.kt`; tests fake it.
 */
interface PushBootstrap {
    /**
     * Starts Firebase from the server's client settings. True when a default FirebaseApp exists afterwards
     * (already initialized counts). A null context or null settings starts nothing.
     */
    fun initialize(context: android.content.Context?, settings: FirebaseClientSettings?): Boolean

    /** Asks FCM for the registration token; null on any failure (Play services absent included). */
    fun fetchToken(onToken: (String?) -> Unit)
}

/** What the Settings "Delivery" row shows — visible, never silent (N14 brief). */
sealed interface DeliveryMode {
    /** Not known yet (boot → probe, or waiting for the first Online). */
    data object Checking : DeliveryMode

    /** A 200 register confirmed the doorbell: pushes wake the app instantly. */
    data object PushInstant : DeliveryMode

    /** K44: the server's choice is Off — no background check, nothing registered. */
    data object Off : DeliveryMode

    /** K44: Time-based — this phone checks for replies at the server's interval. */
    data class Periodic(val intervalMinutes: Int) : DeliveryMode

    /** K44: the server's Instant mode cannot reach this phone; [status] is the server's own finding. */
    data class NeedsAttention(val status: InstantStatus) : DeliveryMode

    /** The D fallback (R4c §5): WorkManager checks ~every 15 min; [reason] is user-visible. */
    data class Fallback(val reason: Reason) : DeliveryMode

    enum class Reason {
        /** This build carries no Firebase config (D-fallback build). */
        NO_FIREBASE,

        /** No push token — Play services absent or the token fetch failed. */
        NO_PLAY_SERVICES,

        /** The paired sidecar has no push routes (404, pre-N12). */
        SIDECAR_WITHOUT_PUSH,

        /** The sidecar's `[push].enabled` is off (503). */
        SIDECAR_DISABLED,

        /** Registration rejected (bad nonce/token/rate limit) — not confirmed. */
        NOT_REGISTERED,
    }
}

/** The Settings row's copy (pure — the strings policy allows app fallback copy here, B1). */
fun DeliveryMode.label(): String = when (this) {
    DeliveryMode.Checking -> "Checking…"
    DeliveryMode.PushInstant -> "Push (instant)"
    DeliveryMode.Off -> "Off"
    is DeliveryMode.Periodic -> "Time-based"
    is DeliveryMode.NeedsAttention -> "Needs attention"
    is DeliveryMode.Fallback -> "Fallback (every 15 min)"
}

fun DeliveryMode.reasonLine(): String? = when (this) {
    is DeliveryMode.Fallback -> when (reason) {
        DeliveryMode.Reason.NO_FIREBASE -> "no Firebase config in this build"
        DeliveryMode.Reason.NO_PLAY_SERVICES -> "no push token — Play services absent?"
        DeliveryMode.Reason.SIDECAR_WITHOUT_PUSH -> "sidecar has no push routes"
        DeliveryMode.Reason.SIDECAR_DISABLED -> "push disabled on the sidecar"
        DeliveryMode.Reason.NOT_REGISTERED -> "registration not confirmed"
    }
    else -> null
}

/** Durable push state (SharedPreferences-backed in production; fakes in tests). */
interface PushTokenStore {
    fun token(): String?
    fun saveToken(token: String?)
    fun registeredToken(): String?
    fun registeredFingerprint(): String?
    fun registeredAtMs(): Long?
    fun saveRegistered(token: String, fingerprint: String, atMs: Long)
    fun clearRegistered()
    fun lastRegisterAttemptAt(): Long?
    fun saveLastRegisterAttemptAt(atMs: Long)
}

/** SharedPreferences-backed [PushTokenStore] — the FCM token outlives the socket, not the app. */
class SharedPrefsPushTokenStore(context: android.content.Context) : PushTokenStore {
    private val prefs = context.applicationContext.getSharedPreferences("push_registration", android.content.Context.MODE_PRIVATE)

    override fun token(): String? = prefs.getString(KEY_TOKEN, null)

    override fun saveToken(token: String?) {
        prefs.edit().putString(KEY_TOKEN, token).apply()
    }

    override fun registeredToken(): String? = prefs.getString(KEY_REGISTERED_TOKEN, null)

    override fun registeredFingerprint(): String? = prefs.getString(KEY_REGISTERED_FP, null)

    override fun registeredAtMs(): Long? = if (prefs.contains(KEY_REGISTERED_AT)) prefs.getLong(KEY_REGISTERED_AT, 0) else null

    override fun saveRegistered(token: String, fingerprint: String, atMs: Long) {
        prefs.edit()
            .putString(KEY_REGISTERED_TOKEN, token)
            .putString(KEY_REGISTERED_FP, fingerprint)
            .putLong(KEY_REGISTERED_AT, atMs)
            .apply()
    }

    override fun clearRegistered() {
        prefs.edit()
            .remove(KEY_REGISTERED_TOKEN)
            .remove(KEY_REGISTERED_FP)
            .remove(KEY_REGISTERED_AT)
            .apply()
    }

    override fun lastRegisterAttemptAt(): Long? =
        if (prefs.contains(KEY_LAST_ATTEMPT)) prefs.getLong(KEY_LAST_ATTEMPT, 0) else null

    override fun saveLastRegisterAttemptAt(atMs: Long) {
        prefs.edit().putLong(KEY_LAST_ATTEMPT, atMs).apply()
    }

    private companion object {
        const val KEY_TOKEN = "fcm_token"
        const val KEY_REGISTERED_TOKEN = "registered_token"
        const val KEY_REGISTERED_FP = "registered_fingerprint"
        const val KEY_REGISTERED_AT = "registered_at"
        const val KEY_LAST_ATTEMPT = "last_register_attempt_at"
    }
}

/** Pure register/unregister timing decisions (JVM-testable). */
object PushRegistrationPolicy {
    /** Contract §2.2 (c): FCM garbage-collects tokens inactive 270 days; refresh monthly. */
    const val MONTHLY_REFRESH_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** A failed/sidecar-less attempt waits for the next Online (or the fallback tick), not a spin. */
    const val RETRY_BACKOFF_MS: Long = 10L * 60 * 1000

    /**
     * Whether to attempt a register NOW: a token must exist, must not already
     * be confirmed (unless the monthly refresh is due), and the previous
     * attempt must be outside the backoff window.
     */
    fun shouldAttempt(
        token: String?,
        registeredToken: String?,
        registeredAtMs: Long?,
        lastAttemptAtMs: Long?,
        nowMs: Long,
    ): Boolean {
        if (token == null) return false
        if (registeredToken == token && (registeredAtMs == null || nowMs - registeredAtMs < MONTHLY_REFRESH_MS)) return false
        if (lastAttemptAtMs != null && nowMs - lastAttemptAtMs < RETRY_BACKOFF_MS) return false
        return true
    }
}

/**
 * Owns the push delivery lifecycle: bootstrap → token → register on every
 * Online (until a 200) → mode for Settings + fallback scheduling. The
 * register wire itself is [PushRegisterHttp]; nothing here touches FCM.
 */
class PushController(
    private val scope: CoroutineScope,
    private val store: PushTokenStore,
    /** Null = this build has no Firebase config → D fallback immediately. */
    private val bootstrap: PushBootstrap?,
    private val http: () -> PushRegisterHttp?,
    /** True = schedule the WorkManager fallback, false = cancel it. */
    private val fallbackScheduler: (Boolean) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /**
     * K44: schedules the periodic check a Time-based server asks for (its
     * interval in minutes), or cancels it (null). Null = none wired.
     */
    private val periodicScheduler: ((Long?) -> Unit)? = null,
) {

    private val _mode = MutableStateFlow<DeliveryMode>(DeliveryMode.Checking)
    val mode: StateFlow<DeliveryMode> = _mode.asStateFlow()

    /**
     * K44: the paired server's notification choice. Null until it answers
     * (`GET /v1/notifications`), on a server without that route, and after
     * unpairing; while it is null the build's own lifecycle below applies.
     */
    private val _server = MutableStateFlow<ServerNotifications?>(null)
    val server: StateFlow<ServerNotifications?> = _server.asStateFlow()

    /** K44: emitted after the server accepted this phone's registration (a first pairing, or F30.14's fix). */
    private val _registered = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val registered: SharedFlow<Unit> = _registered.asSharedFlow()

    private var appContext: android.content.Context? = null

    /**
     * Called once from the runtime's init (process start). Idempotent.
     *
     * K44: [server] is the choice the store kept from the last answer. When
     * there is one it decides what starts here; nothing starts before it.
     */
    fun bootstrap(context: android.content.Context?, server: ServerNotifications? = null) {
        appContext = context
        if (server == null) {
            // K44: nothing starts before a server answered. This app carries no Firebase project; Firebase starts
            // only from the settings the paired server sends (reconcile, below), and until then the fallback sync
            // keeps a paired phone current.
            setMode(DeliveryMode.Fallback(DeliveryMode.Reason.NO_FIREBASE))
            return
        }
        onServerNotifications(server)
    }

    /** `FirebaseMessagingService.onNewToken`, and the bootstrap fetch result. */
    fun onToken(token: String?) {
        // K44: only a server in Instant mode is registered with.
        _server.value?.let { if (it.mode != ServerNotificationMode.INSTANT) return }
        if (token == null) {
            // The overwhelmingly likely cause is absent Play services (R4c §6);
            // either way there is no doorbell until a token appears.
            store.saveToken(null)
            setMode(DeliveryMode.Fallback(DeliveryMode.Reason.NO_PLAY_SERVICES))
            return
        }
        store.saveToken(token)
        tryRegister("token")
    }

    /** After each `gateway.ready` (contract §2.2 (a)): register if no 200 for the current token. */
    fun onGatewayOnline() {
        // K44: a known server is acted on again; its choice comes first.
        _server.value?.let { return reconcile(it) }
        val token = store.token()
        if (token != null) {
            tryRegister("online")
        } else if (bootstrap != null && _mode.value == DeliveryMode.Checking) {
            bootstrap.fetchToken { t -> onToken(t) }
        }
    }

    /** Pairing cleared: best-effort unregister (contract §2.3), back to Checking. */
    fun onUnpaired() {
        // K44: a server's choice does not outlive its pairing.
        _server.value = null
        val http = http()
        val token = store.token()
        if (http != null && token != null) {
            scope.launch {
                runCatching { http.unregister(token) }
                    .onFailure { log("N14 push unregister failed: ${it.message}") }
            }
        }
        store.clearRegistered()
        setMode(DeliveryMode.Checking)
    }

    /**
     * K44: the server answered `GET /v1/notifications`. Its choice is acted
     * on here: Off checks nothing in the background, Time-based checks at the
     * server's interval, Instant starts Firebase from the settings the server
     * sends and registers. A server whose Instant mode is not ready gets
     * attention, never a silent fallback.
     */
    fun onServerNotifications(answer: ServerNotifications) {
        _server.value = answer
        reconcile(answer)
    }

    /** K44 (F30.14): this phone asks its server to register it again. Nothing is asked of anyone's Google project. */
    fun registerAgain() {
        val answer = _server.value
        if (answer != null) reconcile(answer, registerNow = true) else onGatewayOnline()
    }

    private fun reconcile(answer: ServerNotifications, registerNow: Boolean = false) {
        when (answer.mode) {
            ServerNotificationMode.OFF -> {
                periodicScheduler?.invoke(null)
                setMode(DeliveryMode.Off)
            }
            ServerNotificationMode.TIME -> {
                periodicScheduler?.invoke(null)
                setMode(DeliveryMode.Periodic(answer.intervalMinutes))
                periodicScheduler?.invoke(answer.intervalMinutes.toLong())
            }
            ServerNotificationMode.INSTANT -> {
                periodicScheduler?.invoke(null)
                val instant = answer.instant
                val settings = instant?.firebase
                if (!answer.instantReady || settings == null) {
                    setMode(DeliveryMode.NeedsAttention(instant?.status ?: InstantStatus.KEY_MISSING))
                    return
                }
                val boot = bootstrap
                if (boot == null || !boot.initialize(appContext, settings)) {
                    setMode(DeliveryMode.Fallback(DeliveryMode.Reason.NO_FIREBASE))
                    return
                }
                val token = store.token()
                if (token != null) tryRegister("server", force = registerNow) else boot.fetchToken { t -> onToken(t) }
            }
        }
    }

    private fun tryRegister(why: String, force: Boolean = false) {
        // K44: only a server in Instant mode is registered with.
        _server.value?.let { if (it.mode != ServerNotificationMode.INSTANT) return }
        val token = store.token() ?: return
        // F30.14: the user asked for this one; the monthly spacing does not hold it back.
        if (!force && !PushRegistrationPolicy.shouldAttempt(
                token = token,
                registeredToken = store.registeredToken(),
                registeredAtMs = store.registeredAtMs(),
                lastAttemptAtMs = store.lastRegisterAttemptAt(),
                nowMs = now(),
            )
        ) {
            // PF3-1: a process restart replays a registration the sidecar
            // already confirmed (registeredToken == token, monthly refresh
            // not due). Promote locally instead of dead-ending in Checking:
            // the sidecar keeps its row, and this setMode is what cancels any
            // persisted fallback work that would otherwise tick alongside
            // working push.
            if (store.registeredToken() == token) setMode(DeliveryMode.PushInstant)
            return
        }
        store.saveLastRegisterAttemptAt(now())
        val http = http() ?: return // not paired: the next Online owns it
        scope.launch {
            val result = runCatching { http.register(token) }
                .getOrElse { e ->
                    log("N14 push register transport failure ($why): ${e.message}")
                    return@launch // retry on the next Online / fallback tick
                }
            when (result) {
                is PushRegisterResult.Registered -> {
                    store.saveRegistered(token, result.fingerprint, now())
                    log("N14 push registered (fp=${result.fingerprint}, project=${result.project})")
                    setMode(DeliveryMode.PushInstant)
                    _registered.tryEmit(Unit)
                }
                PushRegisterResult.Unavailable ->
                    setMode(DeliveryMode.Fallback(DeliveryMode.Reason.SIDECAR_WITHOUT_PUSH))
                PushRegisterResult.Disabled ->
                    setMode(DeliveryMode.Fallback(DeliveryMode.Reason.SIDECAR_DISABLED))
                is PushRegisterResult.Rejected ->
                    setMode(DeliveryMode.Fallback(DeliveryMode.Reason.NOT_REGISTERED))
                is PushRegisterResult.Unregistered -> Unit // impossible for register
            }
        }
    }

    private fun setMode(mode: DeliveryMode) {
        if (_mode.value == mode) return
        _mode.value = mode
        // K44: the build's fallback is scheduled only while the server's choice is
        // unknown; no mode of a known server falls back to it.
        fallbackScheduler(_server.value == null && (mode is DeliveryMode.Fallback || mode == DeliveryMode.Checking))
    }
}
