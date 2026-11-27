package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.MemoryProviderRow
import com.karga.android.ui.chat.MemoryStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Reads Hermes' memory status (`GET /api/memory`). It is generic: the built-in memory, Hindsight, or any other provider
 * the server lists. Missing or unknown fields are left empty, so a new provider still shows. Null when the body is not
 * a JSON object.
 */
internal fun memoryStatusOf(text: String): MemoryStatus? {
    val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
    val providers = root["providers"]?.jsonArray?.mapNotNull { element ->
        val row = element.jsonObject
        val name = row.text("name") ?: return@mapNotNull null
        MemoryProviderRow(
            name = name,
            description = row.text("description").orEmpty(),
            available = row.flag("available"),
            configured = row.flag("configured"),
            status = row.text("status").orEmpty(),
        )
    }.orEmpty()
    val files = (root["builtin_files"] as? JsonObject)
        ?.mapValues { (_, value) -> (value as? JsonPrimitive)?.longOrNull ?: 0L }
        .orEmpty()
    return MemoryStatus(active = root.text("active").orEmpty(), providers = providers, builtinFiles = files)
}

/** The label for a provider's state. Copy is a decision to confirm; a state we do not know is shown as the server sends it. */
internal fun memoryStatusLabel(status: String): String = when (status) {
    "" -> ""
    "ready" -> "Ready"
    "unavailable" -> "Unavailable"
    "needs_config" -> "Needs setup"
    else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** The name shown for a provider, capitalized. */
internal fun memoryProviderTitle(name: String): String = name.replaceFirstChar { it.uppercase() }

/** The label for one built-in memory file. Copy is a decision to confirm; an unknown file is shown by its key. */
internal fun builtinFileLabel(key: String): String = when (key) {
    "memory" -> "Memory notes"
    "user" -> "User profile"
    else -> key.replaceFirstChar { it.uppercase() }
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
