package com.karga.android.ui.chat

import com.karga.android.contract.generated.TranscriptMessage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A tool row's result as a terminal gives it (BL-66): the same element a decoded answer holds, over a map that counts
 * its lookups. Nothing but a detail made of it looks into it, so the count says how many details were built.
 */
internal class CountedResult(output: String) {
    var reads = 0

    private val record = buildJsonObject { put("output", output); put("exit_code", 0); put("error", JsonNull) }
    val content: JsonElement = JsonObject(
        object : Map<String, JsonElement> by record {
            override fun get(key: String): JsonElement? {
                reads++
                return record[key]
            }
        },
    )
}

/**
 * A tool row's result that cannot be read: every lookup throws. A transcript read that makes a detail of it throws with
 * it; one that makes the title and the target alone never touches it.
 */
internal fun unreadableResult(): JsonElement {
    fun refuse(): Nothing = throw AssertionError("the row's result was read")
    return JsonObject(
        object : Map<String, JsonElement> by emptyMap() {
            override fun get(key: String): JsonElement? = refuse()
            override val entries: Set<Map.Entry<String, JsonElement>> get() = refuse()
            override val keys: Set<String> get() = refuse()
            override val values: Collection<JsonElement> get() = refuse()
            override val size: Int get() = refuse()
            override fun isEmpty(): Boolean = refuse()
            override fun containsKey(key: String): Boolean = refuse()
            override fun containsValue(value: JsonElement): Boolean = refuse()
        },
    )
}

/** A stored chat's terminal row as the decode leaves it: the call's arguments, and its result as the content. */
internal fun terminalRow(id: String, command: String, content: JsonElement) = TranscriptMessage(
    role = "tool", name = "terminal", toolCallId = id, args = buildJsonObject { put("command", JsonPrimitive(command)) }, content = content,
)
