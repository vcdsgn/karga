package com.karga.android.ui.karga.chat

import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.RpcError
import com.karga.android.net.GatewayClient
import com.karga.android.net.Refusal
import com.karga.android.net.refusal
import com.karga.android.ui.chat.ChatBranchResult
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * BL-21: Branch from here is one fenced write on the session authority: `session.mutate` with `operation: "branch"` and
 * the reply's row as `through_message_id`, which copies the chat's active transcript up to that row into a new chat.
 * A class of its own, as [StoredChatRenameRpc] is, for the chat on screen ([GatewayChatPort.branchAt]); the port lends
 * it the client's fence and the chat's id after a read or a resume.
 *
 * The request id is kept per attempt and the write goes again word for word while its answer is missing: a write the
 * server may have made is never made twice under another id. A refusal on the fences gets one retry under fresh ones
 * and a new id; a chat the server does not hold under the phone's id, or a socket not attached to it, is resumed once
 * and asked again. A client that holds no fence for the chat yet (it reconnected, or the chat was opened since) reads
 * the chat once for it before the first write; a server that names none is one without the write. Nothing else is
 * tried: no other route and no fallback (K37).
 */
internal class ReplyBranchRpc {
    /** What the write needs of the port: the fence the client holds, and the chat's id after a read or a resume. */
    internal interface Fences {
        /** The fence the client holds for the chat; null when it holds none. */
        fun fence(sessionId: String): GatewayClient.SessionFence?

        /** Counters the server gave for the chat (a refusal's or an answer's), learned as the client's. */
        fun learn(sessionId: String, revision: Long, generation: Long)

        /** Reads the chat again without its rows, which teaches the client its fence; answers the id it goes by now. A refusal is thrown as it came. */
        suspend fun reread(sessionId: String): String

        /** The chat was refused as gone, or the socket as not attached to it: resumed from the stored id. */
        suspend fun recover(): String
    }

    private class Attempt(val requestId: String, val revision: Long, val generation: Long)

    private data class Write(val sessionId: String, val row: Long, val requestKey: String)

    /** Each attempt whose answer is missing, by what names it: sent again as it went until it is answered. */
    private val retained = HashMap<Write, Attempt>()

    /** The write under way for an attempt, for the taps that came while it was. */
    private val underWay = HashMap<Write, CompletableDeferred<ChatBranchResult>>()

    /**
     * Branches the chat [sessionId] at [row]. [requestKey] names the attempt: under the same key, a write whose answer
     * is missing goes again word for word, and a tap that comes while one is under way is answered by that one.
     */
    suspend fun branch(gateway: GatewayClient.BoundRequests, sessionId: String, row: Long, requestKey: String, fences: Fences): ChatBranchResult {
        val who = Write(sessionId, row, requestKey)
        underWay[who]?.let { return it.await() }
        val done = CompletableDeferred<ChatBranchResult>()
        underWay[who] = done
        try {
            val result = write(gateway, who, fences)
            done.complete(result)
            return result
        } catch (failure: Throwable) {
            // the taps that came meanwhile are not left waiting on a write that did not end
            done.complete(ChatBranchResult.Unconfirmed)
            throw failure
        } finally {
            underWay.remove(who)
        }
    }

    private suspend fun write(gateway: GatewayClient.BoundRequests, who: Write, fences: Fences): ChatBranchResult {
        var sessionId = who.sessionId
        var attempt: Attempt = retained[who] ?: run {
            // no fence held is not a server without the write: a client that reconnected may hold none yet. The chat is
            // read once for it, as for a refusal that carries no counters
            if (fences.fence(sessionId) == null) {
                sessionId = try {
                    fences.reread(sessionId)
                } catch (refused: RpcException) {
                    return ChatBranchResult.Rejected
                }
            }
            start(sessionId, fences)?.also { retained[who] = it } ?: return ChatBranchResult.Unsupported
        }
        for (round in 0..1) {
            val response = try {
                gateway.request("session.mutate", buildJsonObject {
                    put("session_id", sessionId)
                    put("request_id", attempt.requestId)
                    put("expected_revision", attempt.revision)
                    put("expected_generation", attempt.generation)
                    put("operation", "branch")
                    put("payload", buildJsonObject { put("through_message_id", who.row) })
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // the answer is missing, not the write: the attempt stays, and goes again word for word
                return ChatBranchResult.Unconfirmed
            }
            val error = response.frame.error
            if (error == null) {
                val result = response.frame.result as? JsonObject
                val child = result?.get("branched_session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val ofThisChat = result != null && result.get("session_id")?.jsonPrimitive?.contentOrNull == sessionId &&
                    result.get("operation")?.jsonPrimitive?.contentOrNull == "branch"
                // an answer that is not the branch's says nothing of the write: it stays for a repeat under its key
                if (child == null || !ofThisChat) return ChatBranchResult.Unconfirmed
                retained.remove(who)
                val revision = result["revision"]?.jsonPrimitive?.longOrNull
                val generation = result["execution_generation"]?.jsonPrimitive?.longOrNull
                if (revision != null && generation != null) fences.learn(sessionId, revision, generation)
                return ChatBranchResult.Created(child)
            }
            // a refusal is an answer: the write was not made under that id
            retained.remove(who)
            val reason = reasonOf(error)
            if (error.code == METHOD_NOT_FOUND || reason == RUNTIME_COORDINATION_REQUIRED) return ChatBranchResult.Unsupported
            if (round == 0 && reason in FENCE_REFUSALS) {
                val data = error.data as? JsonObject
                val revision = data?.get("revision")?.jsonPrimitive?.longOrNull
                val generation = data?.get("execution_generation")?.jsonPrimitive?.longOrNull
                if (revision != null && generation != null) {
                    fences.learn(sessionId, revision, generation)
                } else {
                    sessionId = try {
                        fences.reread(sessionId)
                    } catch (refused: RpcException) {
                        return ChatBranchResult.Rejected
                    }
                }
            } else if (round == 0 && (error.refusal() == Refusal.Gone || error.refusal() == Refusal.AttachFirst)) {
                sessionId = try {
                    fences.recover()
                } catch (refused: RpcException) {
                    return ChatBranchResult.Rejected
                }
            } else {
                return ChatBranchResult.Rejected
            }
            // asked once more, under the fences the client holds now and an id of its own
            attempt = start(sessionId, fences)?.also { retained[who] = it } ?: return ChatBranchResult.Unsupported
        }
        return ChatBranchResult.Rejected
    }

    /** A new attempt under the fence the client holds for the chat; null when it holds none. */
    private fun start(sessionId: String, fences: Fences): Attempt? =
        fences.fence(sessionId)?.let { Attempt(UUID.randomUUID().toString(), it.revision, it.executionGeneration) }

    private fun reasonOf(error: RpcError): String? =
        (error.data as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: error.message.takeIf { it.isNotBlank() }

    private companion object {
        /** JSON-RPC method not found: a gateway that predates `session.mutate`. */
        const val METHOD_NOT_FOUND = -32601

        /** Hermes' refusals on the fences a write names (`_mutation_publish.py`), each carrying or sharing the current counters. */
        val FENCE_REFUSALS = setOf("revision_conflict", "stale_revision", "stale_generation")

        /** Not a local chat Hermes may branch (`session_mutations.py`): another runtime holds it. */
        const val RUNTIME_COORDINATION_REQUIRED = "runtime_coordination_required"
    }
}
