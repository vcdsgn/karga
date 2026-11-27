package com.karga.android.stt

import com.karga.android.net.SttSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * K07 clean-up through the paired server (`POST <dictation base>/v1/cleanup`, karga-core `dictation/cleanup.rs`):
 * the raw transcript in, the cleaned text out, with the same per-phone token as audio. Null on any failure, so the
 * draft keeps the raw words as "Not refined". Text is never logged.
 */
class DictationCleanupHttp(
    private val settings: () -> SttSettings,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun refine(text: String): String? = withContext(Dispatchers.IO) {
        val current = settings()
        if (!current.isEnabled || !current.cleanup || text.isBlank()) return@withContext null
        val body = buildJsonObject { put("text", JsonPrimitive(text)) }.toString()
        val request = Request.Builder()
            .url(current.baseUrl.trimEnd('/') + PATH)
            .header("Authorization", "Bearer ${current.token}")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                parse(response.body.string())
            }
        }.getOrNull()
    }

    companion object {
        /** MUST match the route in `karga-core/src/proxy.rs`, under the dictation base URL. */
        const val PATH = "/v1/cleanup"
        /** The server allows Hermes 45 s; a little more here so its answer is the one that decides. */
        const val CALL_TIMEOUT_SECONDS = 50L

        fun parse(body: String): String? = runCatching {
            Json.parseToJsonElement(body).jsonObject["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
