package com.karga.android.ui.chat

import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.toolCallFromTranscript
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Labels Hermes gives a `user` row it wrote itself: a finished background process, a subagent batch, a system note, a
 * model switch. The model has to read them as input, so they are stored under `role = user`; the label says they are
 * not V's words. The first three are Hermes' `MACHINERY_DISPLAY_KINDS`; the rest are its other stamps. (`failed_turn`
 * is an assistant row that closes a failed turn: not a notice, see [transcriptTurns].)
 */
private val MACHINE_KINDS = setOf(
    "internal_notification",
    "process_complete",
    "async_delegation_complete",
    "model_switch",
    "skill_invocation",
    "auto_continue",
)

/**
 * How rows written before labels existed open. Hermes filters its own history by the same openers. Each is a note
 * to the model, never something V typed.
 */
private val LEGACY_OPENERS = listOf(
    "[IMPORTANT:",
    "[System:",
    "[System note:",
    "[CONTEXT COMPACTION",
    "[Continuing toward your",
    "[STILL IN PROGRESS",
    "[Your active task list was",
    "[Background process",
    "[Cronjob \"",
    "[ASYNC DELEGATION BATCH COMPLETE",
)

/**
 * The notice a transcript row carries, or null when the row is V's own message and belongs in his bubble.
 *
 * A `steer` row is his too: words typed while a turn ran, which Hermes already unwraps to what he typed. A label
 * this app does not know is treated the same way, so nothing of his is hidden for being new. A `failed_turn` row
 * is not a notice either: it closes the turn it belongs to as failed (see [transcriptTurns], karga-dev #13).
 */
internal fun noticeText(text: String, displayKind: String?): String? = when {
    LEGACY_OPENERS.any { text.startsWith(it) } -> text
    displayKind == null -> null
    displayKind in MACHINE_KINDS -> text
    else -> null
}

/** How a compaction's summary opens (`agent/context_compressor.py`). */
internal const val COMPACTION = "[CONTEXT COMPACTION"

/** The `display_kind` of a row the model reads and nobody is shown (`tui_gateway/session_history.py`). */
private const val HIDDEN = "hidden"

/** One quiet line for a notice, and what is left of it to show on tap. */
internal data class QuietNotice(val headline: String, val detail: String?)

/** Brackets Hermes opens a model-facing note with; the note reads the same without them. */
private val NOTE_BRACKETS = listOf("[IMPORTANT: ", "[System: ", "[System note: ")

internal fun quietNotice(text: String): QuietNotice {
    val body = text.dropWhile { it.isWhitespace() }
    val first = body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    // a compaction summary is one handoff; its title is not a line of it, so the whole text stays to show on tap
    val compaction = first.startsWith("[CONTEXT COMPACTION")
    val headline = when {
        compaction -> "Context compaction"
        else -> NOTE_BRACKETS.fold(first) { line, bracket -> line.removePrefix(bracket) }.trimEnd(']').trim()
    }
    val rest = (if (compaction) body else body.removePrefix(first)).trim()
    return QuietNotice(headline, rest.takeIf { it.isNotEmpty() })
}

/**
 * The row Hermes writes to close a turn that ended without a reply (`display_kind: failed_turn`, karga-dev #13): a
 * transcript boundary, never the model's answer. Its `display_metadata.error` is what went wrong, in the words the
 * live `message.complete` frame carried, kept so a reopened chat can say it again.
 */
internal fun failedTurnReason(message: TranscriptMessage): String? {
    if (message.displayKind != "failed_turn") return null
    val metadata = message.displayMetadata as? JsonObject
    val error = metadata?.get("error")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content?.trim()
    // the row's own text is Hermes' generic "Your request was not processed. …"; the banner has Retry, so the
    // reason is preferred, and nothing is shown over the generic line
    return error?.takeIf { it.isNotEmpty() }
}

/**
 * Pairs each of V's messages with the assistant text that follows it. A machine notice is not a prompt: it goes
 * under the turn it followed, as a quiet line, and a reply the agent gives it carries on in that same turn. A notice
 * that arrives before the first message is kept for that message, so it is still shown. Other rows are not
 * shown here. A failed-turn row ends its turn as failed, with the reason from its metadata (karga-dev #13).
 *
 * The pictures a message was sent with are kept on the server as text plumbing (see [promptWithoutPictures]); the
 * turn shows what was typed, and [pictures] gives the pills for the row's pictures by its row id. None when the phone
 * kept none and the row says nothing.
 *
 * BL-21: a turn keeps the id of its reply's last row ([TypedChatTurn.replyRow]), which "Branch from here" names. A
 * last row whose id is unknown leaves none: never the row before it, which is not where the reply ends.
 *
 * BL-22: a tool row is the call as it happened ([toolCallFromTranscript]): it stands in the turn's tools, done, and in
 * its timeline at the reply's length at that moment, so the screen draws it between the words it followed and those that
 * came after, as a live turn draws its calls. The reply's text is as it was; the assistant row that states a call and
 * says nothing is not text. A row of a tool with nothing before it is dropped.
 *
 * BL-66: a turn's tools and marks are gathered as its rows come and copied into the turn once, when the turn is done:
 * before, each tool row copied both lists, for every row of a stored chat.
 */
