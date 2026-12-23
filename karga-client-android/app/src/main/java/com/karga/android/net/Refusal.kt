package com.karga.android.net

import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.RpcError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a refusal of a session verb means for the chat it names. Hermes 1.0 answers every one with code 4001 and
 * says why in `data.reason` and in `message` (`gateway/session_controls.py`); older gateways said `session not
 * found`, under 4001 or 4007; 5001 is Hermes' "not ready". One reading of it for the chat port, the client and the
 * cron channel, which each read a 4001 their own way before: a socket that was not attached to the chat
 * (`permission_denied`, "resume required") was taken for a chat the server no longer had, and the message went into
 * a new chat, where the bot knew nothing of the conversation (BL-07).
 */
enum class Refusal {
    /** The server no longer has the chat: nothing of it can be asked. */
    Gone,

    /** The chat is there, but this socket is not attached to the runtime that holds it: resume it, then ask again. */
    AttachFirst,

    /** The server cannot answer now, and can later: ask the same again in a moment. */
    TryLater,

    /** The server will answer the same again: the request itself is refused. */
    Refused,
}

fun RpcException.refusal(): Refusal = refusalOf(code, data, rpcMessage)

fun RpcError.refusal(): Refusal = refusalOf(code, data, message)

/**
 * BL-12: whether Hermes refused this call for [reason], which it names in `data.reason` and in its message
 * ([refusalOf]). [Refusal.Refused] lumps the rest together; the chat port reads a submit's `invalid_params` by it.
 */
fun RpcException.refusalIs(reason: String): Boolean {
    val fields = data as? JsonObject
    val named = fields?.get("reason").let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: rpcMessage
    return code == GONE && named.equals(reason, ignoreCase = true)
}

/** A chat the server no longer has: Hermes 1.0's code for every refusal, and the older gateways' for this one. */
private const val GONE = 4001
private const val GONE_OLDER_GATEWAY = 4007

/** Hermes' "not ready": the store is unavailable (`gateway/session_controls.py`, the store failures). */
private const val NOT_READY = 5001

/** Hermes' reasons for a server that cannot answer now (`AuthorityRefusal`, the drain and the retirement). */
private val TRY_LATER_REASONS = setOf("runtime_draining", "runtime_retired", "storage_unavailable")

/** The words of a refusal, as the screen shows them: Hermes' message, and the detail it named beside the reason. */
internal fun RpcException.refusalText(): String {
    val detail = (data as? JsonObject)?.get("detail")?.let { (it as? JsonPrimitive)?.takeIf { it.isString } }?.content
    return if (detail.isNullOrBlank()) rpcMessage else "$rpcMessage: $detail"
}

private fun refusalOf(code: Int, data: JsonElement?, message: String?): Refusal {
    val fields = data as? JsonObject
    fun field(key: String): String? = (fields?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    fun String?.isReason(named: String) = this != null && equals(named, ignoreCase = true)
    fun String?.says(words: String) = this != null && contains(words, ignoreCase = true)
    // Hermes 1.0 names the reason in both; a gateway that sends it in one alone is read from that one
    val reason = field("reason") ?: message
    fun gone(wording: String?) = wording.isReason("not_found") || wording.says("session not found")

    if ((code == GONE || code == GONE_OLDER_GATEWAY) && (gone(reason) || gone(message))) return Refusal.Gone
    if (reason.isReason("stale_generation")) return Refusal.AttachFirst
    if (reason.isReason("permission_denied") &&
        (field("field") == "subscription" || field("detail").says("resume required") || message.says("resume required"))
    ) {
        return Refusal.AttachFirst
    }
    if (TRY_LATER_REASONS.any { reason.isReason(it) } || code == NOT_READY) return Refusal.TryLater
    return Refusal.Refused
}
