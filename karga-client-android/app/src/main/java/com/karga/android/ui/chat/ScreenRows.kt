package com.karga.android.ui.chat

import com.karga.android.contract.Gateway

/**
 * The screen's turns as the server's rows find them, by identity (BL-11, the wire of ids). A pure function of the turns
 * on screen and of what the server said when asked: every path that puts rows on screen goes through it (an open, a
 * re-attach, a return to the app, the rows read at a turn's start or end), so the screen is one function of what the
 * phone knows and never of the path that learned it. A turn's identity is [TypedChatTurn.sentAs]: the phone's own from
 * the tap, the server's own from its row's `display_metadata`.
 *
 * The rules:
 * a. An id is on screen once.
 * b. An end that was seen is final: a snapshot read before it never makes the turn run again, nor removes it, nor
 *    shortens its reply.
 * c. The rows are the base and their order is the order. A row whose id is `started` runs, also when its reply is filed
 *    (the rows mark it so, [resumedRows]). One in neither list of `pending` is over.
 * d. A turn of the phone's that is in no row stays, after the rows: running when its id is `started`, waiting when its
 *    id is `queued`, as it is while it is not admitted (the port's still: it waits for the connection or for its
 *    answer), as it is when its end was seen; and only when it was admitted before the snapshot was asked for, and is
 *    in neither list, is it lost: Interrupted, its text kept for Retry.
 * e. Text is compared only for a turn on screen that has no id (a command's turn, or one of another device the phone
 *    saw start and whose id it never learned) and the row that asks what it asks.
 * f. A turn made on this phone ([TypedChatTurn.madeHere]) stays until a row holds its message, whatever its state, at its
 *    place: after the turn it stood after, not at the end. One the server runs or waits on is the newest there, so it
 *    is after the rows (rule d). A turn that came from rows and is in no later row goes with the rows (a rewind
 *    elsewhere), except by rule b.
 *
 * g. A turn that Hermes compacted while it ran is in the rows without its prompt and without its ids: they begin with the
 *    summary, and what the turn wrote after it follows (BL-71, karga #32). That row is the newest turn on screen that no
 *    other row holds, and goes on from what the screen has of it.
 *
 * What a row says of a turn wins, its status, its failure, its text and its place; what the screen knows and no row has
 * stays, as the tools' detail and the reasoning do. [admittedBefore] says whether Hermes' word that it has the message
 * came before the server was asked: a message admitted only after that is not in the answer, and is not lost. Returns
 * the screen's turns; the same list when nothing changes.
 */