/**
 * A row's words: its projected `text`, else its raw `content` — a string, or text parts (`text`, `input_text`,
 * `output_text`). Some rows reach the phone without the projection (seen on chats made outside the
 * phone); Hermes Desktop falls back the same way (`hydration.ts`).
 */
internal fun rowText(message: TranscriptMessage): String? {
    message.text?.let { return it }
    return when (val content = message.content) {
        is JsonPrimitive -> content.takeIf { it.isString }?.content
        is kotlinx.serialization.json.JsonArray -> content.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull (part as? JsonPrimitive)?.takeIf { it.isString }?.content
            val kind = (obj["type"] as? JsonPrimitive)?.content
            if (kind != null && kind !in TEXT_PARTS) return@mapNotNull null
            (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }.joinToString("\n").ifEmpty { null }
        else -> null
    }
}

private val TEXT_PARTS = setOf("text", "input_text", "output_text")

internal fun transcriptTurns(
    messages: List<TranscriptMessage>,
    /** BL-11: per row, the ids the prompt was sent under, as the answer's `display_metadata` says; null on a wire without them. */
    sentAs: List<List<String>>? = null,
    pictures: (rowId: Long?, refs: List<PictureRef>) -> List<KargaAttachment> = { _, _ -> emptyList() },
): List<TypedChatTurn> {
    val turns = mutableListOf<TypedChatTurn>()
    val early = mutableListOf<String>()
    // BL-66: the tools and marks of the turn being read, and where it is in [turns]; -1 for none
    var open = -1
    val tools = ArrayList<ToolCall>()
    val marks = ArrayList<TurnMark>()
    fun close() {
        if (open < 0) return
        if (tools.isNotEmpty()) turns[open] = turns[open].copy(tools = tools.toList(), timeline = marks.toList())
        open = -1
        tools.clear()
        marks.clear()
    }
    // BL-14: what the bot wrote before any message of a person's is a turn of no prompt, with the notes that came before
    // it: a chat that only scheduled jobs wrote in was read whole and shown blank
    fun unasked() {
        if (turns.isNotEmpty()) return
        turns += TypedChatTurn(prompt = "", status = TypedChatTurn.Status.Complete, notices = early.toList())
        open = turns.lastIndex
        early.clear()
    }
    messages.forEachIndexed { index, message ->
        if (message.role == "tool") {
            if (early.isNotEmpty()) unasked()
            // BL-22: the call at the reply's length as the rows stand, between the words it followed and those after it;
            // one with neither a note nor words before it belongs to nothing on screen
            val last = turns.lastOrNull() ?: return@forEachIndexed
            val call = toolCallFromTranscript(message, place = index)
            tools += call
            marks += TurnMark(last.reply.length, toolId = call.id)
            return@forEachIndexed
        }
        val text = rowText(message)?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
        // BL-71: Hermes writes a compaction's summary as whichever side keeps the two in turn: under the bot's name it is
        // a note to the model all the same, and stood in the chat as a reply of thousands of words
        if ((message.role == "assistant" || message.displayKind == HIDDEN) && text.startsWith(COMPACTION)) {
            val last = turns.lastOrNull()
            if (last == null) early += text else turns[turns.lastIndex] = last.copy(notices = last.notices + text)
            return@forEachIndexed
        }
        // a row for the model alone, as Hermes leaves it out of its own history
        if (message.displayKind == HIDDEN) return@forEachIndexed
        when (message.role) {
            "user" -> {
                val notice = noticeText(text, message.displayKind)
                if (notice == null) {
                    close()
                    val row = promptWithoutPictures(text)
                    turns += TypedChatTurn(
                        prompt = row.text, status = TypedChatTurn.Status.Complete, notices = early.toList(),
                        attachments = if (row.pictures.isEmpty()) emptyList() else pictures(message.rowId, row.pictures),
                        sentAs = sentAs?.getOrNull(index)?.firstOrNull(),
                    )
                    open = turns.lastIndex
                    early.clear()
                } else {
                    val last = turns.lastOrNull()
                    if (last == null) early += notice else turns[turns.lastIndex] = last.copy(notices = last.notices + notice)
                }
            }
            "assistant" -> {
                unasked()
                val last = turns.last()
                turns[turns.lastIndex] = if (message.displayKind == "failed_turn") {
                    // Hermes' boundary row: the turn ended without a reply; its reason rides display_metadata
                    last.copy(status = TypedChatTurn.Status.Failed, failure = failedTurnReason(message) ?: text)
                } else {
                    // BL-21: the row of the reply's last part with words is where a branch of the chat up to it would end
                    last.copy(reply = if (last.reply.isEmpty()) text else last.reply + "\n\n" + text, replyRow = message.rowId)
                }
            }
            else -> Unit
        }
    }
    if (early.isNotEmpty()) unasked()
    close()
    return turns
}
