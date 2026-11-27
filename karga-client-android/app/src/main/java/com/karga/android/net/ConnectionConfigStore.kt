package com.karga.android.net

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Optional STT engine settings (A6b): empty base = engine disabled (StubEngine). */
data class SttSettings(
    val baseUrl: String = "",
    val token: String = "",
    /** F25.06: "auto" or a Whisper language code; sent with every take. This phone's choice. */
    val language: String = LANGUAGE_AUTO,
    /** F25.03 "Clean up dictation": this phone asks the server to clean up each transcript (K07). */
    val cleanup: Boolean = true,
) {
    val isEnabled: Boolean get() = baseUrl.isNotBlank() && token.isNotBlank()

    companion object {
        const val LANGUAGE_AUTO = "auto"

        /** Accepts http(s) URLs; a bare host:port gets the http:// scheme. */
        fun normalizeBaseUrl(value: String): String {
            val t = value.trim()
            if (t.isEmpty()) return ""
            return if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
        }
    }
}

private val Context.configDataStore: DataStore<Preferences> by preferencesDataStore(name = "connection_config")

/**
 * Persists the pairing-time [ConnectionConfig] (sidecar host/port, device
 * name). Absent host = first run → the pairing screen gates the app.
 * The tailnet address of the deployed sidecar deliberately lives only in
 * docs (android/README.md), never in code or defaults.
 */
class ConnectionConfigStore(context: Context) {
    private val store = context.applicationContext.configDataStore

    /** Null until the first successful pairing save. */
    val config: Flow<ConnectionConfig?> = store.data.map { prefs ->
        val host = prefs[HOST_KEY]?.trim().orEmpty()
        if (host.isEmpty()) {
            null
        } else {
            ConnectionConfig(
                host = host,
                port = prefs[PORT_KEY] ?: ConnectionConfig.DEFAULT_PORT,
                deviceName = prefs[NAME_KEY]?.trim().orEmpty().ifEmpty { ConnectionConfig.DEFAULT_DEVICE_NAME },
            )
        }
    }

    /** STT endpoint + bearer token (B9); disabled until both are set. */
    val stt: Flow<SttSettings> = store.data.map { prefs ->
        SttSettings(
            baseUrl = SttSettings.normalizeBaseUrl(prefs[STT_BASE_KEY].orEmpty()),
            token = prefs[STT_TOKEN_KEY]?.trim().orEmpty(),
            language = prefs[DICTATION_LANGUAGE_KEY] ?: SttSettings.LANGUAGE_AUTO,
            cleanup = prefs[DICTATION_CLEANUP_KEY] ?: true,
        )
    }

    /** F25.06: the language this phone dictates in ("auto" detects it per recording). */
    suspend fun saveDictationLanguage(code: String) {
        store.edit { it[DICTATION_LANGUAGE_KEY] = code }
    }

    /** F25.03: whether this phone asks for clean-up. Off keeps every transcript exactly as heard. */
    suspend fun saveDictationCleanup(on: Boolean) {
        store.edit { it[DICTATION_CLEANUP_KEY] = on }
    }

    /**
     * Gateway profile the app's sessions bind to (identity ask): the
     * gateway VALIDATES profile names (unknown → RPC error), so this is
     * a real roster name, never a guess. Defaults to the gateway's
     * launch profile until pairing carries an explicit one.
     */
    val profile: Flow<String> = store.data.map { prefs ->
        ConnectionConfigStore.effectiveProfile(prefs[PROFILE_KEY])
    }

    /**
     * K44: the notification mode the paired server last reported
     * (`GET /v1/notifications`). Null until its first answer, after pairing
     * with another server, and after unpairing.
     */
    val notifications: Flow<ServerNotifications?> = store.data.map { prefs ->
        ServerNotifications.fromStored(prefs[NOTIFICATIONS_KEY])
    }

    /** K44: whether this phone already answered the notification rationale for the paired server. */
    val notificationRationaleAnswered: Flow<Boolean> = store.data.map { prefs -> prefs[RATIONALE_KEY] ?: false }

    suspend fun current(): ConnectionConfig? = config.first()

    /**
     * Saves pairing values. B0: blank STT fields NEVER wipe what's stored —
     * the server is the source of truth and delivers config over
     * `/v1/stt/config` on every connect. Non-blank fields are a manual
     * override (flagged so server fetches don't clobber it).
     */
    suspend fun save(
        host: String,
        port: Int,
        deviceName: String,
        sttBaseUrl: String = "",
        sttToken: String = "",
        profile: String = ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
    ) {
        require(host.isNotBlank()) { "host must not be blank" }
        require(port in 1..65_535) { "port out of range: $port" }
        store.edit { prefs ->
            // K44: the notification mode and its rationale belong to a server; another one starts unknown.
            if (!keepsNotifications(prefs[HOST_KEY], prefs[PORT_KEY], host, port)) {
                prefs.remove(NOTIFICATIONS_KEY)
                prefs.remove(RATIONALE_KEY)
                // Flow 27: dictation belongs to a server too; the new one sends its own on connect.
                prefs.remove(STT_BASE_KEY)
                prefs.remove(STT_TOKEN_KEY)
                prefs.remove(STT_MANUAL_KEY)
            }
            prefs[HOST_KEY] = host.trim()
            prefs[PORT_KEY] = port
            prefs[NAME_KEY] = deviceName.trim().ifEmpty { ConnectionConfig.DEFAULT_DEVICE_NAME }
            if (sttBaseUrl.isNotBlank() || sttToken.isNotBlank()) {
                prefs[STT_BASE_KEY] = SttSettings.normalizeBaseUrl(sttBaseUrl)
                prefs[STT_TOKEN_KEY] = sttToken.trim()
                prefs[STT_MANUAL_KEY] = true
            } // both blank → keep stored STT config untouched (B0)
            prefs[PROFILE_KEY] = profile.trim().ifEmpty { ConnectionConfig.DEFAULT_GATEWAY_PROFILE }
        }
    }