internal fun rowsOntoScreen(screen: List<TypedChatTurn>, rows: ChatResync, admittedBefore: (String) -> Boolean): List<TypedChatTurn> {
    val server = rows.turns ?: return screen
    val ids = rows.ids ?: return screen
    val pending = ids.pending.orEmpty()
    val started = ids.started?.inputId
    val queued = ids.queued.mapNotNull { it.inputId }.toSet()
    val held = pending.mapNotNull { it.inputId }.toSet()
    val rowIds = rows.turnIds ?: return screen

    val out = ArrayList<TypedChatTurn>(server.size)
    // rule f: where each turn of the screen landed in the screen to come ([out]): in a row, or kept between the rows;
    // -1 for one the rows replace
    val landed = IntArray(screen.size) { -1 }
    // rule g: the turn on screen the compacted row carries on
    val everyId = rowIds.flatten().toSet()
    val compactedRow = server.indexOfFirst { it.isCompacted() }
    val compactedTurn = if (compactedRow < 0) -1 else screen.indexOfLast { turn ->
        val id = turn.sentAs
        id != null && id !in everyId && id !in held && (turn.status != TypedChatTurn.Status.Sending || admittedBefore(id)) &&
            server[compactedRow].carriesOnCompacted(turn)
    }
    server.forEachIndexed { index, server ->
        val row = if (index == compactedRow && compactedTurn >= 0) server.carriedOnto(screen[compactedTurn]) else server
        val ofRow = rowIds.getOrNull(index).orEmpty()
        // rule c: a row whose id is in neither list is over, whatever it was read as
        val base = if (row.status == TypedChatTurn.Status.Sending && row.sentAs != null && ofRow.none { it in held }) {
            row.copy(status = TypedChatTurn.Status.Complete, tools = row.tools.map { it.endedWithTurn() }, waiting = null).withoutOpenRequests()
        } else {
            row
        }
        // every turn on screen that row was sent under (rule a), else the turn of another device seen from its start (rule e)
        val found = screen.indices.filter { i -> screen[i] !== base && screen[i].sentAs != null && (screen[i].sentAs == base.sentAs || screen[i].sentAs in ofRow) }
        val mine = if (index == compactedRow && compactedTurn >= 0) listOf(compactedTurn) else found.ifEmpty { screen.indices.filter { i -> screen[i] !== base && screen[i].sentAs == null && screen[i].turnId != null && screen[i].status == TypedChatTurn.Status.Sending && screen[i].asks(base.prompt) }.take(1) }
        // the row may be the screen's own turn (the same turn, handed on): it landed where the row is
        screen.indices.forEach { if (screen[it] === base) landed[it] = out.size }
        mine.forEach { landed[it] = out.size }
        out += if (mine.isEmpty()) base else merged(base, mine.map(screen::get), running = base.status == TypedChatTurn.Status.Sending && base.turnId != null)
    }
    // what no row holds: a turn made on this phone, whatever its state (rule f); a turn that ran on screen and ended
    // there (rule b: an end that was seen is final, and rows read before it do not remove the turn); and a message of this
    // phone's that Hermes was heard to have, which the answer no longer lists (rule d: lost). A turn that came from rows,
    // running here or finished, and is in no later row, goes with the rows (rule f: a rewind elsewhere)
    val rest = screen.indices.filter { i ->
        val turn = screen[i]
        landed[i] < 0 && (turn.madeHere || (turn.status != TypedChatTurn.Status.Sending && turn.turnId != null) ||
            (turn.sentAs?.let { id -> turn.submission?.admitted == true && admittedBefore(id) } == true))
    }
    rest.forEach { i ->
        val turn = screen[i]
        val id = turn.sentAs
        val kept = when {
            turn.status != TypedChatTurn.Status.Sending -> turn
            // BL-21: it writes still, so the row of the reply it was read with is not where the reply ends
            id != null && id == started -> turn.copy(status = TypedChatTurn.Status.Sending, turnId = turn.turnId ?: rows.runningId(), replyRow = null)
            id != null && (id in queued || id in held) -> turn.copy(status = TypedChatTurn.Status.Sending, turnId = null, unsent = false)
            // not admitted: the port's still, whatever the rows say
            turn.submission?.admitted != true -> turn.copy(unsent = false)
            // admitted before the server was asked, and in no row and no list: Hermes lost it
            id != null && admittedBefore(id) -> turn.copy(status = TypedChatTurn.Status.Interrupted, tools = turn.tools.map { it.endedWithTurn() }).withoutOpenRequests()
            else -> turn
        }
        // rule f: at its place, after the turn it stood after (the nearest one before it on screen that the rows hold, or
        // one kept before it); one that stood before every turn the rows hold stays before the first of them after it;
        // when the rows hold none of its neighbours, it goes last, as it did. One the server runs or waits on is the
        // newest there, whatever the screen remembers: after the rows, which may hold turns the screen never saw
        val newest = id != null && (id == started || id in queued || id in held)
        var at = -1
        if (!newest) {
            for (before in i - 1 downTo 0) {
                if (landed[before] >= 0) {
                    at = landed[before] + 1
                    break
                }
            }
            for (after in i + 1 until screen.size) {
                if (at >= 0) break
                if (landed[after] >= 0) at = landed[after]
            }
        }
        if (at < 0) at = out.size
        out.add(at, kept)
        for (other in screen.indices) if (landed[other] >= at) landed[other]++
        landed[i] = at
    }
    return if (out == screen) screen else out
}

