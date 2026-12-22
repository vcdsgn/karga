package com.karga.android.net

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Hermes' memory status for the Memory tab (`GET /api/memory`: the active provider, the providers and the built-in
 * file sizes) through karga-core's device-authenticated passthrough, read only (K84): the call fetches a fresh
 * single-use challenge and signs it exactly like the `/ws` handshake. The dashboard token never reaches the phone.
 * karga-core passes this one route on and no other: a gateway restart and a Hermes update are not asked for from
 * the phone. Failures surface as [IOException] (the Memory tab then shows no status).
 */
class HermesMemoryHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {
    suspend fun readMemory(): String = call("/api/memory")

    private suspend fun nonce(url: String): String = suspendCancellableCoroutine { cont ->
        fetchChallenge.fetch(url) { r ->
            if (!cont.isActive) return@fetch
            r.fold(
                onSuccess = { cont.resume(it) },
                onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
            )
        }
    }

    /** One signed GET on [path]: its body. A 401, 502 or 503 throws; any other answer is data. */
    private suspend fun call(path: String): String {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        val n = nonce(cfg.challengeUrl)
        return withContext(Dispatchers.IO) {
            val req = Request.Builder().url("http://${cfg.host}:${cfg.port}$path")
                .get()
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
