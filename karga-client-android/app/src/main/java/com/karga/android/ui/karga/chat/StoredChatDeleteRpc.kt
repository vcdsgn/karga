package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.RpcError
import com.karga.android.net.GatewayClient
import com.karga.android.net.Refusal
import com.karga.android.net.refusal
import com.karga.android.ui.chat.ChatDeleteResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Delete the verified saved session (BL-24). On the session authority's wire the operation is `session.mutate
 * operation=delete`, fenced by the revision and the generation (`gateway/session_mutations.py`): a turn that runs or
 * waits in the chat refuses it as `session_busy`, a chat the server no longer has is deleted (`not_found`: also the
 * end of a write whose answer was lost), and a fence refusal carries the fresh fences, for one try more. `session.delete`
 * does not exist there (-32601: the legacy handler is kept out on purpose, `tui_gateway/ws_legacy_fallback.py`); on an
 * older gateway it is the verb, by the saved key, refused with 4023 while the chat is active.
 */
internal class StoredChatDeleteRpc : StoredChatWriteRpc<ChatDeleteResult>() {
    override val operation get() = "delete"
    override val legacyMethod get() = "session.delete"
    override val fencesGeneration: Boolean get() = true
    override val retriesOnFenceRefusal: Boolean get() = true

    // the write of another connection may have gone through: read the fences again, and a chat gone is Deleted
    override val anewOnNewConnection: Boolean get() = true
    override val unconfirmed get() = ChatDeleteResult.Unconfirmed

    suspend fun delete(gateway: GatewayClient.BoundRequests, id: String, key: String): ChatDeleteResult =
        write(gateway, id, key, subject = "")

    override fun authorityParams(id: String, requestKey: String, subject: String, revision: Long, generation: Long?): JsonObject = buildJsonObject {
        put("session_id", id)
        put("request_id", requestKey)
        put("expected_revision", revision)
        put("expected_generation", generation)
        put("operation", operation)
        put("payload", buildJsonObject {})
    }

    // the verb compares the key to the chat's `session_key`: the saved id, not the runtime session the resume answered
    override fun legacyParams(id: String, runtime: String, subject: String): JsonObject = buildJsonObject { put("session_id", id) }

    override fun noSnapshot(error: RpcError?): ChatDeleteResult =
        if (error?.refusal() == Refusal.Gone) ChatDeleteResult.Deleted else ChatDeleteResult.Rejected

    override fun refused(write: Write, error: RpcError): ChatDeleteResult = when {
        error.refusal() == Refusal.Gone -> ChatDeleteResult.Deleted
        // a turn runs or waits (`require_idle`), or its fate is unknown; on the older wire, the chat is active
        error.says("session_busy") || error.says("unknown_execution") || error.code == 4023 -> ChatDeleteResult.Busy
        else -> ChatDeleteResult.Rejected
    }

    override fun read(write: Write, result: JsonObject?): ChatDeleteResult = when {
        !write.fenced -> if (result?.text("deleted") == write.id) ChatDeleteResult.Deleted else ChatDeleteResult.Unconfirmed
        result == null || result.text("session_id") != write.id || result.text("operation") != operation -> ChatDeleteResult.Unconfirmed
        (result["deleted_ids"] as? JsonArray)?.any { (it as? JsonPrimitive)?.content == write.id } == true -> ChatDeleteResult.Deleted
        else -> ChatDeleteResult.Unconfirmed
    }
}
