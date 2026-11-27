package com.karga.android.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Sidecar challenge handshake (sidecar/README.md "Handshake spec", the
 * authoritative copy of `sidecar/src/auth.rs`):
 *
 * 1. `GET /challenge` → `{"nonce": "<b64 32 bytes>"}` — single-use, 60 s TTL.
 * 2. Sign UTF-8 `"karga-hs1" || <nonce string>` with the device ed25519 key.
 * 3. Connect `GET /ws` with `X-Karga-Device` / `X-Karga-Nonce` /
 *    `X-Karga-Sig`.
 *
 * Pure message construction lives in [SidecarHandshake]; HTTP fetch lives in
 * [OkHttpChallengeFetcher] — tests inject fakes for both sides.
 */

/** Fetches a fresh challenge nonce; async callback style so the transport needs no coroutine scope. */
fun interface ChallengeFetcher {
    fun fetch(url: String, onResult: (Result<String>) -> Unit)
}

object SidecarHandshake {

    /** Signed domain prefix — MUST stay byte-identical to `sidecar/src/auth.rs`. */
    const val SIGNING_PREFIX: String = "karga-hs1"

    const val HEADER_DEVICE = "X-Karga-Device"
    const val HEADER_NONCE = "X-Karga-Nonce"
    const val HEADER_SIG = "X-Karga-Sig"

    /** The exact bytes the device key signs: `"karga-hs1" || nonce-string`. */
    fun signedBytes(nonce: String): ByteArray = SIGNING_PREFIX.encodeToByteArray() + nonce.encodeToByteArray()

    /** The `/ws` upgrade header triple for [nonce], signed with [key]. */
    fun headers(key: DeviceKeySigner, nonce: String): Map<String, String> = mapOf(
        HEADER_DEVICE to key.publicKeyBase64,
        HEADER_NONCE to nonce,
        HEADER_SIG to Base64.getEncoder().encodeToString(key.sign(signedBytes(nonce))),
    )

    /** Parse a `GET /challenge` body: `{"nonce": "<b64>"}`. */
    fun parseNonce(body: String): String {
        val obj = Json.parseToJsonElement(body).jsonObject
        require("nonce" in obj) { "challenge body has no nonce: keys=${obj.keys}" }
        return obj.getValue("nonce").jsonPrimitive.content
    }
}

/** Auth failed at the challenge step (HTTP 401: device key not paired). Non-retryable. */
class PairingRejectedException(message: String) : IOException(message)

/** Sidecar rate limit (HTTP 429). Retryable — the client backs off. */
class ChallengeRateLimitedException(message: String) : IOException(message)

/** [ChallengeFetcher] over plain OkHttp. */
class OkHttpChallengeFetcher(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(CHALLENGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build(),
) : ChallengeFetcher {

    override fun fetch(url: String, onResult: (Result<String>) -> Unit) {
        val request = Request.Builder().url(url).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onResult(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val body = runCatching { it.body.string() }
                    when {
                        it.code == 401 -> onResult(
                            Result.failure(PairingRejectedException("device key not paired (401)")),
                        )
                        it.code == 429 -> onResult(
                            Result.failure(ChallengeRateLimitedException("challenge rate limited (429)")),
                        )
                        !it.isSuccessful -> onResult(
                            Result.failure(IOException("challenge fetch failed: HTTP ${it.code}")),
                        )
                        else -> body.fold(
                            onSuccess = { text ->
                                runCatching { SidecarHandshake.parseNonce(text) }
                                    .onFailure { e ->
                                        onResult(Result.failure(IOException("malformed challenge body", e)))
                                    }
                                    .onSuccess { nonce -> onResult(Result.success(nonce)) }
                            },
                            onFailure = { e -> onResult(Result.failure(IOException("empty challenge body", e))) },
                        )
                    }
                }
            }
        })
    }

    companion object {
        private const val CHALLENGE_TIMEOUT_SECONDS = 10L
    }
}
