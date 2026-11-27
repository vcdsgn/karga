package com.karga.android.domain

import androidx.compose.runtime.Immutable

/** Who authored a thread entry. */
enum class MessageRole { USER, ASSISTANT, SYSTEM }

/**
 * V1: one image V sent, kept with its chat in app-private storage.
 * [name] is the display name ("beach.jpg"); [path] locates the bytes in
 * the [com.karga.android.net.SentImageStore] (relative to its root),
 * keyed by the STORED session id + the message id — a different chat can
 * never see it. Bytes ride only in the store, never in this value.
 */
data class SentImage(
    val name: String,
    val path: String,
)

/**
 * N15: one non-image file V sent, kept with its chat like [SentImage] —
 * bytes under [com.karga.android.net.SentFileStore], keyed by the STORED
 * session id + the message id. [sizeBytes] rides in the ref so the 6.2
 * card (chip · name · size) renders without touching the store.
 */
data class SentFile(
    val name: String,
    val path: String,
    val sizeBytes: Long = 0,
)

/**
 * One entry in the continuous thread (brief 6c). [pending] marks a user
 * message accepted by the UI but not yet acked on the wire; [streaming]
 * marks an assistant turn still receiving deltas; [reasoning] carries the
 * interim thinking text (PROTOCOL.md reasoning.delta — dim render).
 */
/** PF2-3 (HQ4-10, docs/research/PF2-app-performance.md): all fields are immutable
 *  vals; the List<> members are append-only snapshots — annotated so strong
 *  skipping can rely on referential equality for the thread rows. */
