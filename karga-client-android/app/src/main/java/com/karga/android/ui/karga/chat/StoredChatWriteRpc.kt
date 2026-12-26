package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.RpcError
import com.karga.android.net.GatewayClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * One write to the verified saved session (F17.05): `session.resume` for the fences and the wire, then the write. Hermes
 * 1.0's session authority says so in `info.desktop_protocol` and answers `session.mutate`, fenced by the revision and,
 * where the operation asks it ([fencesGeneration]), by the generation; an older gateway answers its legacy verb. The
 * write is retained word for word while its answer may be lost: the same key on the same connection sends it again,
 * and the authority answers an exact repeat from its receipt. [StoredChatRenameRpc] and [StoredChatDeleteRpc] name the
 * operation, its payload, the generation and how each answer is read.
 */
internal abstract class StoredChatWriteRpc<R> {
    /** The write as it went out. [fenced]: the authority's, behind the revision (and the generation where asked). */
    protected data class Write(val connection: Any, val id: String, val subject: String, val key: String, val method: String, val params: JsonObject) {
        val fenced: Boolean get() = method == "session.mutate"
    }

    private var retained: Write? = null

    /** The session authority's name of the write. */
    protected abstract val operation: String

    /** The older gateway's verb. */
    protected abstract val legacyMethod: String

    /** Whether the authority fences this write by the generation too, which it requires for it. */
    protected open val fencesGeneration: Boolean get() = false

    /** Whether a fence refusal that carries the fresh fences is tried once more, under a request id of its own. */
    protected open val retriesOnFenceRefusal: Boolean get() = false

    /** Whether a write kept under the same key from another connection is made anew there (its fences read again), or is left unconfirmed. */
    protected open val anewOnNewConnection: Boolean get() = false

    protected abstract val unconfirmed: R

    /** The session authority's write: [requestKey] is the wire's request id, [subject] what the write is about. */
    protected abstract fun authorityParams(id: String, requestKey: String, subject: String, revision: Long, generation: Long?): JsonObject

    /** The older gateway's write; [runtime] is the session the resume answered. */
    protected abstract fun legacyParams(id: String, runtime: String, subject: String): JsonObject

    /** The answer to the write, once it is not a refusal ([result] null: no object to read). */
    protected abstract fun read(write: Write, result: JsonObject?): R

    /** A refused write. */
    protected abstract fun refused(write: Write, error: RpcError): R

    /** The resume gave no snapshot to write behind: refused ([error]), or not one of the chat named. */
    protected abstract fun noSnapshot(error: RpcError?): R

    /**
     * The write of [subject] to the chat [id] under [key]. A write kept under [key] goes again word for word when it is
     * the same chat, the same subject and the same connection; another key, or (where [anewOnNewConnection]) another
     * connection, reads the fences again and writes anew, under a request id of its own.
     */
    protected suspend fun write(gateway: GatewayClient.BoundRequests, id: String, key: String, subject: String): R {
        val kept = retained?.takeIf { it.key == key }
        if (kept != null && (kept.id != id || kept.subject != subject)) return unconfirmed
        // a write made anew behind fences read again takes a request id of its own: the same one behind other fences is a conflict
        var requestKey = if (kept != null && kept.connection !== gateway.connection) UUID.randomUUID().toString() else key
        var write = when {
            kept == null -> null
            kept.connection === gateway.connection -> kept
            anewOnNewConnection -> null
            else -> return unconfirmed
        }
        var triedAgain = false
        while (true) {
            if (write == null) {
                val resume = gateway.request("session.resume", buildJsonObject {
                    put("session_id", id)
                    put("defer_history", true)
                    put("omit_messages", true)
                }).frame
                val snapshot = resume.result as? JsonObject
                val runtime = snapshot?.text("session_id")?.takeIf { it.isNotBlank() }
                val info = snapshot?.get("info") as? JsonObject
                val desktop = info?.text("desktop_protocol")
                val revision = (snapshot?.get("revision") as? JsonPrimitive)?.longOrNull
                val generation = (snapshot?.get("execution_generation") as? JsonPrimitive)?.longOrNull
                write = when {
                    snapshot == null || runtime == null -> return noSnapshot(resume.error)
                    desktop == "hermes-gateway-v1" -> {
                        if (snapshot.text("stored_session_id") != id || runtime != id || revision == null || revision < 0 ||
                            (fencesGeneration && (generation == null || generation < 0))
                        ) return noSnapshot(resume.error)
                        Write(gateway.connection, id, subject, key, "session.mutate", authorityParams(id, requestKey, subject, revision, generation))
                    }
                    snapshot.text("session_key") == id && !snapshot.containsKey("revision") && desktop == null ->
                        Write(gateway.connection, id, subject, key, legacyMethod, legacyParams(id, runtime, subject))
                    else -> return noSnapshot(resume.error)
                }
            }
            retained = write
            val reply = gateway.request(write.method, write.params).frame
            val error = reply.error
            if (error != null) {
                // a fence refusal carries the fresh fences (`gateway/session_controls.py`, `mutate`): once more behind them
                val fresh = if (write.fenced && retriesOnFenceRefusal && !triedAgain) freshFences(error) else null
                if (fresh != null) {
                    triedAgain = true
                    requestKey = UUID.randomUUID().toString()
                    write = write.copy(params = authorityParams(id, requestKey, subject, fresh.first, fresh.second))
                    continue
                }
                val outcome = refused(write, error)
                if (outcome != unconfirmed) retained = null
                return outcome
            }
            val outcome = read(write, reply.result as? JsonObject)
            if (outcome != unconfirmed) retained = null
            return outcome
        }
    }

    /** The revision and the generation a refusal carries, when it carries both. */
    private fun freshFences(error: RpcError): Pair<Long, Long>? {
        if (!error.says("revision_conflict") && !error.says("stale_generation")) return null
        val data = error.data as? JsonObject ?: return null
        val revision = (data["revision"] as? JsonPrimitive)?.longOrNull ?: return null
        val generation = (data["execution_generation"] as? JsonPrimitive)?.longOrNull ?: return null
        return revision to generation
    }

    protected fun RpcError.says(reason: String): Boolean = (data as? JsonObject)?.text("reason").equals(reason, ignoreCase = true)

    /** The string [field] names, when it is one. */
    protected fun JsonObject.text(field: String): String? = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
