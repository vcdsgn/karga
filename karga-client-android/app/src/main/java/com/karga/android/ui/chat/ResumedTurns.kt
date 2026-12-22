package com.karga.android.ui.chat

import com.karga.android.contract.generated.InflightTurn
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.ui.karga.chat.KargaAttachment

/**
 * The resumed transcript with its in-flight part (M2.0). A turn the server says is running is shown as running, with
 * the text it has so far, and is known by [turnId] from then on; a prompt the server still holds in the queue waits
 * behind it, as a row when the server filed it already and as a turn of its own when it did not. Nothing runs: the
 * transcript as it is.
 *
 * A turn the bot started on its own is never a prompt bubble (karga #29): its record names a machine notice, or the
 * original prompt of a continuation, and either way it belongs to the turn it follows, as its notice row does in the
 * transcript. That turn is shown as writing again; with no turn before it, it is a running turn of no prompt.
 *
 * BL-04: which row is the running turn. Hermes files the prompt's row as the turn starts, and tool calls and commentary
 * as they come, so the last turn is the running one whenever it asks what the running turn asks and the rows do not end
 * in a finished reply. While a tool runs, the last row is the assistant's commentary beside its call, and the tool's
 * row comes only when the call ends: that row says the turn is open, by what the raw answer names of it ([calling]),
 * which the decoded row does not keep. A chat that runs with no turn named (`running` with no `inflight`) is a running
 * turn of unknown prompt, shown as running and never as an empty bubble.
 */
internal fun resumedTurns(
    resumed: SessionResumeResult,
    turnId: String,
    calling: Boolean? = null,
    pictures: (rowId: Long?, refs: List<PictureRef>) -> List<KargaAttachment> = { _, _ -> emptyList() },
): List<TypedChatTurn> = resumedRows(resumed, turnId, calling, pictures).turns

/**
 * The rows as turns ([resumedTurns]), and whether the turn that runs is the one before a turn the bot started on its
 * own ([ResumedRows.overTurnBefore]): that turn keeps its reply, and the new part streams onto it.
 */
internal class ResumedRows(val turns: List<TypedChatTurn>, val overTurnBefore: Boolean)

internal fun resumedRows(
    resumed: SessionResumeResult,
    turnId: String,
    calling: Boolean? = null,
    pictures: (rowId: Long?, refs: List<PictureRef>) -> List<KargaAttachment> = { _, _ -> emptyList() },
): ResumedRows {
    val turns = transcriptTurns(resumed.messages, pictures).toMutableList()
    if (resumed.running != true) return ResumedRows(turns, false)
    val inflight = resumed.inflight
    val prompt = inflight?.let { promptOf(it.user) }
    val notice = inflight?.let(::isNoticeTurn) == true
    val queued = resumed.queued?.user?.takeIf { it.isNotBlank() }?.let(::promptOf)
    // the queued prompt's row, when the server filed it already, goes behind the running turn; it was listed after it
    val waiting = queued?.let { text -> turns.lastOrNull()?.takeIf { it.prompt == text } }
    if (waiting != null) turns.removeAt(turns.lastIndex)
    val last = turns.lastOrNull()
    var overTurnBefore = false
    turns += when {
        // the bot's own turn over the last one: that turn writes again, with the reply the rows hold of it; the text the
        // server has of the new part streams onto it from the rows' end (GatewayChatPort.sendRows)
        notice && last != null -> {
            turns.removeAt(turns.lastIndex)
            overTurnBefore = true
            last.copy(status = TypedChatTurn.Status.Sending, turnId = turnId)
        }
        // the running turn's own row, filed as the turn started; a finished turn that happens to ask the same thing
        // again is not it. Its text so far is the server's word where it gives one (the older wire), else the
        // commentary the rows hold
        prompt != null && last != null && last.prompt == prompt && !endsInReply(resumed.messages, calling) -> {
            turns.removeAt(turns.lastIndex)
            last.copy(
                status = TypedChatTurn.Status.Sending,
                reply = inflight?.assistant?.takeIf { it.isNotEmpty() } ?: last.reply,
                turnId = turnId,
            )
        }
        // a turn with no row yet; one of unknown prompt, or a notice turn with no turn before it, has no prompt bubble
        else -> TypedChatTurn(prompt = if (notice) "" else prompt.orEmpty(), reply = inflight?.assistant.orEmpty(), status = TypedChatTurn.Status.Sending, turnId = turnId)
    }
    // a prompt in the queue has not started: it waits, whatever its row says. Its row is the transcript's last when the
    // server filed it already (waiting); otherwise it is a turn of its own, whatever earlier turns asked ("yes", "go on")
    if (waiting != null) {
        turns += waiting.copy(status = TypedChatTurn.Status.Sending)
    } else if (queued != null) {
        turns += TypedChatTurn(prompt = queued)
    }
    return ResumedRows(turns, overTurnBefore)
}

/** The prompt of a running turn as the screen shows it: without the text plumbing the server keeps its pictures in. */
internal fun promptOf(prompt: String): String = promptWithoutPictures(prompt).text

/**
 * Whether a running turn is the bot's own (karga #29): its prompt is a machine notice, by the stamp Hermes gives it or
 * by how it opens ([noticeText]). A finished background job's completion, a continuation of an interrupted turn: not
 * the person's words, so never a prompt bubble. Hermes keeps the original prompt on a continuation's record, which then names a
 * message the screen already shows.
 */
internal fun isNoticeTurn(inflight: InflightTurn): Boolean = noticeText(inflight.user, inflight.displayKind) != null

/**
 * BL-04: whether the transcript ends in a finished reply, which is its last row a plain assistant text. While a tool
 * runs, Hermes' last row is the assistant's commentary beside its call, and the tool's row comes only when the call
 * ends: [calling] is what the raw answer names of that row (`finish_reason: "tool_calls"`, or `tool_calls`), which the
 * decoded row does not keep, and it says the turn is open. Null, of a gateway that names neither key: read as before.
 */
private fun endsInReply(messages: List<TranscriptMessage>, calling: Boolean?): Boolean {
    val last = messages.lastOrNull() ?: return false
    if (last.role != "assistant" || rowText(last).isNullOrBlank()) return false
    return calling != true
}
