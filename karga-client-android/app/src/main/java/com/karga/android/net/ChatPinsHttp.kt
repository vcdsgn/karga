package com.karga.android.net

import com.karga.android.ui.chat.ChatExportResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class ChatPinsHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val challenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(18, TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).build(),
) {
    private companion object {
        const val TAG = "ChatPinsHttp"
    }
    private fun endpoint(cfg: ConnectionConfig): String = HttpUrl.Builder().scheme("http")
        .host(cfg.host.removeSurrounding("[", "]")).port(cfg.port)
        .addPathSegments("v1/chats/pins").build().toString()

    suspend fun list(): List<ChatSummary>? {
        val cfg = config()
        if (!cfg.isConfigured) return null
        val (code, payload) = request(cfg)
        if (config() != cfg || code != 200 || payload.optString("status") != "ok") {
            // 404 = this bridge does not serve the pin route (older build or opt-in unset); never silent,
            // because a pin-aware list that fails looks identical to "server doesn't support pins".
            android.util.Log.w(TAG, "pin-aware list unavailable: HTTP $code status=${payload.optString("status")}")
            return null
        }
        val rows = payload.getJSONArray("sessions")
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.getJSONObject(index)
            val title = row.getString("title")
            if (title.isBlank()) return@mapNotNull null
            ChatSummary(row.getString("id"), title, row.getDouble("started_at"), ChatPinState(
                row.getBoolean("pinned"), row.getLong("revision"), endpoint(cfg),
            ))
        }
    }

    suspend fun set(chat: ChatSummary, pinned: Boolean, requestId: String): ChatPinResult {
        val cfg = config()
        val snapshot = chat.pin ?: return ChatPinResult.Unavailable
        if (!cfg.isConfigured || endpoint(cfg) != snapshot.endpoint) return ChatPinResult.Unavailable
        val (code, payload) = request(cfg, JSONObject().put("op", "pin").put("id", chat.id).put("request_id", requestId)
            .put("revision", snapshot.revision).put("pinned", pinned).toString())
        if (config() != cfg) return ChatPinResult.Unconfirmed
        if (code == 404) return ChatPinResult.Unavailable
        if (code != 200) return ChatPinResult.Unconfirmed
        return when (payload.optString("status")) {
            "ok" -> payload.optLong("revision", -1).takeIf { it > snapshot.revision }?.let {
                ChatPinResult.Confirmed(snapshot.copy(pinned = pinned, revision = it))
            } ?: ChatPinResult.Unconfirmed
            "unavailable" -> ChatPinResult.Unavailable
            "rejected" -> ChatPinResult.Rejected
            else -> ChatPinResult.Unconfirmed
        }
    }

    /** K35: ask Hermes's own `parse_schedule` about [text]. Null when not paired. */
    internal suspend fun schedule(text: String): Pair<Int, JSONObject>? {
        val cfg = config().takeIf { it.isConfigured } ?: return null
        return request(cfg, JSONObject().put("op", "schedule").put("text", text).toString())
    }

    /**
     * K35: a one-line, human summary of what Hermes will store, built ONLY from the fields Hermes
     * returned. Nothing is inferred client-side; an unexpected shape yields an empty string so the
     * review stays silent rather than wrong.
     */
    internal fun summarizeSchedule(schedule: JSONObject, kind: String): String {
        fun s(key: String) = schedule.optString(key)
        return when (kind) {
            "interval" -> {
                val minutes = s("minutes").toIntOrNull() ?: return ""
                "Every $minutes minutes"
            }
            "cron" -> {
                val expr = s("expr")
                if (expr.isBlank()) "" else expr
            }
            "once" -> {
                val at = s("run_at")
                if (at.isBlank()) "" else "Once at $at"
            }
            else -> ""
        }
    }

    /**
     * K34: ask Hermes to render this chat as redacted Markdown. The gateway writes nothing; the
     * phone is the writer. The bridge fixes `format` and `redact` server-side, so the request carries
     * nothing but the stored id. A 404 means this bridge predates the intent shape (no export here).
     */
    suspend fun export(chat: ChatSummary): ChatExportResult {
        val cfg = config()
        if (!cfg.isConfigured) return ChatExportResult.Unavailable
        val (code, payload) = request(cfg, JSONObject().put("op", "export").put("id", chat.id).toString())
        if (config() != cfg) return ChatExportResult.Unconfirmed
        if (code == 404) return ChatExportResult.Unavailable
        if (code != 200) return ChatExportResult.Unconfirmed
        return when (payload.optString("status")) {
            "ok" -> {
                val filename = payload.optString("filename")
                val content = payload.optString("content")
                // Hermes names the file and the format; a reply that lacks either is not a transcript.
                if (filename.isBlank() || content.isEmpty() || !filename.endsWith(".md")) ChatExportResult.Unconfirmed
                else ChatExportResult.Rendered(filename, content)
            }
            "unavailable" -> ChatExportResult.Unavailable
            "rejected" -> ChatExportResult.Rejected
            else -> ChatExportResult.Unconfirmed
        }
    }

    /**
     * K37/K38: authority Branch over the owner leg. The phone sends ONLY the stored id and a
     * [requestId] it retains per attempt; it never supplies the fence. The bridge resumes the parent
     * live, reads revision+generation, and sends the fenced `session.mutate branch`; on a resend of
     * the same [requestId] it replays the exact write, so a lost reply is never a duplicate chat.
     * A 404 means this bridge predates the intent (no authority Branch here).
     */
    suspend fun branch(parentId: String, requestId: String): ChatBranchResult {
        val cfg = config()
        if (!cfg.isConfigured) return ChatBranchResult.Unconfirmed
        val (code, payload) = request(cfg, JSONObject().put("op", "branch").put("id", parentId)
            .put("request_id", requestId).toString())
        if (config() != cfg) return ChatBranchResult.Unconfirmed
        if (code == 404) return ChatBranchResult.Unsupported
        if (code != 200) return ChatBranchResult.Unconfirmed
        return when (payload.optString("status")) {
            // a real child, distinct from its parent; anything less is not a branch we can point at
            "ok" -> payload.optString("child_id").takeIf { it.isNotBlank() && it != parentId }
                ?.let { ChatBranchResult.Created(it) } ?: ChatBranchResult.Unconfirmed
            "unavailable" -> ChatBranchResult.Unconfirmed
            "rejected" -> ChatBranchResult.Rejected
            else -> ChatBranchResult.Unconfirmed
        }
    }

    private suspend fun request(cfg: ConnectionConfig, body: String? = null): Pair<Int, JSONObject> {
        val nonce = suspendCancellableCoroutine { cont ->
            challenge.fetch(cfg.challengeUrl) { result ->
                if (!cont.isActive) return@fetch
                result.fold({ cont.resume(it) }, { cont.resumeWithException(IOException(it)) })
            }
        }
        if (config() != cfg) throw IOException("Server changed")
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(endpoint(cfg)).apply {
                SidecarHandshake.headers(key, nonce).forEach { (name, value) -> header(name, value) }
                if (body != null) post(body.toRequestBody("application/json".toMediaType()))
            }.build()
            client.newCall(request).execute().use {
                it.code to if (it.isSuccessful) JSONObject(it.body.string()) else JSONObject()
            }
        }
    }
}
