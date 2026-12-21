package com.karga.android.ui.chat

import com.karga.android.contract.generated.InflightTurn
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.ui.karga.chat.KargaAttachment

/**
 * The resumed transcript with its in-flight part (M2.0). A turn the server says is running is shown as running, with
 * the text it has so far, and is known by [turnId] from then on; a prompt the server still holds in the queue waits
 * behind it, as a row when the server filed it already and as a turn of its own when it did not. Nothing runs: the
 * transcript as it is.
 *
 * A turn the bot started on its own is never a prompt bubble (karga #29): its record names a machine notice, or the
 * original prompt of a continuation, and either way it belongs to the turn it follows, as its notice row does in the
 * transcript. That turn is shown as writing again.
 */
internal fun resumedTurns(
    resumed: SessionResumeResult,
    turnId: String,
    pictures: (rowId: Long?, refs: List<PictureRef>) -> List<KargaAttachment> = { _, _ -> emptyList() },
): List<TypedChatTurn> {
    val turns = transcriptTurns(resumed.messages, pictures).toMutableList()
    val inflight = resumed.inflight.takeIf { resumed.running == true } ?: return turns
    val prompt = promptOf(inflight.user)
    val queued = resumed.queued?.user?.takeIf { it.isNotBlank() }?.let(::promptOf)
    // the queued prompt's row, when the server filed it already, goes behind the running turn; it was listed after it
    val waiting = queued?.let { text -> turns.lastOrNull()?.takeIf { it.prompt == text } }
    if (waiting != null) turns.removeAt(turns.lastIndex)
    val last = turns.lastOrNull()
    turns += when {
        // the bot's own turn over the last one: that turn writes again, with the reply the rows hold of it; the text the
        // server has of the new part streams onto it from the rows' end (GatewayChatPort.sendRows)
        isNoticeTurn(inflight) && last != null -> {
            turns.removeAt(turns.lastIndex)
            last.copy(status = TypedChatTurn.Status.Sending, turnId = turnId)
        }
        // the running turn's own row was filed already when the last turn is its prompt alone; a finished turn that happens
        // to ask the same thing again is not it
        last != null && last.prompt == prompt && last.reply.isEmpty() -> {
            turns.removeAt(turns.lastIndex)
            last.copy(
                status = TypedChatTurn.Status.Sending,
                reply = inflight.assistant,
                turnId = turnId,
            )
        }
        else -> TypedChatTurn(prompt = prompt, reply = inflight.assistant, status = TypedChatTurn.Status.Sending, turnId = turnId)
    }
    // a prompt in the queue has not started: it waits, whatever its row says. Its row is the transcript's last when the
    // server filed it already (waiting); otherwise it is a turn of its own, whatever earlier turns asked ("yes", "go on")
    if (waiting != null) {
        turns += waiting.copy(status = TypedChatTurn.Status.Sending)
    } else if (queued != null) {
        turns += TypedChatTurn(prompt = queued)
    }
    return turns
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
