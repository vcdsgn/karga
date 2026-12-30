package com.karga.android.ui.karga.chat

import com.karga.android.domain.ToolMeta
import com.karga.android.domain.ToolStatus
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/** Copy of the tool detail sheet that the frames do not settle (BL-22, F10.03). */
internal object KargaToolCopy {
    /** The output block of a call that ended with nothing to show. */
    const val NO_OUTPUT = "No output"
    /** The last line of an output the server cut before it reached the phone. */
    const val CUT_BY_SERVER = "… cut by the server …"
    /** Under the input of a call a stored chat keeps no output of. */
    const val OUTPUT_NOT_SHOWN = "Output isn’t shown once a chat is reopened."
}

/** How many characters of a tool's input or output are shown at most: its first and its last [TOOL_TEXT_KEPT]. */
internal const val TOOL_TEXT_SHOWN = 16_000
internal const val TOOL_TEXT_KEPT = 8_000

/**
 * The detail a finished call opens (F10.03), from its `tool.complete` as Hermes sends it: [args] is the whole call, [result]
 * what every version sends (a JSON text of at most 64 KiB; cut by the server as `{"output"|"error", "truncated": true}`),
 * [resultText] what only /verbose adds, [durationS] its `duration_s`. The output is read from [result] first. A call that
 * ended always has an output block: "No output" when nothing came back.
 *
 * Pure, and run on the chat's thread where the frame is routed: a complete costs the parse of its result (at most 64 KiB
 * of JSON text), the strip of its ANSI codes and the bound, a millisecond or two on a phone, so a turn of 100 calls
 * spends about a tenth of a second there, a frame's share at a time.
 */
internal fun toolDetailOf(name: String, title: String, args: JsonObject?, preview: String?, result: JsonElement?, resultText: String?, durationS: Double?): ToolDetail = ToolDetail(
    heading = title,
    subtitle = toolSubtitle(name, result, durationS),
    inputLanguage = toolInputLanguage(name),
    input = toolInput(name, args, preview),
    output = toolOutput(result, resultText) ?: KargaToolCopy.NO_OUTPUT,
)

/** The label of the input block: "shell" for a call that reads as a command, "text" for anything else. */
internal fun toolInputLanguage(name: String): String = if (kindOf(name) == ToolCall.Kind.Terminal) "shell" else "text"

/**
 * The sheet's subtitle: the tool's name, then how long the call took, then `exit N` when its result says so, else
 * `failed` when the result is a failure ([ToolMeta.status]). The frames read "terminal · 1.4 s · exit 0".
 */
internal fun toolSubtitle(name: String, result: JsonElement?, durationS: Double?): String {
    val record = ToolMeta.asRecord(result)
    val exit = if (name == "terminal") ToolMeta.numberLong(record?.get("exit_code")) else null
    val failed = exit == null && record != null && ToolMeta.status(name, result, record, interrupted = false) == ToolStatus.ERROR
    return listOfNotNull(name, durationS?.let(::toolDuration), exit?.let { "exit $it" }, "failed".takeIf { failed }).joinToString(" · ")
}

/** How long a call took, as Hermes writes it (`_fmt_tool_duration`): "1.4 s", "45 s", "2 m 3 s", "2 m". */
private fun toolDuration(seconds: Double): String = when {
    seconds < 10 -> String.format(Locale.US, "%.1f s", seconds)
    seconds < 60 -> "${Math.round(seconds)} s"
    else -> {
        val minutes = Math.round(seconds) / 60
        val rest = Math.round(seconds) % 60
        if (rest == 0L) "$minutes m" else "$minutes m ${rest} s"
    }
}

/**
 * The input of a call as the sheet shows it: the command of a terminal call ([ToolMeta.shellCommand]), the code of
 * `execute_code`, the one value when there is one argument, else one `name: value` per line (a string as it is, anything
 * else as JSON), else the preview. Its ANSI codes stripped, and bounded ([boundedToolText]).
 */
internal fun toolInput(name: String, args: JsonObject?, preview: String?): String {
    val text = when {
        name == "execute_code" -> ToolMeta.firstString(args, "code").ifEmpty { argLines(args) }
        kindOf(name) == ToolCall.Kind.Terminal -> ToolMeta.shellCommand(args).ifEmpty { argLines(args) }
        else -> argLines(args)
    }
    return shown(text.ifEmpty { preview.orEmpty() }).orEmpty()
}

