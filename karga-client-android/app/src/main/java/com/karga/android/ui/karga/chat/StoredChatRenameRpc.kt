package com.karga.android.ui.karga.chat

import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ChatRenameResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Rename only the verified saved session. Retain the exact write for an ambiguous same-socket retry. */
internal class StoredChatRenameRpc {
    private data class Write(
        val connection: Any,
        val id: String,
        val title: String,
        val key: String,
        val method: String,
        val params: JsonObject,
    )

    private var retained: Write? = null

    suspend fun rename(
        gateway: GatewayClient.BoundRequests,
        id: String,
        title: String,
        key: String,
    ): ChatRenameResult {
        val previous = retained?.takeIf { it.key == key }
        if (previous != null && (previous.connection !== gateway.connection || previous.id != id || previous.title != title)) {
            return ChatRenameResult.Unconfirmed
        }
        val write = previous ?: run {
            val snapshot = gateway.request("session.resume", buildJsonObject {
                put("session_id", id)
                put("defer_history", true)
                put("omit_messages", true)
            }).frame.result as? JsonObject ?: return ChatRenameResult.Unavailable
            val runtime = snapshot.text("session_id")?.takeIf { it.isNotBlank() } ?: return ChatRenameResult.Unavailable
            val info = snapshot["info"] as? JsonObject
            if (info?.text("desktop_protocol") == "hermes-gateway-v1") {
                val revision = (snapshot["revision"] as? JsonPrimitive)?.longOrNull
                if (snapshot.text("stored_session_id") != id || runtime != id || revision == null || revision < 0) {
                    return ChatRenameResult.Unavailable
                }
                Write(gateway.connection, id, title, key, "session.mutate", buildJsonObject {
                    put("session_id", id)
                    put("request_id", key)
                    put("expected_revision", revision)
                    put("operation", "rename")
                    put("payload", buildJsonObject { put("title", title) })
                })
            } else {
                if (snapshot.text("session_key") != id || snapshot.containsKey("revision") || info?.text("desktop_protocol") != null) {
                    return ChatRenameResult.Unavailable
                }
                Write(gateway.connection, id, title, key, "session.title", buildJsonObject {
                    put("session_id", runtime)
                    put("title", title)
                })
            }
        }
        retained = write
        val reply = gateway.request(write.method, write.params).frame
        val result = reply.result as? JsonObject
        val confirmed = result?.text("title")?.takeIf { it.isNotBlank() }
        val outcome = when {
            reply.error?.code?.toInt() == -32601 -> ChatRenameResult.Unavailable
            reply.error != null -> ChatRenameResult.Rejected
            write.method == "session.mutate" &&
                (result == null || result.text("session_id") != id || result.text("operation") != "rename" ||
                    (result["revision"] as? JsonPrimitive)?.longOrNull == null) -> ChatRenameResult.Unconfirmed
            (result?.get("pending") as? JsonPrimitive)?.booleanOrNull == true -> ChatRenameResult.Unconfirmed
            confirmed != null -> ChatRenameResult.Renamed(confirmed)
            else -> ChatRenameResult.Unconfirmed
        }
        if (outcome != ChatRenameResult.Unconfirmed) retained = null
        return outcome
    }

    private fun JsonObject.text(field: String): String? =
        (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
