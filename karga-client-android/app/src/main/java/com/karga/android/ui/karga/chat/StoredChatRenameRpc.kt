package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.RpcError
import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ChatRenameResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Rename only the verified saved session; the fences, the wire and the retained write are [StoredChatWriteRpc]'s. */
internal class StoredChatRenameRpc : StoredChatWriteRpc<ChatRenameResult>() {
    override val operation get() = "rename"
    override val legacyMethod get() = "session.title"
    override val unconfirmed get() = ChatRenameResult.Unconfirmed

    suspend fun rename(gateway: GatewayClient.BoundRequests, id: String, title: String, key: String): ChatRenameResult =
        write(gateway, id, key, title)

    override fun authorityParams(id: String, requestKey: String, subject: String, revision: Long, generation: Long?): JsonObject = buildJsonObject {
        put("session_id", id)
        put("request_id", requestKey)
        put("expected_revision", revision)
        put("operation", operation)
        put("payload", buildJsonObject { put("title", subject) })
    }

    override fun legacyParams(id: String, runtime: String, subject: String): JsonObject = buildJsonObject {
        put("session_id", runtime)
        put("title", subject)
    }

    override fun read(write: Write, result: JsonObject?): ChatRenameResult {
        val confirmed = result?.text("title")?.takeIf { it.isNotBlank() }
        return when {
            write.fenced && (result == null || result.text("session_id") != write.id || result.text("operation") != operation ||
                (result["revision"] as? JsonPrimitive)?.longOrNull == null) -> ChatRenameResult.Unconfirmed
            (result?.get("pending") as? JsonPrimitive)?.booleanOrNull == true -> ChatRenameResult.Unconfirmed
            confirmed != null -> ChatRenameResult.Renamed(confirmed)
            else -> ChatRenameResult.Unconfirmed
        }
    }

    override fun refused(write: Write, error: RpcError): ChatRenameResult =
        if (error.code == -32601) ChatRenameResult.Unavailable else ChatRenameResult.Rejected

    override fun noSnapshot(error: RpcError?): ChatRenameResult = ChatRenameResult.Unavailable
}