    /** Stores server-delivered STT config (`GET /v1/stt/config`, B0). A manual pairing override wins. */
    suspend fun saveServerStt(baseUrl: String, token: String) {
        require(baseUrl.isNotBlank()) { "server stt base_url must not be blank" }
        store.edit { prefs ->
            if (prefs[STT_MANUAL_KEY] == true) return@edit
            prefs[STT_BASE_KEY] = SttSettings.normalizeBaseUrl(baseUrl)
            prefs[STT_TOKEN_KEY] = token.trim()
        }
    }

    /** Server answered 404 (STT off): drop server-delivered config so the mic errors instead of pretending. */
    suspend fun clearServerStt() {
        store.edit { prefs ->
            if (prefs[STT_MANUAL_KEY] == true) return@edit
            prefs.remove(STT_BASE_KEY)
            prefs.remove(STT_TOKEN_KEY)
        }
    }

    /** Stores the server's own answer (K44). Nothing in it is this phone's choice. */
    suspend fun saveServerNotifications(notifications: ServerNotifications) {
        store.edit { prefs -> prefs[NOTIFICATIONS_KEY] = notifications.toJson() }
    }

    /** K44 (F30.01, F30.19): this phone answered the notification rationale for the paired server, Allow or Not now. */
    suspend fun markNotificationRationaleAnswered() {
        store.edit { prefs -> prefs[RATIONALE_KEY] = true }
    }

    suspend fun clear() {
        store.edit { it.clear() }
    }

    companion object {
        /** The stored profile; none stored means the gateway's launch profile. */
        fun effectiveProfile(stored: String?): String =
            stored?.trim().orEmpty().ifEmpty { ConnectionConfig.DEFAULT_GATEWAY_PROFILE }
        private val HOST_KEY = stringPreferencesKey("sidecar_host")
        private val PORT_KEY = intPreferencesKey("sidecar_port")
        private val NAME_KEY = stringPreferencesKey("device_name")
        private val STT_BASE_KEY = stringPreferencesKey("stt_base_url")
        private val STT_TOKEN_KEY = stringPreferencesKey("stt_token")
        private val STT_MANUAL_KEY = booleanPreferencesKey("stt_manual")
        private val DICTATION_LANGUAGE_KEY = stringPreferencesKey("dictation_language")
        private val DICTATION_CLEANUP_KEY = booleanPreferencesKey("dictation_cleanup")
        private val PROFILE_KEY = stringPreferencesKey("gateway_profile")
        private val NOTIFICATIONS_KEY = stringPreferencesKey("server_notifications")
        private val RATIONALE_KEY = booleanPreferencesKey("notification_rationale_answered")

        /** K44 (pure): a stored server answer survives a pairing save only when it names the same server. */
        fun keepsNotifications(storedHost: String?, storedPort: Int?, host: String, port: Int): Boolean =
            storedHost?.trim().orEmpty() == host.trim() && storedPort == port

        /** Parses "host" or "host:port" (default port when absent). Null when malformed. */
        fun parseHostPort(value: String): Pair<String, Int>? {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return null
            val idx = trimmed.lastIndexOf(':')
            if (idx <= 0 || idx == trimmed.length - 1) {
                return trimmed to ConnectionConfig.DEFAULT_PORT
            }
            val host = trimmed.substring(0, idx).trim()
            val port = trimmed.substring(idx + 1).trim().toIntOrNull() ?: return null
            if (host.isEmpty() || port !in 1..65_535) return null
            return host to port
        }

        /**
         * B0 merge rule (pure, JVM-testable): blank pairing fields keep the
         * stored values; non-blank fields replace them (manual override).
         */
        fun mergeManualStt(
            storedBaseUrl: String?,
            storedToken: String?,
            fieldBaseUrl: String,
            fieldToken: String,
        ): Pair<String, String> =
            if (fieldBaseUrl.isNotBlank() || fieldToken.isNotBlank()) {
                SttSettings.normalizeBaseUrl(fieldBaseUrl) to fieldToken.trim()
            } else {
                (storedBaseUrl.orEmpty()) to (storedToken.orEmpty())
            }
    }
}
