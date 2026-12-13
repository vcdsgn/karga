package com.karga.android.stt

import com.karga.android.net.SttSettings
import com.karga.android.ui.karga.chat.SpeechProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The speech check (F09.06): one read-only GET of the endpoint's health route. It runs only when the user taps Retry
 * (brief K24, K25). Missing settings, or any failure, means not ready; nothing else is sent.
 *
 * [settingsArrived] suspends until this phone holds speech settings. Production passes the settings store's flow
 * (`first { it.isEnabled }`), so a server without dictation costs nothing: no polling and no request. The default
 * returns at once, for a caller with nothing to wait for.
 */
internal class SttHealthProbe(
    private val settings: () -> SttSettings,
    private val http: OkHttpClient,
    private val settingsArrived: suspend () -> Unit = {},
) : SpeechProbe {
    override suspend fun awaitSettings() = settingsArrived()

    override suspend fun confirmReady(): Boolean = withContext(Dispatchers.IO) {
        val current = settings()
        if (!current.isEnabled) return@withContext false
        val request = Request.Builder()
            .url(current.baseUrl.trimEnd('/') + "/health")
            .header("Authorization", "Bearer " + current.token)
            .get()
            .build()
        // the reason is logged (status or failure kind, never the URL's token): "not ready" alone was undiagnosable
        runCatching { http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) android.util.Log.w(TAG, "speech check: HTTP ${response.code}")
            response.isSuccessful
        } }.onFailure { android.util.Log.w(TAG, "speech check failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }
}

private const val TAG = "KargaSpeech"
