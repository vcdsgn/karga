package com.karga.android.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One phone paired with a server (`GET /v1/devices`). Dates are unix seconds; null = the server never recorded it. */
data class PairedDevice(
    val name: String,
    val fingerprint: String,
    val thisPhone: Boolean,
    val pairedAt: Long?,
    val lastSeen: Long?,
)

/**
 * Flow 27: the phones on a server and "Unpair this phone" (`karga-core/src/devices.rs`). Signed exactly like
 * `/v1/stt/config`, against any paired server, not only the current one, so a server's detail and its unpair work
 * from the Servers list without switching first.
 */
class DevicesHttp(
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) {
    /** The paired phones, this phone first. Throws [IOException] on any failure; [Unpaired] when this phone was revoked. */
    @Throws(IOException::class)
    suspend fun list(server: ConnectionConfig): List<PairedDevice> = call(server, "GET", DEVICES_PATH) { code, body ->
        when {
            code == 401 -> throw Unpaired()
            code !in 200..299 -> throw IOException("device list failed: HTTP $code")
            else -> parseDevices(body)
        }
    }

    /** Revokes this phone's key on [server]. True when it is no longer paired there (204, or already gone: 401/404). */
    @Throws(IOException::class)
    suspend fun unpairSelf(server: ConnectionConfig): Boolean = call(server, "DELETE", SELF_PATH) { code, _ ->
        when (code) {
            204, 401, 404 -> true
            else -> throw IOException("unpair failed: HTTP $code")
        }
    }

    /** The server no longer accepts this phone's key. */
    class Unpaired : IOException("this phone is not paired with the server")

    /**
     * The profile the server names in its health route (K68), for any paired server. The pairing contract carries
     * none, so the phone saved `default` at pairing. Null when the server cannot be reached or does not say (a server
     * from before K68). Nothing is sent but the GET.
     */
    suspend fun ownProfile(server: ConnectionConfig): String? = health(server)?.let(::parseProfile)

    /** The server's health answer as it came (K68, K79: it names the default bot and every bot); null when unreadable. */
    suspend fun health(server: ConnectionConfig): String? {
        val request = Request.Builder()
            .url("http://${server.host}:${server.port}$HEALTH_PATH")
            .get()
            .build()
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) response.body.string() else null
                }
            }
        } catch (e: IOException) {
            null
        }
    }

    private suspend fun <T> call(server: ConnectionConfig, method: String, path: String, read: (Int, String) -> T): T {
        val nonce = suspendCancellableCoroutine { cont ->
            fetchChallenge.fetch(server.challengeUrl) { r ->
                if (!cont.isActive) return@fetch
                r.fold(
                    onSuccess = { cont.resume(it) },
                    onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
                )
            }
        }
        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("http://${server.host}:${server.port}$path")
                .method(method, null)
                .apply { SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(request).execute().use { response -> read(response.code, response.body.string()) }
        }
    }

    companion object {
        /** MUST match the routes registered in `karga-core/src/proxy.rs`. */
        const val DEVICES_PATH = "/v1/devices"
        const val SELF_PATH = "/v1/devices/self"
        const val HEALTH_PATH = "/health"
        private const val CALL_TIMEOUT_SECONDS = 15L

        /** The `profile` field of a health answer, when it is a non-blank name. */
        fun parseProfile(text: String): String? = try {
            Json.parseToJsonElement(text).jsonObject["profile"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }

        fun parseDevices(text: String): List<PairedDevice> = try {
            Json.parseToJsonElement(text).jsonObject["devices"]!!.jsonArray.map { element ->
                val o = element.jsonObject
                PairedDevice(
                    name = o["name"]!!.jsonPrimitive.content,
                    fingerprint = o["fingerprint"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    thisPhone = o["this_phone"]?.jsonPrimitive?.booleanOrNull == true,
                    pairedAt = o["paired_at"]?.jsonPrimitive?.longOrNull,
                    lastSeen = o["last_seen"]?.jsonPrimitive?.longOrNull,
                )
            }
        } catch (e: Exception) {
            throw IOException("malformed device list", e)
        }
    }
}
