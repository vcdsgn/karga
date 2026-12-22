package com.karga.android.contract

import com.karga.android.contract.generated.RpcEvent
import com.karga.android.contract.generated.RpcError
import com.karga.android.contract.generated.RpcRequest
import com.karga.android.contract.generated.RpcResponse
import com.karga.android.contract.generated.SrqRequest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A JSON-RPC error frame answering one of our calls. */
class RpcException(
    val code: Int,
    val rpcMessage: String,
    val data: JsonElement? = null,
) : RuntimeException("rpc $code: $rpcMessage")

/** Anything the socket can hand us — the three frame kinds of PROTOCOL.md §Framing. */
sealed interface GatewayFrame {

    /** A response to one of our calls (numeric id) or to a server request ("srq-…" id). */
    data class Response(val frame: RpcResponse) : GatewayFrame

    /**
     * `method: "event"` — params.type routes to the payload model. [replayEpoch] is the epoch the frame's `seq` counts
     * in (Hermes 1.0 gives each session its own, and stamps it beside `seq`; BL-09): the generated params keep no such
     * field, so it is read here, and written again by [GatewayWire.encode].
     */
    data class Event(val frame: RpcEvent, val replayEpoch: String? = null) : GatewayFrame

    /** The agent asking V something; answered with a plain response frame. */
    data class ServerRequest(val frame: SrqRequest) : GatewayFrame
}

/**
 * Frame-level codec: shape-sniffs one text frame into a [GatewayFrame] and
 * encodes calls/answers back. Typed payload work rides on [payloadAs] /
 * [resultAs] extensions.
 */
object GatewayWire {

    private const val JSONRPC = "2.0"

    fun decode(text: String): GatewayFrame {
        val obj: JsonObject = GatewayJson.parseToJsonElement(text).jsonObject
        return when {
            "method" in obj -> {
                val method = obj.getValue("method").jsonPrimitive.content
                when (method) {
                    "event" -> GatewayFrame.Event(
                        GatewayJson.decodeFromString(RpcEvent.serializer(), text),
                        (obj["params"] as? JsonObject)?.get("replay_epoch")?.jsonPrimitive?.contentOrNull,
                    )
                    else -> GatewayFrame.ServerRequest(
                        GatewayJson.decodeFromString(SrqRequest.serializer(), text),
                    )
                }
            }
            "id" in obj -> GatewayFrame.Response(
                GatewayJson.decodeFromString(RpcResponse.serializer(), text),
            )
            else -> throw IllegalArgumentException("unrecognized frame shape; keys=${obj.keys}")
        }
    }

    fun encode(frame: GatewayFrame): String = when (frame) {
        is GatewayFrame.Response -> GatewayJson.encodeToString(RpcResponse.serializer(), frame.frame)
        is GatewayFrame.Event -> frame.replayEpoch?.let { epoch ->
            val whole = GatewayJson.encodeToJsonElement(RpcEvent.serializer(), frame.frame).jsonObject
            val params = whole["params"]?.jsonObject ?: JsonObject(emptyMap())
            val stamped = JsonObject(whole + ("params" to JsonObject(params + ("replay_epoch" to JsonPrimitive(epoch)))))
            GatewayJson.encodeToString(JsonObject.serializer(), stamped)
        } ?: GatewayJson.encodeToString(RpcEvent.serializer(), frame.frame)
        is GatewayFrame.ServerRequest -> GatewayJson.encodeToString(SrqRequest.serializer(), frame.frame)
    }

    /** Encode a client call with typed params (Framing kind 1). */
    fun <P> request(id: Long, method: String, params: P, serializer: KSerializer<P>): String =
        GatewayJson.encodeToString(
            RpcRequest.serializer(),
            RpcRequest(
                jsonrpc = JSONRPC,
                id = id,
                method = method,
                params = GatewayJson.encodeToJsonElement(serializer, params),
            ),
        )

    /** Encode a no-params client call (e.g. `ping`, `session.list` with empty params). */
    fun request(id: Long, method: String): String =
        GatewayJson.encodeToString(
            RpcRequest.serializer(),
            RpcRequest(jsonrpc = JSONRPC, id = id, method = method),
        )

    /** Encode the answer to a server→client request (Framing kind 3 response). */
    fun <R> srqAnswer(id: String, result: R, serializer: KSerializer<R>): String =
        GatewayJson.encodeToString(
            RpcResponse.serializer(),
            RpcResponse(
                jsonrpc = JSONRPC,
                id = JsonPrimitive(id),
                result = GatewayJson.encodeToJsonElement(serializer, result),
            ),
        )

    /** [srqAnswer] for an already-encoded result element. */
    fun srqAnswerElement(id: String, result: JsonElement): String =
        GatewayJson.encodeToString(
            RpcResponse.serializer(),
            RpcResponse(jsonrpc = JSONRPC, id = JsonPrimitive(id), result = result),
        )

    /** Encode an error answer to a server→client request (desktop bridges we can't serve). */
    fun srqError(id: String, code: Int, message: String): String =
        GatewayJson.encodeToString(
            RpcResponse.serializer(),
            RpcResponse(
                jsonrpc = JSONRPC,
                id = JsonPrimitive(id),
                error = RpcError(code = code, message = message),
            ),
        )

    /** True when [candidateId] matches this response's id (correlates calls to answers). */
    fun respondsTo(frame: GatewayFrame.Response, candidateId: Long): Boolean =
        frame.frame.id is JsonPrimitive &&
            frame.frame.id.jsonPrimitive.isString.not() &&
            frame.frame.id.jsonPrimitive.content.toLongOrNull() == candidateId

    /** The "srq-…" id if this response answers a server request. */
    fun srqId(frame: GatewayFrame.Response): String? =
        (frame.frame.id as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The numeric call id this response answers, or null for srq-string ids. */
    fun numericId(frame: GatewayFrame.Response): Long? =
        (frame.frame.id as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
}

/** Decode this event's payload as a typed model (see GatewayEvents for names). */
fun <T> GatewayFrame.Event.payloadAs(serializer: KSerializer<T>): T =
    GatewayJson.decodeFromJsonElement(
        serializer,
        frame.params.payload ?: JsonObject(emptyMap()),
    )

/** Decode a call result payload as a typed model. */
fun <T> GatewayFrame.Response.resultAs(serializer: KSerializer<T>): T {
    frame.error?.let { throw RpcException(it.code, it.message, it.data) }
    val result: JsonElement = checkNotNull(frame.result) {
        "response without result or error"
    }
    return GatewayJson.decodeFromJsonElement(serializer, result)
}
