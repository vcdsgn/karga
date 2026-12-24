package com.karga.android.contract

import com.karga.android.contract.generated.RpcEvent
import com.karga.android.contract.generated.RpcError
import com.karga.android.contract.generated.RpcRequest
import com.karga.android.contract.generated.RpcResponse
import com.karga.android.contract.generated.SrqRequest
import com.karga.android.net.LinkLog
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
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

/** Decode this event's payload as a typed model (see GatewayEvents for names), as far as it can be read ([lenient]). */
fun <T> GatewayFrame.Event.payloadAs(serializer: KSerializer<T>): T =
    lenient(serializer, frame.params.payload ?: JsonObject(emptyMap()))

/** Decode a call result payload as a typed model, as far as it can be read ([lenient]). */
fun <T> GatewayFrame.Response.resultAs(serializer: KSerializer<T>): T {
    frame.error?.let { throw RpcException(it.code, it.message, it.data) }
    val result: JsonElement = checkNotNull(frame.result) {
        "response without result or error"
    }
    return lenient(serializer, result)
}

/**
 * BL-41: where a read that left a part out is said, once per such read: the model's name and the keys it went without,
 * never a value. [LinkLog]'s sink, which is silent in a plain-JVM test; a test that wants the line passes its own.
 */
internal var onLenientRead: (String) -> Unit = LinkLog::warn

/**
 * BL-41: read [value] as [serializer] declares it and, where a part of it is not as declared, read the rest. A reply
 * that lacks a list, or holds a part the app cannot read, costs that part; it never fails the whole read.
 *
 * The plain decode comes first, and the path without a fault costs nothing extra. Only when that throws
 * [SerializationException] or [IllegalArgumentException], and the value is an object, its parts are read one by one:
 * from the fields the model requires, then each optional one alone, left out when it does not decode; of an array that
 * does not decode, the elements that do, and of an object, the same within it. A required field that cannot be read
 * throws the first error. So does an array that had elements and none can be read, where the model would show an empty
 * list for it: a list that could not be read must never look like an empty one. One the model says nothing of (a
 * nullable list, null for "not said") is left out like any other part. Anything else the decode throws is not a read's
 * fault and goes on as it came, and a [CancellationException] is never swallowed.
 */
fun <T> lenient(serializer: KSerializer<T>, value: JsonElement): T {
    val failure = try {
        return GatewayJson.decodeFromJsonElement(serializer, value)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unreadable: Exception) {
        if (!unreadable.isUnreadable()) throw unreadable
        unreadable
    }
    val objects = value as? JsonObject ?: throw failure
    return Salvage(serializer).read(objects) ?: throw failure
}

/** Whether a decode failed because the value is not as the model declares it. */
private fun Exception.isUnreadable(): Boolean =
    this is SerializationException || this is IllegalArgumentException

/** A model with named fields: a data class (`CLASS`) or a Kotlin `object`, as against a list, a map or a plain value. */
private val SerialDescriptor.isRecord: Boolean
    get() = kind == StructureKind.CLASS || kind == StructureKind.OBJECT

/** Thrown inside a salvage where an array had elements and none of them reads. */
private class NothingReadable : RuntimeException()

/**
 * The parts of one object the model still reads ([lenient]). A candidate is always tried as a whole, with a part
 * placed where it belongs, so no field needs a serializer of its own.
 */
private class Salvage<T>(private val serializer: KSerializer<T>) {
    /** What was left out, as the log line says it: keys, and for a list or a map how many of its entries were kept. */
    private val leftOut = ArrayList<String>()

    /** The model, read from as much of [objects] as it takes; null when a required part cannot be read. */
    fun read(objects: JsonObject): T? = try {
        val kept = fit(serializer.descriptor, objects, "") { probe(it) != null } ?: return null
        if (leftOut.isNotEmpty()) {
            val model = serializer.descriptor.serialName.substringAfterLast('.')
            onLenientRead("$model read without ${leftOut.joinToString(", ")}")
        }
        probe(kept)
    } catch (none: NothingReadable) {
        null
    }

    private fun probe(candidate: JsonElement): T? = try {
        GatewayJson.decodeFromJsonElement(serializer, candidate)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unreadable: Exception) {
        if (!unreadable.isUnreadable()) throw unreadable
        null
    }

