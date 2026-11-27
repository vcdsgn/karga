package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.ToolStartPayload
import com.karga.android.ui.chat.ToolCall
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The text of a reasoning event (`reasoning.delta` and `thinking.delta` both carry `text`). */
@Serializable
internal data class ReasoningTextPayload(val text: String = "")

/**
 * A `tool.start` event as the turn's running row (F10.01). The title and the target come from the legacy chat's tool
 * mapping, so the same call reads the same in both places.
 */
internal fun toolCallFromStart(payload: ToolStartPayload): ToolCall {
    val card = com.karga.android.domain.ToolCall.fromStart(
        toolId = payload.toolId,
        name = payload.name,
        preview = payload.preview ?: payload.context,
        argsText = payload.argsText,
        args = payload.args?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull ?: it.value.toString() },
    )
    val image = if (payload.name == VISION_TOOL) {
        (payload.args?.get("image_url") as? JsonPrimitive)?.contentOrNull?.let(::imageName)
    } else {
        null
    }
    return ToolCall(
        kind = kindOf(payload.name),
        title = card.title,
        target = if (image != null) listOf(image, card.command).filter { it.isNotBlank() }.joinToString(" · ") else card.command,
        running = true,
        id = payload.toolId,
    )
}

private const val VISION_TOOL = "vision_analyze"

/**
 * The image a vision call looks at, by its file name: the preview is the question, and several calls in a row often
 * ask the same one of different images (V, 2026-11-26: four identical "Describe content and texts briefly" rows read
 * as one call repeated). Desktop tells them apart by showing the image; a one-line row names it.
 */
internal fun imageName(url: String): String? {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return null
    return trimmed.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
}

/** Shell-like tools read as a command, everything else as a file or a target (the legacy grouping). */
internal fun kindOf(name: String): ToolCall.Kind =
    if (name.contains("terminal") || name.contains("shell") || name.contains("bash")) ToolCall.Kind.Terminal else ToolCall.Kind.File
