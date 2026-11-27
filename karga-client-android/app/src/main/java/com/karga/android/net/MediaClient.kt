package com.karga.android.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * M1: session-scoped media through the sidecar — the client half of
 * `docs/contracts/media.md` (implementation: `sidecar/src/media.rs`), as
 * amended by M2: every call fetches its challenge from the MEDIA challenge
 * route (`GET /challenge?for=media`, contract §1) — a chat-pool nonce is
 * answered 401 on a media route.
 *
 * A file is never fetched by path. The app first [claim]s the exact `MEDIA:`
 * tag path against the session it was rendered in; the sidecar admits it only
 * if that session's transcript really references the path, and answers with a
 * short-lived `media_id` bound to (device, session, path). [download] /
 * [openRange] then stream bytes for that id — audio/video relay Range-capable
 * so a player can seek.
 *
 * Every call fetches a fresh single-use challenge and signs it exactly like
 * the `/ws` handshake (the CommandsMenuHttp pattern); the dashboard token
 * never reaches the phone.
 */
class MediaClient(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = defaultClient(),
) {

    /**
     * Claim `path` for `sessionId` → [MediaClaim] with the sidecar's
     * metadata (kind, size, mime, name, voice).
     *
     * @throws MediaClaimRejectedException the path is not this session's
     *         media (or the session is unknown) — do not retry as-is.
     * @throws IOException transport failure or a mapped dashboard error
     *         (`not_found` / `denied` / `too_large` — see the contract §4).
     */
    suspend fun claim(sessionId: String, path: String): MediaClaim {
        val body = """{"session_id":${Json.encodeToString(sessionId)},"path":${Json.encodeToString(path)}}"""
            .toRequestBody(JSON)
        val (status, text) = call("POST", CLAIM_PATH, body)
        if (status == 403) {
            // claim_rejected and denied share 403; only the generic
            // rejection is the non-retryable "not this session's media".
            val code = errorCode(text)
            if (code == null || code == "claim_rejected") {
                throw MediaClaimRejectedException("claim rejected (403)")
            }
            throw IOException("media error: $code (HTTP 403)")
        }
        if (status != 200) throw httpError(status, text)
        return parseClaim(text)
    }

    /**
     * Stream `mediaId` into `dest` (full body; created or overwritten), in
     * 64 KiB chunks — never buffered in memory. [onProgress] receives
     * cumulative bytes written, on the IO dispatcher. A failed or aborted
     * download deletes the partial file and rethrows.
     */
    suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit = {}) {
        val nonce = freshNonce()
        withContext(Dispatchers.IO) {
            val request = signedBuilder(mediaIdPath(mediaId), nonce).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw failure(response)
                try {
                    dest.outputStream().use { out ->
                        val input = response.body.byteStream()
                        val buf = ByteArray(CHUNK)
                        var written = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                            onProgress(written)
                        }
                        out.flush()
                    }
                } catch (e: Exception) {
                    dest.delete()
                    throw e
                }
            }
        }
    }

    /**
     * Open a single byte range (`bytes=from-to`, open-ended when [to] is
     * null) for a streaming player. Returns the OPEN response — the caller
     * owns and must [Response.close] it. Expects 206; 200 means the server
     * sent the whole body (contract §6).
     *
     * @throws IOException transport failure or a 4xx/5xx mapped error.
     */
    suspend fun openRange(mediaId: String, from: Long, to: Long? = null): Response {
        require(from >= 0) { "range start must be >= 0" }
        to?.let { require(it >= from) { "range end must be >= start" } }
        val range = "bytes=$from-" + (to?.toString() ?: "")
        val nonce = freshNonce()
        return withContext(Dispatchers.IO) {
            val request = signedBuilder(mediaIdPath(mediaId), nonce)
                .header("Range", range)
                .get()
                .build()
            val response = client.newCall(request).execute()
            if (!response.isSuccessful) {
                response.use { throw failure(it) }
            }
            response
        }
    }

    // ── internals ──────────────────────────────────────────────────────

    private fun mediaIdPath(mediaId: String): String {
        // media_id is base64url (URL-safe) by construction — no encoding.
        // N18-B: a malformed id is a typed IO failure, never a require()
        // crash from the caller's context.
        if (mediaId.length !in 16..64 || !mediaId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            throw IOException("bad media_id shape")
        }
        return "$MEDIA_PATH/$mediaId"
    }

    private fun signedBuilder(path: String, nonce: String): Request.Builder =
        Request.Builder()
            .url("http://${config().host}:${config().port}$path")
            .apply { SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) } }

    private suspend fun freshNonce(): String {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        // M2 (contract §1): media routes burn nonces from the dedicated media
        // pool — a plain /challenge nonce would be answered 401 here.
        return suspendCancellableCoroutine { cont ->
            // N18-B: a synchronous throw from the fetcher (bad URL, broken
            // lazy graph) must surface as the coroutine's failure, not as an
            // exception out of the suspension itself
            runCatching {
                fetchChallenge.fetch(cfg.challengeUrl + CHALLENGE_FOR_MEDIA) { r ->
                    if (!cont.isActive) return@fetch
                    r.fold(
                        onSuccess = { cont.resume(it) },
                        onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
                    )
                }
            }.onFailure { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) }
        }
    }

    /** Small JSON POST (claim): the body fits in memory by contract (8 KiB). */
    private suspend fun call(method: String, path: String, body: okhttp3.RequestBody): Pair<Int, String> {
        val nonce = freshNonce()
        return withContext(Dispatchers.IO) {
            val request = signedBuilder(path, nonce).method(method, body).build()
            client.newCall(request).execute().use { response ->
                response.code to response.body.string()
            }
        }
    }

    private fun errorCode(text: String): String? = runCatching {
        Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    private fun httpError(status: Int, text: String): IOException {
        val code = errorCode(text)
        val detail = code?.let { "media error: $it" } ?: "media request failed"
        return IOException("$detail (HTTP $status)")
    }

    /** A stable contract error code + HTTP status in one [IOException]. */
    private fun failure(response: Response): IOException = httpError(response.code, response.body.string())

    companion object {
        /** MUST match the routes registered in `sidecar/src/proxy.rs`. */
        const val CLAIM_PATH = "/v1/media/claim"
        const val MEDIA_PATH = "/v1/media"

        /** M2: the media-flavoured challenge query (contract §1) — nonces
         *  from this route are the only ones the media routes accept. */
        const val CHALLENGE_FOR_MEDIA = "?for=media"

        /** MUST match the contract's fixed copy buffer (§5). */
        const val CHUNK = 64 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * No callTimeout: it spans body consumption and would cut long
         * downloads. Liveness comes from the read timeout instead.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        /** Parse a `POST /v1/media/claim` 200 body (contract §2). */
        fun parseClaim(text: String): MediaClaim {
            val obj: JsonObject = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw IOException("malformed claim response", e)
            }
            fun str(name: String) = obj[name]?.jsonPrimitive?.contentOrNull
                ?: throw IOException("claim response has no $name")
            return MediaClaim(
                mediaId = str("media_id"),
                kind = str("kind"),
                mime = str("mime"),
                size = obj["size"]?.jsonPrimitive?.longOrNull
                    ?: throw IOException("claim response has no size"),
                name = str("name"),
                voice = obj["voice"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
    }
}

/** One admitted media claim (contract §2): the id plus the sidecar's metadata. */
data class MediaClaim(
    val mediaId: String,
    val kind: String,
    val mime: String,
    val size: Long,
    val name: String,
    val voice: Boolean,
)

/** 403 `claim_rejected`: the path is not media of that session. Not retryable as-is. */
class MediaClaimRejectedException(message: String) : IOException(message)
