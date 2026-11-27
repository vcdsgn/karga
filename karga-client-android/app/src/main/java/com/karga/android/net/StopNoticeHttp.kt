package com.karga.android.net

import com.karga.android.domain.StopNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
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

/** PF1-3b (docs/PROTOCOL.md, sidecar 70d2416): one stop-notice fetch
 *  outcome. [Fresh] carries the strings (null = 404, keep the current/
 *  bundled copy) and the response's ETag; [NotModified] is the 304 answer:
 *  the strings the caller holds are current — nothing to re-parse, no state
 *  churn. */
sealed interface StopNoticeFetch {
    data class Fresh(val strings: StopNotice.Strings?, val etag: String?) : StopNoticeFetch

    /** A 304: the stored ETag still names the current representation. */
    data object NotModified : StopNoticeFetch
}

/**
 * B1: fetches Telegram's Stop-notice copy from the INSTALLED Hermes through
 * the sidecar via `GET /v1/locale/stop-notice` (`sidecar/src/api.rs::
 * stop_notice`) — same single-use challenge + signed headers as the `/ws`
 * handshake and B0's stt-config, so the strings follow Hermes updates.
 *
 * - 200 → [StopNotice.Strings] (parsed from the sidecar's `gateway.stop.*` lookup)
 * - 404 → null (locale file/key missing server-side: caller uses the bundled copy)
 * - anything else / transport failure → [IOException]; the caller falls back to bundled
 *
 * PF1-3b (docs/PROTOCOL.md, sidecar 70d2416): like the menu, a 200 carries a
 * strong quoted `ETag`, the stored tag rides back verbatim as `If-None-Match`,
 * and a 304 is [StopNoticeFetch.NotModified] — the cached strings are current.
 */
class StopNoticeHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {

    /** PF1-3b: the validating fetch — the whole wire half of the contract. */
    @Throws(IOException::class)
    suspend fun fetchValidated(ifNoneMatch: String?): StopNoticeFetch {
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
                .url("http://${cfg.host}:${cfg.port}$STOP_NOTICE_PATH")
                .get()
                .apply {
                    SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) }
                    // PF1-3b: the exact stored validator, verbatim (quotes
                    // included) — one header line, never a list (PROTOCOL.md)
                    if (!ifNoneMatch.isNullOrBlank()) header("If-None-Match", ifNoneMatch)
                }
                .build()
            client.newCall(request).execute().use { response ->
                when {
                    // the contract's 304: same ETag, empty body, nothing to parse.
                    // Only trusted when WE offered a validator — a bare 304 is a
                    // contract violation and degrades like an error below.
                    response.code == 304 && !ifNoneMatch.isNullOrBlank() -> StopNoticeFetch.NotModified
                    response.code == 404 -> StopNoticeFetch.Fresh(strings = null, etag = null)
                    !response.isSuccessful -> throw IOException("stop-notice fetch failed: HTTP ${response.code}")
                    else -> StopNoticeFetch.Fresh(
                        strings = parse(response.body.string()),
                        // absent/odd validator: never breaks the fetch
                        etag = response.header("ETag"),
                    )
                }
            }
        }
    }

    /** Legacy shape: no validator sent, strings only (null = 404, today's callers). */
    @Throws(IOException::class)
    suspend fun fetch(): StopNotice.Strings? =
        (fetchValidated(ifNoneMatch = null) as StopNoticeFetch.Fresh).strings

    companion object {
        /** MUST match the route registered in `sidecar/src/proxy.rs`. */
        const val STOP_NOTICE_PATH = "/v1/locale/stop-notice"
        private const val CALL_TIMEOUT_SECONDS = 15L

        /** Parse a `GET /v1/locale/stop-notice` body: `{"stopped":"…","stopped_pending":"…"}`. */
        fun parse(text: String): StopNotice.Strings {
            val obj: JsonObject = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw IOException("malformed stop-notice response", e)
            }
            val stopped = obj["stopped"]?.jsonPrimitive?.contentOrNull
            val pending = obj["stopped_pending"]?.jsonPrimitive?.contentOrNull
            if (stopped.isNullOrBlank() || pending.isNullOrBlank()) {
                throw IOException("stop-notice missing stopped/stopped_pending")
            }
            return StopNotice.Strings(stopped = stopped, stoppedPending = pending)
        }
    }
}
