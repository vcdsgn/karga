package com.karga.android.net

import com.karga.android.domain.HermesActionKind
import com.karga.android.domain.HermesActionStart
import com.karga.android.domain.HermesActionStatus
import com.karga.android.domain.HermesActionsApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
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
 * [HermesActionsApi] through the sidecar's device-authenticated passthrough (`sidecar/src/api.rs`): every
 * call fetches a fresh single-use challenge and signs it exactly like the `/ws` handshake. The dashboard
 * token never reaches the phone. Failures surface as [IOException] (the flow treats them as "backend dropped").
 */
class HermesActionsHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) : HermesActionsApi {

    override suspend fun start(kind: HermesActionKind): HermesActionStart {
        val path = if (kind == HermesActionKind.UPDATE) "/api/hermes/update" else "/api/gateway/restart"
        val body = parse(call("POST", path))
        return HermesActionStart(
            ok = body["ok"]?.jsonPrimitive?.booleanOrNull ?: false,
            name = body["name"]?.jsonPrimitive?.contentOrNull ?: kind.actionName,
            message = body["message"]?.jsonPrimitive?.contentOrNull,
        )
    }

    override suspend fun status(kind: HermesActionKind, lines: Int): HermesActionStatus {
        val body = parse(call("GET", "/api/actions/${kind.actionName}/status?lines=$lines"))
        return HermesActionStatus(
            running = body["running"]?.jsonPrimitive?.booleanOrNull ?: false,
            exitCode = body["exit_code"]?.jsonPrimitive?.intOrNull,
            lines = body["lines"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        )
    }

    /**
     * The memory status for the Memory tab (Hermes `GET /api/memory`: the active provider, the providers and the built-in
     * file sizes). Read only: the bridge allows this one GET route (sidecar `allowed`).
     */
    suspend fun readMemory(): String = call("GET", "/api/memory")

    private fun parse(text: String): JsonObject =
        try { Json.parseToJsonElement(text).jsonObject } catch (e: Exception) { throw IOException("malformed response", e) }

    private suspend fun nonce(url: String): String = suspendCancellableCoroutine { cont ->
        fetchChallenge.fetch(url) { r ->
            if (!cont.isActive) return@fetch
            r.fold(
                onSuccess = { cont.resume(it) },
                onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
            )
        }
    }

    private suspend fun call(method: String, path: String): String {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        val n = nonce(cfg.challengeUrl)
        return withContext(Dispatchers.IO) {
            val req = Request.Builder().url("http://${cfg.host}:${cfg.port}$path")
                .method(method, if (method == "POST") ByteArray(0).toRequestBody() else null)
                .apply { SidecarHandshake.headers(key, n).forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(req).execute().use { r ->
                val text = r.body.string()
                // a 4xx/5xx with a JSON body (e.g. a refusal) is data; transport-level failures throw
                if (r.code == 401 || r.code == 502 || r.code == 503) throw IOException("HTTP ${r.code}")
                text
            }
        }
    }

    companion object { private const val CALL_TIMEOUT_SECONDS = 20L }
}