@Immutable
data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val pending: Boolean = false,
    val reasoning: String = "",
    val streaming: Boolean = false,
    /** Set when the wire rejected this message (parked prompts keep pending instead). */
    val error: String? = null,
    /** R2-1d2: the transcript notice's display kind (TranscriptNotices) —
     *  the away row keys on it; null on every non-notice row. */
    val noticeKind: String? = null,
    /** R2-1d2: a finished-while-away notice (kind set, arrived between this
     *  open and the last) — collapsed into the away row, never a loud row. */
    val away: Boolean = false,
    /** Names of images sent with this (user) message; the bytes are not kept. */
    val attachments: List<String> = emptyList(),
    /** V1: the sent images themselves (local bytes under [SentImage.path]);
     *  empty on old rows and on messages other devices sent. */
    val images: List<SentImage> = emptyList(),
    /** N15: the sent files themselves (local bytes under [SentFile.path]),
     *  rendered as 6.2 document cards; empty on old rows. */
    val files: List<SentFile> = emptyList(),
    /** Tool calls made during this (assistant) turn, in order — rendered as cards. */
    val tools: List<ToolCall> = emptyList(),
    /** N7: this row's text in arrival-order segments — one per stretch of
     *  reply text, so each renders as its own block with the card groups
     *  that ran between them (Desktop's one-bubble parts order, response-
     *  parts.ts; Telegram's chronological bubbles, run_turn_runner.py
     *  `_reset_progress_bubble`). Concatenation === [text]; empty on rows
     *  written before N7, which render as one text block under the cards
     *  exactly as they always did. */
    val textSegments: List<String> = emptyList(),
    /** Latest non-streamed commentary ("👁️ Looking at the image...") — a dim
     *  one-line part. N10: keyed by arrival like a card ([interimBeforeSegment]
     *  = segments that existed when it landed), so it renders BELOW everything
     *  that arrived before it; text that arrives after it opens a new segment
     *  under it, and [replaceTrailingText] lands the final below it too. Blank
     *  on rows written before N10 and cleared when the turn completes (V6). */
    val interim: String = "",
    /** N10: the arrival boundary of [interim] — the number of text segments that
     *  existed when it landed. -1 = no interim part (the row never had one, a
     *  pre-N10 row, or it was cleared at complete). */
    val interimBeforeSegment: Int = -1,
    /** The agent's live status verb ("Pondering...") while the turn runs; transient, not persisted. */
    val statusWord: String = "",
    /** B1: exists only client-side — the server transcript never carries it
     * (the Stop notice, Figma 51:4640). Survives [HistoryMerge] reconciles
     * and reopen, scoped to its stored session. */
    val localOnly: Boolean = false,
    /** U1: the reply quote this message answers (sender label, full quoted text,
     * source id). Null on plain messages; hydrated from the stored pointer text
     * on live sends, `session.resume` transcripts and the local history cache
     * ([com.karga.android.domain.ReplyCodec]). */
    val reply: ReplyCodec.Quoted? = null,
    // ── N11.3 (reference 1.4/2.3/2.6): the turn's extra parts ──
    /** 2.3: the thinking block's measured wall time (ms); 0 = unknown. */
    val reasoningMs: Long = 0,
    /** 1.4/5.3: Hermes' busy-ack line under this (user) bubble —
     *  `gateway.busy.*` (queued / steered / redirected). Blank on normal sends. */
    val busyAck: String = "",
    /** D2 (2.5): this ASSISTANT row is the stop notice — renders as the red
     *  dotted square + the server's words, never with a loader or meta line. */
    val stopNotice: Boolean = false,
    /** D2: this turn ended by interruption (Stop mid-turn) — the kept
     *  partial is not a completed turn, so it carries no meta line (72:3123:
     *  the stopped frame shows the kept text and the notice, nothing else). */
    val interrupted: Boolean = false,

    /** 2.6: the agent's emoji reaction on this row (newest wins). */
    val reaction: String = "",
    /** The durable wire row id (`user_row_id` from the submit ack; seeded rows
     *  carry their transcript `row_id`) — what `message.reaction` targets. */
    val wireRowId: Long? = null,
    // ── N11.4 (5.4/5.9): the turn's measured usage + the error row's Retry ──
    /** 5.9: the model that answered this turn (message.complete usage.model). */
    val usageModel: String = "",
    /** 5.9: the turn's total tokens (usage.total). */
    val usageTokens: Long = 0,
    /** 5.9: the turn's wall time (message.start → complete). */
    val turnMs: Long = 0,
    /** 5.4: the row offers /retry (Hermes' own "Retry the last message")
     *  when an error killed a live turn. */
    val retryable: Boolean = false,
    /** N17: this SYSTEM row is a server guard body (the model-switch
     *  confirm prose) — renders through the designed notice row (the D10
     *  needs-input language) with a pick-again affordance, never raw
     *  multi-line prose. Text verbatim from the payload. */
    val guardNotice: Boolean = false,
) {
    /** N7: the row's renderable text blocks — [textSegments] when the turn
     *  streamed live, else the whole [text] as one block (pre-N7 rows: every
     *  card above it, the shape they were written with). */
    fun orderedTextSegments(): List<String> =
        if (textSegments.isNotEmpty()) textSegments else if (text.isNotBlank()) listOf(text) else emptyList()

    /** N10: the row's renderable blocks in the order they happened — the pure
     *  form of AgentMessage's block walk (R4b P1). Every text segment is its
     *  own block; the cards that ran at a boundary (and the interim line that
     *  landed there) sit before the segment that follows them. Pre-N7 rows
     *  keep their written shape (one card block above one text block); a
     *  pre-N10 interim (no arrival key) never renders — it was the V6 stale
     *  line a finished turn kept, now cleared on complete. */
    fun orderedBlocks(): List<RowBlock> {
        val segments = orderedTextSegments()
        val cardGroups = tools.groupBy { it.beforeSegment }
        return buildList {
            for (k in 0..segments.size) {
                val cards = cardGroups[k].orEmpty()
                val interimHere = k == interimBeforeSegment && interim.isNotBlank()
                if (cards.isNotEmpty() || interimHere) add(RowBlock.Cards(cards, if (interimHere) interim else null))
                if (k < segments.size && segments[k].isNotBlank()) add(RowBlock.Text(segments[k]))
            }
        }
    }

    /** N10 (V2): a non-streamed interim is its own trailing part AT ARRIVAL —
     *  keyed to the current boundary like a tool card, replacing any earlier
     *  line (single-slot design) but never rendering above text that arrived
     *  before it. Blank text is ignored. */
    fun appendInterim(text: String): ChatMessage {
        val line = text.trim()
        if (line.isEmpty()) return this
        return copy(interim = line, interimBeforeSegment = textSegments.size)
    }

    /** N7: append streamed text to the trailing segment — or open a NEW segment
     *  when parts already attach above it (cards, or N10's interim line: text
     *  that arrives after a tool ran or a commentary line landed never sits
     *  above either, and separate segments never glue together). Keeps [text]
     *  the arrival-order concat.
     *
     *  PF2-2 (docs/research/PF2-app-performance.md): one StringBuilder pass per
     *  accumulated string per delta — the old `text + more` / `segs.last() +
     *  more` concat chains copied the accumulated length twice per delta
     *  (structurally O(n²) per turn; µs-scale at today's reply sizes). */
    fun appendStreamText(more: String): ChatMessage {
        if (more.isEmpty()) return this
        val segs = textSegments
        val partsOpen = tools.any { it.beforeSegment == segs.size } ||
            (interim.isNotBlank() && interimBeforeSegment == segs.size)
        return when {
            segs.isEmpty() -> {
                val open = StringBuilder(text).append(more).toString()
                copy(text = open, textSegments = listOf(open))
            }
            partsOpen -> copy(
                text = StringBuilder(text).append(more).toString(),
                textSegments = segs + more,
            )
            else -> {
                val open = StringBuilder(segs.last()).append(more).toString()
                copy(
                    text = StringBuilder(text).append(more).toString(),
                    textSegments = segs.toMutableList().also { it[it.lastIndex] = open },
                )
            }
        }
    }

    /** PF2-2: append streamed reasoning with ONE materialization per delta
     *  (StringBuilder single pass) — the REASONING_DELTA path used to run the
     *  same `reasoning + text` concat chain as the old appendStreamText. */
    fun appendReasoning(more: String): ChatMessage {
        if (more.isEmpty()) return this
        return copy(reasoning = StringBuilder(reasoning).append(more).toString())
    }

    /** N7: `message.complete` carries the FINAL response only — it replaces the
     *  CURRENT response: everything after the turn's LAST tool call (Desktop
     *  `currentResponseParts`/`mergeFinalAssistantText`, apps/desktop
     *  src/lib/chat-messages/parts.ts), never the segments the turn already
     *  showed. Blank keeps what streamed (Desktop's finalTail keeps the tail).
     *
     *  D12-F (V, 9 Oct 00:50): redirected/tool-interleaved turns complete with
     *  the CUMULATIVE turn text — the same paragraphs the turn streamed. The
     *  old append-after-cards path rendered every paragraph twice ("…briefed.
     *  On it — aligning the cards…"). Desktop's three guards, ported 1:1:
     *   - a final whose whitespace-normalized text equals the whole streamed
     *     turn CONFIRMS it — the streamed blocks stand, nothing is appended;
     *   - the final is checked against the text BEFORE the last tool call:
     *     an exact-prefix match strips it (the final owns only the tail), and
     *     a final that stops exactly there drops the provisional tail's text;
     *   - the tail the final owns replaces ALL tail segments (a trailing
     *     segment is provisional however many interleaves split it), landing
     *     as one segment below the cards. */
    fun replaceTrailingText(finalText: String): ChatMessage {
        if (finalText.isBlank()) return this
        val segs = textSegments
        val streamed = segs.joinToString("")
        if (streamed.isNotBlank() && streamed.normalizeWs() == finalText.normalizeWs()) return this
        // the current response starts after the LAST boundary: the last tool
        // call (Desktop) OR the N10 interim slot — Desktop seals an interim
        // into its own bubble, our single row marks the boundary instead
        val b = (
            maxOf(
                tools.maxOfOrNull { it.beforeSegment } ?: -1,
                if (interim.isNotBlank()) interimBeforeSegment else -1,
            )
            ).coerceIn(0, segs.size)
        val earlier = segs.subList(0, b)
        val earlierText = earlier.joinToString("")
        val tail = segs.subList(b, segs.size)
        val responseText =
            if (earlierText.isNotEmpty() && finalText.startsWith(earlierText)) finalText.substring(earlierText.length) else finalText
        val newTail = when {
            earlierText.isNotEmpty() && finalText == earlierText -> emptyList()
            responseText.isBlank() -> tail
            tail.joinToString("").let { it.isNotBlank() && it.normalizeWs() == responseText.normalizeWs() } -> tail
            else -> listOf(responseText)
        }
        val newSegs = earlier + newTail
        return copy(text = newSegs.joinToString(""), textSegments = newSegs)
    }

    /** Desktop parts.ts normalizeWs: collapse whitespace runs, trim — two
     *  texts the server joined with a space the stream never sent are still
     *  the same paragraph. */
    private fun String.normalizeWs(): String = trim().replace(Regex("\\s+"), " ")

    /** A1/N7: a late interrupted complete settles the response that was cut
     *  off — its text IS the trailing segment's response (it streamed before
     *  its tool ran), so it replaces that segment; the cards keep their marks. */
    fun settleInterruptedText(finalText: String): ChatMessage {
        if (finalText.isBlank()) return this
        val segs = textSegments
        return if (segs.isEmpty()) {
            copy(text = finalText, textSegments = listOf(finalText))
        } else {
            copy(text = segs.dropLast(1).joinToString("") + finalText, textSegments = segs.dropLast(1) + finalText)
        }
    }
}

