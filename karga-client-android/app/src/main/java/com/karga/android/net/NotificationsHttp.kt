package com.karga.android.net

import com.karga.android.net.ConnectionConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * K44: reads the server's notification choice (`GET /v1/notifications`) and
 * asks it for one test wake (`POST /v1/notifications/test`). Every call uses
 * a fresh single-use challenge signed exactly like the `/ws` handshake —
 * only a paired device gets an answer.
 *
 * - 200 → the server's answer
 * - 404 → a server without the route (before K44); [fetch] answers null
 * - anything else / transport failure → [IOException]; the caller keeps
 *   what it had
 *
 * The test wake is content-free and goes to this phone alone. The server's
 * "accepted" means Google took it, never that this phone received it.
 */
class NotificationsHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {

    /** The server's choice; null when the server has no such route. */
    @Throws(IOException::class)
    suspend fun fetch(): ServerNotifications? {
        val answer = exchange(NOTIFICATIONS_PATH, post = false) ?: return null
        if (answer.code != 200) throw IOException("notifications fetch failed: HTTP ${answer.code}")
        return ServerNotifications.parse(answer.text)
    }

    /** `POST /v1/notifications/test`: one content-free wake, to this phone. */
    @Throws(IOException::class)
    suspend fun sendTest(): TestResult {
        val answer = exchange(TEST_PATH, post = true)
            ?: return TestResult.Refused(404, "this server has no test route")
        val obj = runCatching { Json.parseToJsonElement(answer.text).jsonObject }.getOrNull()
        val accepted = obj?.get("accepted")?.jsonPrimitive?.booleanOrNull == true
        return if (answer.code == 200 && accepted) {
            TestResult.Accepted(project = obj?.get("project")?.jsonPrimitive?.contentOrNull)
        } else {
            TestResult.Refused(
                code = answer.code,
                error = obj?.get("error")?.jsonPrimitive?.contentOrNull ?: "HTTP ${answer.code}",
            )
        }
    }

    /** One signed exchange; null on 404. */
    private suspend fun exchange(path: String, post: Boolean): HttpAnswer? {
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
                .url("http://${cfg.host}:${cfg.port}$path")
                .apply {
                    if (post) post("".toRequestBody(null)) else get()
                    SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) }
                }
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code == 404) return@use null
                HttpAnswer(response.code, response.body.string())
            }
        }
    }

    /** What the server said. [Accepted] is Google's acceptance, not this phone's receipt. */
    sealed interface TestResult {
        data class Accepted(val project: String?) : TestResult
        data class Refused(val code: Int, val error: String) : TestResult
    }

    private data class HttpAnswer(val code: Int, val text: String)

    companion object {
        /** MUST match the routes registered in `sidecar/src/proxy.rs`. */
        const val NOTIFICATIONS_PATH = "/v1/notifications"
        const val TEST_PATH = "/v1/notifications/test"
        private const val CALL_TIMEOUT_SECONDS = 15L
    }
}
