package com.karga.android.pairing

import com.karga.android.net.DeviceKeySigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64

/** Raw HTTP answer from the pairing endpoint. */
data class PairingHttpResponse(val status: Int, val body: String)

/** The HTTP seam; production uses [OkHttpPairingTransport], tests use fakes. */
fun interface PairingTransport {
    fun post(url: String, jsonBody: String): PairingHttpResponse
}

/** Outcome of one join. Server text is never surfaced; only these categories are. */
sealed interface PairingResult {
    data class Paired(val fingerprint: String) : PairingResult
    data class Refused(val reason: Refusal) : PairingResult
    /** Anything the contract does not describe (network, unknown status, bad body). */
    data object Failed : PairingResult
}

enum class Refusal {
    /** 400: malformed body, unsupported version, name mismatch. */
    BadRequest,
    /** 401: the signature does not verify for the offered key. */
    SignatureRejected,
    /** 404: no live session for this nonce (unknown or already used). */
    NoSession,
    /** 410: the 5-minute session expired. */
    Expired,
    /** 429: rate limited for this source address. */
    RateLimited,
    /** 409: this phone's key is already admitted to that server. */
    AlreadyPaired,
}

/**
 * Joins a Karga sidecar from a scanned `karga-pair://` offer
 * (docs/contracts/karga-pairing.md §4). The device key signs the
 * `karga-pair-v1` domain plus the exact nonce text.
 */
class PairingClient(
    private val transport: PairingTransport = OkHttpPairingTransport(OkHttpClient()),
) {

    /** Builds the signed join body for [offer]; pure and deterministic for a given key. */
    fun joinBody(offer: PairingOffer, signer: DeviceKeySigner): String {
        val signed = DOMAIN.toByteArray(Charsets.UTF_8) + offer.nonce.toByteArray(Charsets.UTF_8)
        val signature = Base64.getEncoder().encodeToString(signer.sign(signed))
        val body: JsonObject = buildJsonObject {
            put("v", JsonPrimitive(VERSION))
            put("name", offer.deviceName)
            put("pubkey_b64", signer.publicKeyBase64)
            put("nonce_b64", offer.nonce)
            put("sig_b64", signature)
        }
        return body.toString()
    }

    /** Joins off the main thread and maps the answer to a [PairingResult]. */
    suspend fun join(offer: PairingOffer, signer: DeviceKeySigner): PairingResult = withContext(Dispatchers.IO) {
        val url = "http://${offer.host}:${offer.port}$JOIN_PATH"
        val response = runCatching { transport.post(url, joinBody(offer, signer)) }.getOrNull()
            ?: return@withContext PairingResult.Failed
        interpret(response)
    }

    internal fun interpret(response: PairingHttpResponse): PairingResult = when (response.status) {
        200 -> parseSuccess(response.body)
        400 -> PairingResult.Refused(Refusal.BadRequest)
        401 -> PairingResult.Refused(Refusal.SignatureRejected)
        404 -> PairingResult.Refused(Refusal.NoSession)
        410 -> PairingResult.Refused(Refusal.Expired)
        409 -> PairingResult.Refused(Refusal.AlreadyPaired)
        429 -> PairingResult.Refused(Refusal.RateLimited)
        else -> PairingResult.Failed
    }

    private fun parseSuccess(body: String): PairingResult {
        val fingerprint = runCatching {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject
            if (obj["ok"]?.jsonPrimitive?.content != "true") return PairingResult.Failed
            obj["fingerprint"]?.jsonPrimitive?.content
        }.getOrNull()
        return if (fingerprint != null && FINGERPRINT.matches(fingerprint)) {
            PairingResult.Paired(fingerprint)
        } else {
            PairingResult.Failed
        }
    }

    companion object {
        const val DOMAIN = "karga-pair-v1"
        const val VERSION = 1
        const val JOIN_PATH = "/v1/pair"
        private val FINGERPRINT = Regex("^[0-9a-f]{16}$")
    }
}

/** OkHttp transport. Plain HTTP is allowed only to the tailnet host the QR names. */
class OkHttpPairingTransport(private val client: OkHttpClient) : PairingTransport {
    override fun post(url: String, jsonBody: String): PairingHttpResponse {
        val request = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON))
            .build()
        return client.newCall(request).execute().use { response ->
            PairingHttpResponse(response.code, response.peekBody(MAX_RESPONSE).string())
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_RESPONSE = 4096L
    }
}

/**
 * Short, fixed text for each outcome. Server wording is never shown: the server's
 * strings are not a UI contract, and the category is what the user can act on.
 */
fun PairingResult.userMessage(): String = when (this) {
    is PairingResult.Paired -> "Paired"
    is PairingResult.Refused -> when (reason) {
        Refusal.BadRequest -> "This pairing request was refused. Create a new code and try again."
        Refusal.SignatureRejected -> "This device could not prove its key. Try again."
        Refusal.NoSession -> "This code was already used or is not active. Create a new code."
        Refusal.Expired -> "This code expired. Create a new code."
        Refusal.RateLimited -> "Too many attempts. Wait a moment and try again."
        Refusal.AlreadyPaired -> "This phone is already paired with this server."
    }
    PairingResult.Failed -> "Could not reach the server. Check the tailnet connection and try again."
}
