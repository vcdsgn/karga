package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.ToolCompletePayload
import com.karga.android.contract.generated.ToolStartPayload
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.ui.chat.StoredToolDetail
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The text of a reasoning event (`reasoning.delta` and `thinking.delta` both carry `text`). */
@Serializable
internal data class ReasoningTextPayload(val text: String = "")

/**
 * A `tool.start` event as the turn's running row (F10.01). The title and the target come from the legacy chat's tool
 * mapping, so the same call reads the same in both places.
 */
internal fun toolCallFromStart(payload: ToolStartPayload): ToolCall =
    toolCallFrom(name = payload.name, toolId = payload.toolId, preview = payload.preview ?: payload.context, argsText = payload.argsText, args = payload.args)

/**
 * A transcript's tool row (BL-22): the call as it ended, read where it happened in a stored chat. The same title and
 * target as the live row, from the same mapping, read for those alone (BL-66): the target from the arguments where the row
 * has no preview (the raw wire). The detail (F10.03) is not made here, where every call of a whole chat paid for one as
 * the chat was read, but by the tap that opens the row ([ToolCall.detail]): the call's input; as its output the row's
 * `content` where it keeps one (every tool on the session authority's wire; `write_file`, `patch`, `skill_manage` and
 * `clarify` alone on the older one), else none, and the detail says so.
 *
 * [place] is the row's place in the transcript: a row that names no call takes its id from it, so two of them are two
 * rows on the screen, which finds each call by the id of its mark.
 */
internal fun toolCallFromTranscript(message: TranscriptMessage, place: Int): ToolCall {
    val name = message.name.orEmpty()
    return ToolCall(
        kind = kindOf(name),
        title = com.karga.android.domain.ToolCall.defaultTitle(name),
        target = targetOf(name, preview = message.context, argsText = null, args = message.args),
        running = false,
        stored = StoredToolDetail(name, message.args, message.context, message.content),
        id = message.toolCallId?.takeIf { it.isNotBlank() } ?: "transcript-$place",
        name = name,
    )
}

/**
 * The detail of a call as its `tool.complete` says it ended (F10.03, BL-22): built here, where the frame is routed,
 * from the call's input and what came back ([toolDetailOf]).
 */
internal fun toolDetailFromComplete(payload: ToolCompletePayload): ToolDetail =
    toolDetailOf(
        name = payload.name,
        title = com.karga.android.domain.ToolCall.defaultTitle(payload.name),
        args = payload.args,
        preview = null,
        result = payload.result,
        resultText = payload.resultText,
        durationS = payload.durationS,
    )

/**
 * The row of a call from what its start and a transcript's row share: the tool's name, its id, the preview and the whole
 * call. Running, with the call's input in its detail (BL-22): a call that is stopped opens with that input, and one whose
 * complete says nothing keeps it.
 */
internal fun toolCallFrom(name: String, toolId: String, preview: String?, argsText: String?, args: JsonObject?): ToolCall {
    val title = com.karga.android.domain.ToolCall.defaultTitle(name)
    return ToolCall(
        kind = kindOf(name),
        title = title,
        target = targetOf(name, preview, argsText, args),
        running = true,
        detail = ToolDetail(
            heading = title,
            subtitle = "",
            inputLanguage = toolInputLanguage(name),
            input = toolInput(name, args, preview),
        ),
        id = toolId,
        name = name,
    )
}

/** The target of a row: a vision call's image before its command, else the command alone. */
private fun targetOf(name: String, preview: String?, argsText: String?, args: JsonObject?): String {
    val command = commandOf(preview, argsText, args)
    val image = if (name == VISION_TOOL) {
        (args?.get("image_url") as? JsonPrimitive)?.contentOrNull?.let(::imageName)
    } else {
        null
    }
    return if (image != null) listOf(image, command).filter { it.isNotBlank() }.joinToString(" · ") else command
}

/**
 * preview, else args_text, else the command-ish argument, else the first argument: the legacy card's rule
 * ([com.karga.android.domain.ToolCall.commandOf]) over the call as the wire holds it. BL-66: read for the keys it needs
 * and mapping nothing out, since a stored chat reads it for every call.
 */
private fun commandOf(preview: String?, argsText: String?, args: JsonObject?): String {
    preview?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    argsText?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    if (args.isNullOrEmpty()) return ""
    for (key in com.karga.android.domain.ToolCall.COMMAND_KEYS) args[key]?.let(::argument)?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    return args.values.firstOrNull { argument(it).isNotBlank() }?.let(::argument)?.trim().orEmpty()
}

/** An argument as a row reads it: a string as it is, anything else as JSON. */
private fun argument(value: JsonElement): String = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()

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