/** One `name: value` per argument; the value alone when there is one argument; empty when there is none. */
private fun argLines(args: JsonObject?): String {
    val entries = args.orEmpty().entries.toList()
    if (entries.isEmpty()) return ""
    if (entries.size == 1) return argValue(entries.single().value)
    return entries.joinToString("\n") { (name, value) -> "$name: ${argValue(value)}" }
}

/** A string as it is, anything else as JSON. */
private fun argValue(value: JsonElement): String = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: value.toString()

/**
 * The output of a call from what its complete carried, or null when it carried nothing (no result and no text; a stored
 * chat's row that keeps none, as the older wire's rows do for every tool but four).
 *
 * A result that is an object with `output` (or `stdout` and `stderr`) gives that text, with a non-blank `error` after it
 * on its own line; an object with only an error gives the error; a result with an output of its own that is blank gives
 * "No output"; any other object is pretty-printed JSON; a plain string is itself. One the server cut already
 * (`truncated`) ends with "… cut by the server …".
 */
internal fun toolOutput(result: JsonElement?, resultText: String?): String? {
    val element = toolElement(result) ?: return shown(resultText)
    val record = element as? JsonObject ?: return shown((element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: pretty(element))
    val cut = (record["truncated"] as? JsonPrimitive)?.content == "true"
    val streams = listOf("output", "stdout", "stderr").mapNotNull { key -> (record[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } }
    val error = errorText(record["error"])
    // a result with an output of its own that is blank came back with nothing: no block of blanks
    val saysOutput = error != null || listOf("output", "stdout", "stderr").any { (record[it] as? JsonPrimitive)?.isString == true }
    if (!saysOutput) return shown(pretty(record))
    val text = shown((streams + listOfNotNull(error)).joinToString("\n")) ?: return KargaToolCopy.NO_OUTPUT
    return if (cut) text + "\n" + KargaToolCopy.CUT_BY_SERVER else text
}

/** An error as the result gives it: its text, or the message of an error object. */
private fun errorText(error: JsonElement?): String? = when (error) {
    is JsonPrimitive -> error.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    is JsonObject -> ToolMeta.firstString(error, "message", "reason", "detail").ifEmpty { error.toString() }
    else -> null
}

/**
 * The result as JSON: an object or an array as it is; a string that is the text of one (an object as [ToolMeta.asRecord]
 * reads it, an array parsed here); any other value as it is; null for no result and for the JSON `null`.
 */
private fun toolElement(result: JsonElement?): JsonElement? = when (result) {
    null -> null
    is JsonObject, is JsonArray -> result
    is JsonPrimitive -> {
        if (!result.isString) return result
        val text = result.content.trim()
        when {
            text == "null" -> null
            text.startsWith("{") -> ToolMeta.asRecord(result)
            text.startsWith("[") -> runCatching { Json.parseToJsonElement(text) }.getOrNull()
            else -> result
        }
    }
}

private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }

/** A result as indented JSON. */
private fun pretty(element: JsonElement): String = prettyJson.encodeToString(JsonElement.serializer(), element)

/** A text as a block: its ANSI codes stripped, trimmed and bounded; null when nothing is left. */
private fun shown(text: String?): String? = text?.let { boundedToolText(ToolMeta.stripAnsi(it).trim()) }?.takeIf { it.isNotEmpty() }

/**
 * A block as the sheet shows it (F10.03 in DESIGN.md): whole up to [TOOL_TEXT_SHOWN] characters; over that, its first
 * and last [TOOL_TEXT_KEPT] with a line of its own between them counting what is left out, never parting a surrogate pair.
 */
internal fun boundedToolText(text: String): String {
    if (text.length <= TOOL_TEXT_SHOWN) return text
    var head = TOOL_TEXT_KEPT
    if (Character.isHighSurrogate(text[head - 1]) && Character.isLowSurrogate(text[head])) head--
    var tail = text.length - TOOL_TEXT_KEPT
    if (Character.isLowSurrogate(text[tail])) tail++
    val leftOut = tail - head
    return text.substring(0, head) + "\n… " + String.format(Locale.US, "%,d", leftOut) + " characters left out …\n" + text.substring(tail)
}