/**
 * One turn of the rows with the screen's turn of the same message: the rows' where the turn is over, the screen's
 * where it runs. What the screen holds that no row has, it keeps: its cards, its reasoning, and the detail of a call
 * both have (BL-11 r7: the turn ended on the server while its end was still behind a read's hold, and the rows came
 * first). What the row says wins: the turn's status, its failure, its text (two messages joined into one row are one
 * turn) and its reply where that is longer, never a shorter one; and since BL-22 the reply, the tools and their marks
 * as one ([whole]), the side that holds more of the turn.
 * BL-12: a row that holds the message is Hermes' word that it has it, so the bytes of its pictures, kept for a Retry,
 * are let go here as at the admission.
 */
private fun merged(row: TypedChatTurn, mine: List<TypedChatTurn>, running: Boolean): TypedChatTurn {
    val own = mine.first()
    // the reply, the tools and the marks change together (BL-22)
    val said = whole(row, own, (mine + row).maxBy { it.reply.length }.reply)
    val notices = (own.notices + mine.flatMap { it.notices } + row.notices).distinct()
    val attachments = own.attachments.ifEmpty { row.attachments.ifEmpty { mine.firstOrNull { it.attachments.isNotEmpty() }?.attachments.orEmpty() } }
    // rule b: an end the server sent is final, whatever a snapshot read before it says
    val seen = mine.firstOrNull { it.status == TypedChatTurn.Status.Complete || it.status == TypedChatTurn.Status.Failed }
    // BL-21: the reply's row is the row's where it names one (the rows are the base); the screen's while the turn runs and the
    // row read before its end names none yet; nothing where neither does
    if (seen != null) {
        return seen.copy(
            reply = said.text, timeline = said.marks, tools = said.tools,
            replyRow = row.replyRow ?: seen.replyRow, sentAs = row.sentAs ?: seen.sentAs, notices = notices, attachments = attachments,
            madeHere = false,
        ).letGoPictures()
    }
    if (!running) {
        // the rows end a turn the screen shows running still: the end is the row's word, and the turn keeps its place and what it holds
        return own.copy(
            prompt = row.prompt.ifBlank { own.prompt },
            status = row.status,
            failure = row.failure,
            reply = said.text,
            timeline = said.marks,
            replyRow = row.replyRow,
            turnId = own.turnId,
            sentAs = row.sentAs ?: own.sentAs,
            submission = own.submission?.copy(admitted = true),
            unsent = false,
            notices = notices,
            attachments = attachments,
            tools = said.tools.map { it.endedWithTurn() },
            waiting = null,
            // rule f: a row holds its message now
            madeHere = false,
        ).withoutOpenRequests().letGoPictures()
    }
    return own.copy(
        prompt = row.prompt.ifBlank { own.prompt },
        reply = said.text,
        timeline = said.marks,
        tools = said.tools,
        replyRow = row.replyRow ?: own.replyRow,
        status = TypedChatTurn.Status.Sending,
        turnId = own.turnId ?: row.turnId,
        sentAs = row.sentAs ?: own.sentAs,
        // Hermes has the message: its row is the proof
        submission = own.submission?.copy(admitted = true),
        unsent = false,
        notices = notices,
        attachments = attachments,
        // rule f: a row holds its message now
        madeHere = false,
    ).letGoPictures()
}

/** Rule g: what a turn wrote after Hermes compacted it: the rows begin with the summary, and no prompt stands before the reply. */
private fun TypedChatTurn.isCompacted(): Boolean =
    prompt.isBlank() && sentAs == null && (reply.isNotEmpty() || tools.isNotEmpty()) && notices.any { it.trimStart().startsWith(COMPACTION) }

/**
 * Whether this compacted row is [turn] going on. A turn whose end was seen is it only when the row's reply is the one
 * that was seen: else the summary is of a later turn, one this phone knows nothing of.
 */
internal fun TypedChatTurn.carriesOnCompacted(turn: TypedChatTurn): Boolean = isCompacted() && turn.prompt.isNotBlank() && when (turn.status) {
    TypedChatTurn.Status.Sending, TypedChatTurn.Status.Interrupted -> true
    else -> reply.isNotEmpty() && turn.reply.endsWith(reply)
}