/** N10: one renderable block of an assistant row, in arrival order — the
 *  pure model [ChatMessage.orderedBlocks] walks (R4b P1). A turn is drawn in
 *  the order it happened: each stretch of reply text as its own block, with
 *  the tool cards that ran before it (and the interim line that landed
 *  there) above it. */
sealed interface RowBlock {
    /** A boundary block: the tool cards that ran at this boundary, plus the
     *  non-streamed interim commentary line that arrived here (renders as one
     *  agent block — cards, then the dim one-liner under them). */
    data class Cards(val tools: List<ToolCall>, val interim: String?) : RowBlock

    /** One stretch of reply text. */
    data class Text(val text: String) : RowBlock
}

/** Socket lifecycle reflected in the status chip. */
enum class ConnectionState { OFFLINE, CONNECTING, CONNECTED, RECONNECTING, FAILED }

/**
 * N16 (R4e): the exact offline fact, kept from the transport status all the
 * way into the chip — the app knows why it is offline and says so.
 */
enum class OfflineReason { TAILSCALE_OFF, NO_NETWORK, RETRYING, HALTED }

/**
 * A server→client request rendered as an inline card (A4): approvals,
 * clarifies and masked inputs the agent asks V directly. Withdrawn
 * (`request.cancel`) or answered cards leave the list.
 */
data class PromptCard(
    val id: String,
    val kind: Kind,
    val title: String,
    val detail: String,
    val questions: List<Question>,
    /** Masked text input (sudo/secret/vault) instead of option buttons. */
    val masked: Boolean = false,
    /** Free-text when a question offers no choices. */
    val freeText: Boolean = false,
) {
    enum class Kind { APPROVAL, CLARIFY, MASKED_INPUT, UNSUPPORTED }

    data class Question(
        val id: String,
        val text: String,
        val options: List<Option>,
        val multiSelect: Boolean = false,
    )

    data class Option(val value: String, val label: String, val destructive: Boolean = false)

    /** True when answering needs one text value (masked or free-text single). */
    val wantsText: Boolean get() = masked || (freeText && questions.size == 1)
}
