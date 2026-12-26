package com.karga.android.ui.karga.chat

import com.karga.android.contract.RpcException
import com.karga.android.contract.GatewayFrame
import com.karga.android.net.GatewayClient
import com.karga.android.ui.chat.ContextCompression
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * BL-65: Compress conversation is one fenced write on the session authority: `session.mutate` with `operation: "compress"`
 * and an empty payload (Hermes 1.1.0: `session_mutations.py`, `session_mutation_compress.py`). `session.compress` is not
 * on that wire (-32601); the older one keeps it, in the port. A class of its own, as [ReplyBranchRpc] is, for the chat on
 * screen ([GatewayChatPort.compressContext]): the port lends it the client's fence, the chat's id after a read or a
 * resume, and the wire.
 *
 * The answer comes when a model has written a summary, from seconds to minutes: the request has a limit of its own,
 * not the client's. A timeout and a lost socket are Unconfirmed, and nothing is sent again by itself: an exact repeat of
 * a committed write answers its receipt, but a repeat while the first still works would write a second summary. One
 * retry on a fence refusal only, under the fresh fences and a request id of its own. A tap that comes while one is under
 * way is answered by that one.
 */
internal class ContextCompressRpc {
    /** What the write needs of the port: the fence the client holds, and the chat's id after a read or a resume. */
    internal interface Fences {
        /** The fence the client holds for the chat; null when it holds none. */
        fun fence(sessionId: String): GatewayClient.SessionFence?

        /** Counters the server gave for the chat (a refusal's or an answer's), learned as the client's. */
        fun learn(sessionId: String, revision: Long, generation: Long)

        /** Reads the chat again without its rows, which teaches the client its fence; answers the id it goes by now. A refusal is thrown as it came. */
        suspend fun reread(sessionId: String): String

        /** The write went out under the generation [generation] and its answer is missing: kept, so that a read since which moved the generation says it was done. */
        fun lost(sessionId: String, generation: Long)
    }

    /** The socket as it is now: one call, waited for up to [timeoutMs]. A refusal is the frame's error; a lost answer throws. */
    internal interface Wire {
        suspend fun request(method: String, params: JsonObject, timeoutMs: Long): GatewayFrame.Response
    }

    /** The write under way for the chat, for the taps that came while it was. */
    private val underWay = HashMap<String, CompletableDeferred<ContextCompression>>()

    /** Whether a compression of the chat [sessionId] is under way, so a tap meanwhile is answered by it. */
    fun underWay(sessionId: String): Boolean = underWay.containsKey(sessionId)

    /**
     * Compresses the chat [sessionId]. [Done][ContextCompression.Done] carries no numbers: the port reads the counters
     * around the write. A read or a write that did not answer is Unconfirmed.
     */
    suspend fun compress(wire: Wire, sessionId: String, fences: Fences): ContextCompression {
        underWay[sessionId]?.let { return it.await() }
        val done = CompletableDeferred<ContextCompression>()
        underWay[sessionId] = done
        try {
            val result = write(wire, sessionId, fences)
            done.complete(result)
            return result
        } catch (failure: Throwable) {
            // the taps that came meanwhile are not left waiting on a write that did not end
            done.complete(ContextCompression.Unconfirmed)
            throw failure
        } finally {
            underWay.remove(sessionId)
        }
    }

    private class Attempt(val requestId: String, val revision: Long, val generation: Long)