/**
 * [turn] with what this compacted row has beyond it. The row holds only what came after the summary, so the longer side
 * is not the whole turn: the row's words follow the screen's from where the two overlap, and its calls join by their ids.
 */
internal fun TypedChatTurn.carriedOnto(turn: TypedChatTurn): TypedChatTurn {
    val row = this
    var overlap = minOf(turn.reply.length, row.reply.length)
    while (overlap > 0 && !turn.reply.regionMatches(turn.reply.length - overlap, row.reply, 0, overlap)) overlap--
    val gap = if (overlap > 0 || turn.reply.isEmpty() || row.reply.isEmpty()) "" else "\n\n"
    // where the row's first character stands in the joined reply: its marks move with it
    val from = turn.reply.length + gap.length - overlap
    val had = turn.tools.mapTo(HashSet()) { it.id }
    return row.copy(
        prompt = turn.prompt,
        sentAs = turn.sentAs,
        turnId = turn.turnId,
        attachments = turn.attachments,
        submission = turn.submission?.copy(admitted = true),
        reasoning = turn.reasoning ?: row.reasoning,
        reply = turn.reply + gap + row.reply.substring(overlap),
        tools = turn.tools.map { it.endedWithTurn() } + row.tools.filter { it.id !in had },
        timeline = turn.timeline + row.timeline.filter { it.toolId !in had }.map { it.copy(at = it.at + from) },
    )
}

private const val COMPACTION = "[CONTEXT COMPACTION"

/** The reply, the tools and the marks of one turn, as they change together. */
private class WholeTurn(val text: String, val tools: List<ToolCall>, val marks: List<TurnMark>)

/**
 * The reply, the tools and the marks of the side that says them (BL-22): a mark is an offset into one reply, so the
 * three are taken from one side, always. The rows' where they hold more of the turn: a call the screen has not seen (a
 * chat joined in the middle of a turn), or more of the reply (a gap the stream left, the end the screen missed); else
 * the screen's, with its live details. A call both have keeps the screen's detail, by id, where the screen saw its
 * output; a call of the screen's the rows lack stays, at the reply's end, running or done (a call's row is filed only
 * when the call ends, so the rows cannot hold one that runs yet). Where the screen has no mark nothing is an offset
 * into its reply, and the longest is taken ([longest]).
 */
private fun whole(row: TypedChatTurn, own: TypedChatTurn, longest: String): WholeTurn {
    if (row.tools.size <= own.tools.size && row.reply.length <= own.reply.length) {
        return WholeTurn(if (own.timeline.isEmpty()) longest else own.reply, own.tools, own.timeline)
    }
    val seenLive = own.tools.filter { it.detail?.output != null }.associateBy { it.id }
    val theirs = row.tools.map { call -> seenLive[call.id]?.let { call.copy(detail = it.detail) } ?: call }
    // in the rows' order: the marks of their own calls, then the screen's the rows lack
    val kept = own.tools.filter { call -> theirs.none { it.id == call.id } }
    return WholeTurn(row.reply, theirs + kept, row.timeline + kept.map { TurnMark(row.reply.length, toolId = it.id) })
}

/**
 * For each turn the rows became, the submissions its prompt's row was sent under: the row that lists the id the turn
 * goes by ([TypedChatTurn.sentAs], a row's first id), else that id alone (a turn the rows hold no row of yet). Null
 * where the answer lists none.
 */
internal fun Gateway.ResumeIds?.turnIds(turns: List<TypedChatTurn>?): List<List<String>>? =
    this?.rowIds?.let { ofRow -> turns.orEmpty().map { turn -> ofRow.firstOrNull { turn.sentAs in it } ?: listOfNotNull(turn.sentAs) } }

/** The turn the rows mark as running; null when none runs. */
private fun ChatResync.runningId(): String? = turns?.lastOrNull { it.turnId != null && it.status == TypedChatTurn.Status.Sending }?.turnId

/** Whether this turn is the prompt [prompt] (the server's copy may carry attachment refs after it). */
internal fun TypedChatTurn.asks(prompt: String): Boolean {
    val text = prompt.trim()
    val mine = this.prompt.trim()
    return text.isNotEmpty() && (mine == text || mine.startsWith(text))
}
