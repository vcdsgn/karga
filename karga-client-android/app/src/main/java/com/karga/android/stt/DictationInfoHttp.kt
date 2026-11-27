package com.karga.android.stt

import com.karga.android.net.SttSettings
import com.karga.android.ui.karga.chat.DictationInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** F25.05: what the paired server says about its speech (`GET <dictation base>/v1/info`). Null on any failure. */
class DictationInfoHttp(
    private val settings: () -> SttSettings,
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build(),
) {
    suspend fun fetch(): DictationInfo? = withContext(Dispatchers.IO) {
        val current = settings()
        if (!current.isEnabled) return@withContext null
        val request = Request.Builder()
            .url(current.baseUrl.trimEnd('/') + PATH)
            .header("Authorization", "Bearer ${current.token}")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { r -> if (r.isSuccessful) parse(r.body.string()) else null }
        }.getOrNull()
    }

    companion object {
        /** MUST match `karga-core/src/proxy.rs`, under the dictation base URL. */
        const val PATH = "/v1/info"

        fun parse(body: String): DictationInfo? = runCatching {
            val o = Json.parseToJsonElement(body).jsonObject
            DictationInfo(
                provider = o["provider"]!!.jsonPrimitive.content,
                model = o["model"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                role = o["role"]?.jsonPrimitive?.contentOrNull,
                speedDots = o["speed_dots"]?.jsonPrimitive?.intOrNull,
                accuracyDots = o["accuracy_dots"]?.jsonPrimitive?.intOrNull,
                speedX = o["speed_x"]?.jsonPrimitive?.doubleOrNull,
                host = o["host"]?.jsonPrimitive?.contentOrNull,
            )
        }.getOrNull()
    }
}