    private suspend fun write(wire: Wire, sessionId: String, fences: Fences): ContextCompression {
        var sid = sessionId
        // no fence held is not a server without the write: a client that reconnected may hold none yet. The chat is
        // read once for it
        var attempt = start(sid, fences) ?: run {
            sid = reread(fences, sid) ?: return ContextCompression.Failed(null)
            start(sid, fences) ?: return ContextCompression.Failed(null)
        }
        for (round in 0..1) {
            val response = try {
                wire.request("session.mutate", buildJsonObject {
                    put("session_id", sid)
                    put("request_id", attempt.requestId)
                    put("expected_revision", attempt.revision)
                    put("expected_generation", attempt.generation)
                    put("operation", "compress")
                    put("payload", buildJsonObject {})
                }, TIMEOUT_MS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // the answer is missing, not the write: nothing is claimed, and nothing goes again
                fences.lost(sid, attempt.generation)
                return ContextCompression.Unconfirmed
            }
            val error = response.frame.error
            if (error == null) {
                val result = response.frame.result as? JsonObject ?: return lost(sid, attempt, fences)
                val outcome = answerOf(sid, result, fences)
                return if (outcome == ContextCompression.Unconfirmed) lost(sid, attempt, fences) else outcome
            }
            // a refusal is an answer: nothing was written under that id
            val reason = (error.data as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            if (error.code == METHOD_NOT_FOUND) return ContextCompression.Failed(null)
            if (reason == "session_busy") return ContextCompression.Busy
            if (round != 0 || reason !in FENCE_REFUSALS) return ContextCompression.Failed(null)
            val data = error.data as? JsonObject
            val revision = data?.get("revision")?.jsonPrimitive?.longOrNull
            val generation = data?.get("execution_generation")?.jsonPrimitive?.longOrNull
            if (revision != null && generation != null) {
                fences.learn(sid, revision, generation)
            } else {
                sid = reread(fences, sid) ?: return ContextCompression.Failed(null)
            }
            // asked once more, under the fences the client holds now and an id of its own
            attempt = start(sid, fences) ?: return ContextCompression.Failed(null)
        }
        return ContextCompression.Failed(null)
    }

    /**
     * The answer to the write. Done unless Hermes says nothing was written: a noop (nothing to compress, no revision), or
     * a summary the model could not write, which comes back as a summary whose flags and headline say so
     * (`manual_compression_feedback.py`).
     */
    private fun answerOf(sessionId: String, result: JsonObject, fences: Fences): ContextCompression {
        if (result["session_id"]?.jsonPrimitive?.contentOrNull != sessionId || result["operation"]?.jsonPrimitive?.contentOrNull != "compress") {
            // an answer that is not the compression's says nothing of the write
            return ContextCompression.Unconfirmed
        }

        val revision = result["revision"]?.jsonPrimitive?.longOrNull
        val generation = result["execution_generation"]?.jsonPrimitive?.longOrNull
        if (revision != null && generation != null) fences.learn(sessionId, revision, generation)
        val summary = result["summary"] as? JsonObject
        val headline = summary?.get("headline")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (result["status"]?.jsonPrimitive?.contentOrNull == "noop" || summary?.get("noop")?.jsonPrimitive?.booleanOrNull == true) {
            return ContextCompression.Noop
        }
        val notWritten = summary?.let { s -> NOT_WRITTEN.any { s[it]?.jsonPrimitive?.booleanOrNull == true } } == true
        if (notWritten) return ContextCompression.Failed(headline)
        return ContextCompression.Done(before = null, after = null, removed = null)
    }

    /** An answer that says nothing of the write: kept as one that is missing, under the generation the write was fenced by. */
    private fun lost(sessionId: String, attempt: Attempt, fences: Fences): ContextCompression {
        fences.lost(sessionId, attempt.generation)
        return ContextCompression.Unconfirmed
    }

    /** The chat read once for its fence; null when the read was refused. */
    private suspend fun reread(fences: Fences, sessionId: String): String? =
        try {
            fences.reread(sessionId)
        } catch (refused: RpcException) {
            null
        }

    /** A new attempt under the fence the client holds for the chat; null when it holds none. */
    private fun start(sessionId: String, fences: Fences): Attempt? =
        fences.fence(sessionId)?.let { Attempt(UUID.randomUUID().toString(), it.revision, it.executionGeneration) }

    private companion object {
        /** How long the answer is waited for: a summary is a model's work, from seconds to minutes. */
        const val TIMEOUT_MS = 5 * 60_000L

        /** JSON-RPC method not found. */
        const val METHOD_NOT_FOUND = -32601

        /** Hermes' refusals on the fences a write names (`_mutation_publish.py`, `_runtime_guards.py`), each carrying or sharing the current counters. */
        val FENCE_REFUSALS = setOf("revision_conflict", "stale_revision", "stale_generation")

        /** The summary's flags for a compression that wrote nothing (`summarize_manual_compression`): a summary that failed, was aborted, was blocked by a data policy, or would have grown the chat. */
        val NOT_WRITTEN = listOf("aborted", "blocked_by_data_policy", "refused_would_grow")
    }
}