    /**
     * The largest part of [value], as [descriptor] declares it, that reads once [install] places it where it belongs.
     * Null when a required field cannot be read.
     */
    private fun fit(descriptor: SerialDescriptor, value: JsonObject, at: String, install: (JsonElement) -> Boolean): JsonObject? {
        if (!descriptor.isRecord) return null
        val count = descriptor.elementsCount
        var kept = JsonObject(value.filterKeys { key ->
            (0 until count).any { descriptor.getElementName(it) == key && !descriptor.isElementOptional(it) }
        })
        if (!install(kept)) {
            // a required field that does not read as it came: the part of it that does
            for (index in 0 until count) {
                if (descriptor.isElementOptional(index)) continue
                val key = descriptor.getElementName(index)
                val field = value[key] ?: continue
                val part = part(descriptor.getElementDescriptor(index), field, at + key) { install(JsonObject(kept + (key to it))) }
                if (part != null) {
                    kept = JsonObject(kept + (key to part))
                    if (install(kept)) break
                }
            }
            if (!install(kept)) return null
        }
        for (index in 0 until count) {
            if (!descriptor.isElementOptional(index)) continue
            val key = descriptor.getElementName(index)
            val field = value[key] ?: continue
            val whole = JsonObject(kept + (key to field))
            if (install(whole)) {
                kept = whole
                continue
            }
            // left out when no part of it reads: the model's default stands in, null for one it says nothing of
            val part = try {
                part(descriptor.getElementDescriptor(index), field, at + key) { install(JsonObject(kept + (key to it))) }
            } catch (none: NothingReadable) {
                // an array none of whose entries reads is empty for a list the model defaults to one, and that must not
                // be; a nullable one is null, not said, and is left out as that
                if (descriptor.getElementDescriptor(index).isNullable) null else throw none
            }
            if (part == null) {
                leftOut += at + key
            } else {
                kept = JsonObject(kept + (key to part))
                if (!install(kept)) return null
            }
        }
        return kept
    }

    /**
     * The part of a [field] that reads when the model could not read it as it came: the elements of a list or a map
     * that read, the part of an object that does; null when it is none of these. [install] is offered each candidate
     * as the field's whole value, in its place.
     */
    private fun part(descriptor: SerialDescriptor, field: JsonElement, at: String, install: (JsonElement) -> Boolean): JsonElement? =
        when (descriptor.kind) {
            StructureKind.LIST -> {
                val elements = (field as? JsonArray)?.toList() ?: return null
                val item = descriptor.getElementDescriptor(0)
                val kept = elements.filter { element ->
                    reads(item, element, "$at[]") { candidate -> install(JsonArray(listOf(candidate))) }
                }
                entries(at, kept.size, elements.size)
                JsonArray(kept)
            }
            StructureKind.MAP -> {
                val map = (field as? JsonObject)?.toList() ?: return null
                val value = descriptor.getElementDescriptor(1)
                val kept = map.filter { (key, element) ->
                    reads(value, element, "$at[]") { candidate -> install(JsonObject(mapOf(key to candidate))) }
                }
                entries(at, kept.size, map.size)
                JsonObject(kept.toMap())
            }
            // a record is a part the reply does without when it cannot be read, unless the model requires it
            else -> if (descriptor.isRecord && field is JsonObject) fit(descriptor, field, "$at.") { install(it) } else null
        }

    /** Of a list or a map with [of] entries of which [kept] read: none ends the read; some left out is said. */
    private fun entries(at: String, kept: Int, of: Int) {
        if (of > 0 && kept == 0) throw NothingReadable()
        if (kept < of) leftOut += "$at ($kept of $of)"
    }

    /**
     * Whether [element] reads as one of a list's or a map's elements: as it is, or as the part of it that does. An
     * element with an array of its own that none of reads is that unreadable part: it is left out, and its neighbours
     * stay, where the array of the whole reply ends the read.
     */
    private fun reads(descriptor: SerialDescriptor, element: JsonElement, at: String, install: (JsonElement) -> Boolean): Boolean =
        try {
            if (descriptor.isRecord && element is JsonObject) {
                fit(descriptor, element, "$at.") { install(it) }?.let(install) ?: false
            } else {
                install(element)
            }
        } catch (none: NothingReadable) {
            false
        }
}
