package com.karga.android.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * What Hermes answers over REST and not over the chat's socket, through karga-core's signed routes (K84, K86): its
 * memory status, the restart of its gateway and how that goes, where an automation reports to, and the switches of
 * skills and MCP servers. Every call fetches
 * a fresh single-use challenge and signs it exactly like the `/ws` handshake; the dashboard's token never reaches the
 * phone. A server whose karga-core is older than a route answers 404. No answer at all is an [IOException].
 */
class HermesHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {
    /** An answer as it came: its status and its body. */
    data class Answer(val code: Int, val body: String)

    /** Hermes' memory status (`GET /api/memory`), read only. A 401, 502 or 503 throws; any other answer is data. */
    suspend fun readMemory(): String {
        val answer = call("GET", "/api/memory")
        if (answer.code == 401 || answer.code == 502 || answer.code == 503) throw IOException("HTTP ${answer.code}")
        return answer.body
    }

    /** Asks Hermes to restart its gateway. It starts the restart and answers; [restartStatus] says how it goes. */
    suspend fun restartGateway(): Answer = call("POST", "/api/gateway/restart", body = "")

    suspend fun restartStatus(): Answer = call("GET", "/api/actions/gateway-restart/status")

    /** The places an automation of [bot] may report to. */
    suspend fun deliveryTargets(bot: String): Answer = call("GET", "/v1/automations/targets", query = "bot" to bot)

    /** Sends the results of [bot]'s job [job] to [deliver], and changes nothing else of it. */
    suspend fun setDelivery(bot: String, job: String, deliver: String): Answer = call(
        "PUT", "/v1/automations/deliver",
        body = buildJsonObject { put("bot", bot); put("job", job); put("deliver", deliver) }.toString(),
    )

    /** [bot]'s skills with what each is for and whether it is on. */
    suspend fun skills(bot: String): Answer = call("GET", "/v1/capabilities/skills", query = "bot" to bot)

    /** Switches one of [bot]'s skills. */
    suspend fun switchSkill(bot: String, name: String, enabled: Boolean): Answer = switch("/v1/capabilities/skills", bot, name, enabled)

    /** Switches one of [bot]'s MCP servers. */
    suspend fun switchMcpServer(bot: String, name: String, enabled: Boolean): Answer = switch("/v1/capabilities/mcp", bot, name, enabled)

    private suspend fun switch(path: String, bot: String, name: String, enabled: Boolean): Answer =
        call("PUT", path, body = buildJsonObject { put("bot", bot); put("name", name); put("enabled", enabled) }.toString())

    private suspend fun nonce(url: String): String = suspendCancellableCoroutine { cont ->
        fetchChallenge.fetch(url) { r ->
            if (!cont.isActive) return@fetch
            r.fold(
                onSuccess = { cont.resume(it) },
                onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
            )
        }
    }

    private suspend fun call(method: String, path: String, query: Pair<String, String>? = null, body: String? = null): Answer {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        val n = nonce(cfg.challengeUrl)
        return withContext(Dispatchers.IO) {
            val url = HttpUrl.Builder().scheme("http").host(cfg.host).port(cfg.port).encodedPath(path)
                .apply { query?.let { (name, value) -> addQueryParameter(name, value) } }
                .build()
            val sent: RequestBody? = body?.toRequestBody(JSON)
            val req = Request.Builder().url(url)
                .method(method, sent)
                .apply { SidecarHandshake.headers(key, n).forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(req).execute().use { Answer(it.code, it.body.string()) }
        }
    }

    companion object {
        private const val CALL_TIMEOUT_SECONDS = 20L
        private val JSON = "application/json".toMediaType()
    }
}
