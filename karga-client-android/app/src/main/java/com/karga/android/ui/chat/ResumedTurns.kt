package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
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
 * BL-21: a turn that runs here lost the row of its reply ([TypedChatTurn.replyRow]): it writes still, and the row the rows named
 * is not where the reply will end. Its end names it again.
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
): List<TypedChatTurn> = resumedRows(resumed, turnId, calling, pictures = pictures).turns

/**
 * The rows as turns ([resumedTurns]), and whether the turn that runs is the one before a turn the bot started on its
 * own ([ResumedRows.overTurnBefore]): that turn keeps its reply, and the new part streams onto it.
 */
internal class ResumedRows(val turns: List<TypedChatTurn>, val overTurnBefore: Boolean)

/**
 * BL-11: [ids] is what the answer says of the chat's messages by identity ([Gateway.ResumeIds]). Where it lists the
 * admissions, the running turn is the row whose id is `started`, or the admission itself until its row is filed, and
 * the queue is its other admissions; a wire that lists none is read from `inflight` and `queued` as before, by text.
 */
internal fun resumedRows(
    resumed: SessionResumeResult,
    turnId: String,
    calling: Boolean? = null,
    ids: Gateway.ResumeIds? = null,
    pictures: (rowId: Long?, refs: List<PictureRef>) -> List<KargaAttachment> = { _, _ -> emptyList() },
): ResumedRows {
    val turns = transcriptTurns(resumed.messages, sentAs = ids?.rowIds, pictures = pictures).toMutableList()
    val inflight = resumed.inflight
    val notice = inflight?.let(::isNoticeTurn) == true
    // BL-11: the answer names the turn that runs by the id its prompt was sent under, and every row by the ids of its prompt
    val started = ids?.started
    val rowIds = ids?.rowIds.orEmpty()
    // the turn whose prompt a row lists among [ids]: the row's own turn, by the id the rows gave it
    fun turnOf(ids: List<String>): Int = turns.indexOfFirst { it.sentAs != null && it.sentAs in ids }
    fun rowOf(id: String): Int = rowIds.firstOrNull { id in it }?.let(::turnOf) ?: -1
    val runningRow = started?.inputId?.let(::rowOf) ?: -1
    if (resumed.running != true && started == null) return ResumedRows(turns, false)
    // the older wire: the queued prompt's row, when the server filed it already, goes behind the running turn; it was listed after it
    val queued = if (ids?.pending == null) resumed.queued?.user?.takeIf { it.isNotBlank() }?.let(::promptOf) else null
    val waiting = queued?.let { text -> turns.lastOrNull()?.takeIf { it.prompt == text } }
    if (waiting != null) turns.removeAt(turns.lastIndex)
    val last = turns.lastOrNull()
    var overTurnBefore = false
    when {
        // the bot's own turn over the last one: that turn writes again, with the reply the rows hold of it; the text the
        // server has of the new part streams onto it from the rows' end (GatewayChatPort.sendRows)
        notice && last != null -> {
            turns.removeAt(turns.lastIndex)
            overTurnBefore = true
            // BL-21: the turn writes again, and its end is not the row the rows named: that one is let go until the new end says it
            turns += last.copy(status = TypedChatTurn.Status.Sending, turnId = turnId, sentAs = started?.inputId, replyRow = null)
        }
        // BL-11: a row whose id is `started` runs, also when its reply is filed already: the end is not sent until the turn is done
        runningRow >= 0 -> {
            val row = turns[runningRow]
            turns[runningRow] = row.copy(
                status = TypedChatTurn.Status.Sending, turnId = turnId, reply = row.reply.ifEmpty { inflight?.assistant.orEmpty() }, replyRow = null,
            )
        }
        // BL-11: admitted and started, its row not filed yet: the turn is the admission's, by its text
        started != null -> turns += TypedChatTurn(
            prompt = started.text?.takeIf { it.isNotBlank() }?.let(::promptOf) ?: "",
            reply = inflight?.assistant.orEmpty(),
            status = TypedChatTurn.Status.Sending,
            turnId = turnId,
            sentAs = started.inputId,
        )
        // BL-11: a turn runs that no admission names: of unknown prompt, as a chat that runs with no `inflight` was shown
        ids?.pending != null -> turns += TypedChatTurn(prompt = "", reply = inflight?.assistant.orEmpty(), status = TypedChatTurn.Status.Sending, turnId = turnId)
        // the running turn's own row, filed as the turn started; a finished turn that happens to ask the same thing
        // again is not it. Its text so far is the server's word where it gives one (the older wire), else the
        // commentary the rows hold
        inflight?.let { promptOf(it.user) }?.let { prompt -> last != null && last.prompt == prompt && !endsInReply(resumed.messages, calling) } == true -> {
            val row = turns.removeAt(turns.lastIndex)
            turns += row.copy(
                status = TypedChatTurn.Status.Sending,
                reply = inflight?.assistant?.takeIf { it.isNotEmpty() } ?: row.reply,
                turnId = turnId,
                replyRow = null,
            )
        }
        // a turn with no row yet; one of unknown prompt, or a notice turn with no turn before it, has no prompt bubble
        else -> turns += TypedChatTurn(prompt = if (notice) "" else inflight?.let { promptOf(it.user) }.orEmpty(), reply = inflight?.assistant.orEmpty(), status = TypedChatTurn.Status.Sending, turnId = turnId)
    }
    if (ids?.pending != null) {
        // BL-11: every admission in the queue waits behind the running turn: in its row when the server filed one, else as a turn of its own
        ids.queued.forEach { admission ->
            val id = admission.inputId ?: return@forEach
            val row = rowOf(id)
            if (row >= 0) {
                turns[row] = turns[row].copy(status = TypedChatTurn.Status.Sending, turnId = null)
            } else {
                turns += TypedChatTurn(prompt = admission.text?.takeIf { it.isNotBlank() }?.let(::promptOf) ?: "", sentAs = id)
            }
        }
        return ResumedRows(turns, overTurnBefore)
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
