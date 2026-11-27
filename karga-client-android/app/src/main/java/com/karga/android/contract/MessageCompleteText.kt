package com.karga.android.contract

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `message.complete`'s `text` union on the Hermes wire: a string, an array of text parts, or absent.
 * Flattened to the plain text a notification shows (string passthrough; primitives in the array pass
 * their content; an object part contributes its `text` field; anything else contributes nothing).
 */
internal fun JsonElement?.flattenText(): String = when (this) {
    null -> ""
    is JsonPrimitive -> content
    is JsonArray -> joinToString("") { element ->
        when (element) {
            is JsonPrimitive -> element.content
            else -> element.jsonObject["text"]?.jsonPrimitive?.content ?: ""
        }
    }
    else -> ""
}
