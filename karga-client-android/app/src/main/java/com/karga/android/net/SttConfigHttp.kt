package com.karga.android.net

import com.karga.android.net.ConnectionConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * B0: fetches the STT endpoint + bearer token from the sidecar itself via
 * `GET /v1/stt/config` (`karga-core/src/api.rs::stt_config`). Every call uses a
 * fresh single-use challenge signed exactly like the `/ws` handshake — only
 * a paired device gets an answer. The server is the source of truth: a
 * token rotation heals on the next connect.
 *
 * K50: base_url is karga-core's own `/dictation` prefix and the token is a
 * per-device phone token; karga-core forwards takes to local karga-whisper or
 * the user's speech API, so provider keys never reach the phone.
 *
 * - 200 → [SttSettings] (base_url + token)
 * - 404 → null (`[stt]` absent/disabled server-side: STT is off)
 * - anything else / transport failure → [IOException]; the caller keeps the
 *   previously stored settings
 */
class SttConfigHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {

    /** Server-delivered STT settings; null = 404 (STT off on the server). */
    @Throws(IOException::class)
    suspend fun fetch(): SttSettings? {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        val nonce = suspendCancellableCoroutine { cont ->
            fetchChallenge.fetch(cfg.challengeUrl) { r ->
                if (!cont.isActive) return@fetch
                r.fold(
                    onSuccess = { cont.resume(it) },
                    onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
                )
            }
        }
        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("http://${cfg.host}:${cfg.port}$STT_CONFIG_PATH")
                .get()
                .apply { SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> null
                    !response.isSuccessful -> throw IOException("stt config fetch failed: HTTP ${response.code}")
                    else -> parseConfig(response.body.string())
                }
            }
        }
    }

    companion object {
        /** MUST match the route registered in `karga-core/src/proxy.rs`. */
        const val STT_CONFIG_PATH = "/v1/stt/config"
        private const val CALL_TIMEOUT_SECONDS = 15L

        /** Parse a `GET /v1/stt/config` body: `{"base_url":"…","token":"…"}`. */
        fun parseConfig(text: String): SttSettings {
            val obj: JsonObject = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw IOException("malformed stt config response", e)
            }
            val baseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull
            val token = obj["token"]?.jsonPrimitive?.contentOrNull
            if (baseUrl.isNullOrBlank() || token.isNullOrBlank()) {
                throw IOException("stt config missing base_url/token")
            }
            return SttSettings(baseUrl = SttSettings.normalizeBaseUrl(baseUrl), token = token)
        }
    }
}
