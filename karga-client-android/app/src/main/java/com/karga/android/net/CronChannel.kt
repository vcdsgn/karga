package com.karga.android.net

import com.karga.android.contract.GatewayJson
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.contract.generated.MessageCompletePayload
import com.karga.android.contract.generated.SessionCreateParams
import com.karga.android.contract.generated.SessionListParams
import com.karga.android.contract.generated.SessionListRow
import com.karga.android.contract.generated.SessionResumeParams
import com.karga.android.contract.generated.TranscriptMessage
import com.karga.android.contract.flattenText
import com.karga.android.contract.payloadAs
import com.karga.android.contract.resultAs
import com.karga.android.domain.ChatMessage
import com.karga.android.domain.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * E1 — the cron channel: Hermes's canonical session titled exactly `Bot Chat`
 * (the target of the delivery token `bot-chat[:<profile>]`, `cron/scheduler_delivery.py:773`
 * `_deliver_to_bot_chat`). Cron-job results land THERE, never in V's chats:
 * separate session, own unread counter, own notifications.
 *
 * Parity source: Desktop's Bot Mode (`apps/desktop/src/AGENTS.md`, Bot Mode section;
 * `apps/desktop/src/plugins/hermes-bots/canonical-chat.ts`). Same invariants:
 *  - identity is the TITLE registry, resolved EVERY bind (`session.list {title,
 *    include_hidden:true}` — lineages resolve to the tip via `resolved_id`);
 *  - adopt-before-mint (`title` has no DB-level UNIQUE, `methods_session.py:497`
 *    — never a second titled row);
 *  - born hidden on create.
 *
 * One deliberate difference (V's decision, 2 Oct 2026): `/new` anywhere — including
 * while viewing the cron channel — starts a new REGULAR chat. The cron channel is
 * never rotated, reset or compacted by the app; Hermes's own compression handles
 * its length. (Desktop instead reroutes `/new`→`/compact` inside its Bot Chats.)
 *
 * Delivery mechanics (R-b, upstream at HEAD 36922ad0): the scheduler hands the job
 * text to the canonical LIVE OWNER as a mailbox ticket (`tools/bot_live_delivery.py:197`
 * `deliver_to_live_owner`); the dashboard's poller claims it at an idle boundary and
 * runs it as a real prompt turn (`tui_gateway/session_notifications.py:625`
 * `_poll_bot_live_delivery_once` → `_run_prompt_submit`). Over the wire the app sees
 * the ordinary `message.start`/`message.delta`/`message.complete` events for the
 * agent's REPLY — the inbound `[Cronjob "<name>" output — …]` user row is transcript-
 * only (it appears in the next `session.resume` seed). The job NAME therefore comes
 * from the transcript row, never invented: [CronChannelPolicy.jobLabel].
 */

/** The one canonical title (must equal Desktop's `CANONICAL_CHAT_TITLE` / the CLI's `-c "Bot Chat"`). */
const val CRON_CHANNEL_TITLE = "Bot Chat"

/** Intent extra: the notification tap asks the app to open the cron channel. */
const val EXTRA_OPEN_CRON_CHANNEL = "com.karga.android.open_cron_channel"

/**
 * N14 (R4c §2.5): the stored-transcript watch runs ON OPEN and ON WAKE only —
 * the sidecar's observer now holds Bot Chat live around the clock and pushes,
 * so the 30 s background timer is gone (120 wakes/h → 0). Kicks: an Online
 * transport, an app foreground transition, and every wake (doorbell or the
 * D fallback's 15-min tick). A mid-turn read still settles on the next kick
 * (the observer pushes when the turn completes).
 */

/**
 * E2 — the watch's last-seen mark: the registry tip and its display-message
 * count (the poll's growth signal), plus the durable row-id anchor that says
 * which transcript rows are fresh (`session.history` attaches row ids; they are
 * global DB autoincrement, so the anchor survives a compression rotation).
 * Persisted beside the cron channel's stored history, stored-id keyed (B1).
 *
 * E3 additions (both default off, so pre-E3 marks still decode):
 *  - [absent]: the title lookup found NO row when this mark was taken. The row that
 *    appears after absence is NEW for this app — never a silent baseline. The
 *    row-id anchor is KEPT across the absence (row ids are global), so a row that
 *    returns still only offers rows past it; a never-anchored absence (fresh
 *    install, baseline never completed) makes every id-bearing row fresh.
 *  - [pendingUserRowId]: the trailing delivered turn's user row while its reply may
 *    still be growing (the settle gate) — the poll loop re-checks even without growth.
 */
@Serializable
data class CronWatchMark(
    @SerialName("tip_id")
    val tipId: String,
    val count: Long,
    val rowId: Long? = null,
    @SerialName("absent")
    val absent: Boolean = false,
    @SerialName("pending_user_row_id")
    val pendingUserRowId: Long? = null,
)

/**
 * E2 — the exact-title lookup's row as the watch needs it: the contract's
 * `SessionListRow` plus `live_message_count`, which the generated v1 subset
 * predates (the field rides `_session_row_summary` when `db=` is passed —
 * `methods_session.py:120` — and `_session_list_by_title` passes it, ~L540).
 * Hand-written like `contract/SessionSteer.kt`: shape verbatim from the
 * OpenRPC contract, decoded through the same tolerant [GatewayJson].
 */
@Serializable
data class CronWatchRow(
    val id: String,
    @SerialName("resolved_id")
    val resolvedId: String? = null,
    val title: String = "",
    @SerialName("message_count")
    val messageCount: Long = 0,
    @SerialName("live_message_count")
    val liveMessageCount: Long? = null,
)

/** E2 — `session.history` result (out-of-subset wire shape, contract-verbatim). */
@Serializable
data class CronHistoryResult(
    val count: Long = 0,
    val messages: List<TranscriptMessage> = emptyList(),
)

/**
 * Pure E1 decisions — no Android imports, JVM-testable.
 */
object CronChannelPolicy {

    /** `[Cronjob "` — the opener of the user row a cron delivery writes into the transcript. */
    private const val CRON_ROW_PREFIX = "[Cronjob \""

    /** What [CronChannelController.ensureBound] does first on an Online transport. */
    sealed interface BindPlan {
        /** Registry hit: adopt this STORED id (`resolved_id` follows compression to the tip). */
        data class Adopt(val storedSessionId: String) : BindPlan

        /** No titled row anywhere: mint one (hidden, titled — once). */
        data object Mint : BindPlan
    }

    /**
     * Adopt-or-mint. `session.list {title}` returns at most the exact-titled row
     * (`methods_session.py:540 _session_list_by_title`); a hit means ADOPT — the
     * title is not UNIQUE in the DB, so minting beside an existing row is the one
     * forbidden outcome (Desktop's 2026-08 fork loop). `resolved_id` is the
     * compression tip when the lineage moved — that is the durable handle.
     */
    fun bindPlan(rows: List<SessionListRow>): BindPlan {
        val row = rows.firstOrNull { it.title == CRON_CHANNEL_TITLE } ?: return BindPlan.Mint
        return BindPlan.Adopt(row.resolvedId ?: row.id)
    }

    /**
     * The duplicate-title guard for the mint lane: after `session.create` the
     * registry is re-read — if a DIFFERENT titled row exists (we lost a create
     * race; `set_session_title` silently drops conflicting titles, so OUR row was
     * minted untitled), the titled row wins and is adopted. Never two titled rows.
     */
    fun mintGuard(createdStoredId: String, rows: List<SessionListRow>): BindPlan {
        val titled = rows.firstOrNull { it.title == CRON_CHANNEL_TITLE } ?: return BindPlan.Mint
        val tip = titled.resolvedId ?: titled.id
        return if (tip == createdStoredId) BindPlan.Mint else BindPlan.Adopt(tip)
    }

    /** V's `/new` decision: ALWAYS a fresh regular chat; the cron channel is never its target. */
    sealed interface NewChatDirective {
        /**
         * Start a fresh regular session. [carryRowsOver] is false when leaving the
         * cron channel: its rows belong to the cron channel's own history key and
         * never follow `/new` into a regular chat.
         */
        data class StartFreshRegular(val carryRowsOver: Boolean) : NewChatDirective
    }

    fun onNewChat(currentStoredId: String?, cronStoredId: String?): NewChatDirective =
        NewChatDirective.StartFreshRegular(carryRowsOver = cronStoredId == null || currentStoredId != cronStoredId)

    /** A transcript user row written by a cron delivery. */
    fun isCronDeliveryRow(text: String): Boolean = text.startsWith(CRON_ROW_PREFIX)

    /** The job's own name from its delivery row (`[Cronjob "name" output — …]`); null when the row isn't one. */
    fun jobLabel(text: String): String? =
        text.takeIf { isCronDeliveryRow(it) }
            ?.removePrefix(CRON_ROW_PREFIX)
            ?.substringBefore('"')
            ?.takeIf { it.isNotBlank() }

    /**
     * Where a live delivery goes. This is the notification-vs-banner-vs-append
     * matrix from the brief:
     *  - app open ON the cron channel → append only (the thread renders it);
     *  - app open on another chat → stored + unread + in-app banner flag (no system notification);
     *  - app in the background → stored + unread + a system notification on the
     *    app's `cron` Android channel (lockscreen PRIVATE).
     */
    sealed interface DeliveryRouting {
        data object AppendOnly : DeliveryRouting

        data class StoreAndFlag(
            val banner: CronBanner,
        ) : DeliveryRouting

        data class StoreAndNotify(
            val banner: CronBanner,
            val notice: CronDeliveryNotice,
        ) : DeliveryRouting
    }

    fun routeDelivery(
        viewingCronChannel: Boolean,
        appInForeground: Boolean,
        delivery: CronDelivery,
        storedId: String,
    ): DeliveryRouting = when {
        viewingCronChannel -> DeliveryRouting.AppendOnly
        appInForeground -> DeliveryRouting.StoreAndFlag(CronBanner(delivery))
        else -> DeliveryRouting.StoreAndNotify(
            CronBanner(delivery),
            CronDeliveryNotice(key = "cron:$storedId:${delivery.id}"),
        )
    }

    // ── E2: the stored-transcript watch ─────────────────────────────

    /**
     * The watch's read of one title-lookup row: the compression tip plus its
     * display-message count. Falls back to the denormalized `message_count`
     * when the live count is absent (older stores), per the brief.
     */
    fun watchMarkOf(row: CronWatchRow): CronWatchMark = CronWatchMark(
        tipId = row.resolvedId ?: row.id,
        count = row.liveMessageCount ?: row.messageCount,
    )

    /** What one poll does with the registry row. */
    sealed interface WatchPlan {
        /** First poll after install with the row ALREADY there: record the baseline SILENTLY — history that was already there never notifies. */
        data class Baseline(val mark: CronWatchMark) : WatchPlan

        /** E3 — the row APPEARED after a recorded absence: everything past the (possibly null) anchor is fresh for this app. */
        data class Emerged(val mark: CronWatchMark) : WatchPlan

        /** Nothing grew (or the count went backwards — a rewind): stand down. */
        data object Quiet : WatchPlan

        /** Same tip, more rows — or a still-settling turn ([CronWatchMark.pendingUserRowId]): read the fresh rows past the anchor. */
        data class Growth(val mark: CronWatchMark) : WatchPlan

        /** `resolved_id` moved (compression): re-resume the new tip through B1's lane, THEN read. */
        data class Rotate(val mark: CronWatchMark) : WatchPlan
    }

    fun watchPlan(last: CronWatchMark?, next: CronWatchMark): WatchPlan = when {
        last == null -> WatchPlan.Baseline(next)
        last.absent -> WatchPlan.Emerged(next) // absence was observed: the row is new, whatever its tip
        next.tipId != last.tipId -> WatchPlan.Rotate(next)
        last.pendingUserRowId != null -> WatchPlan.Growth(next) // settle re-check, even without growth
        next.count > last.count -> WatchPlan.Growth(next)
        else -> WatchPlan.Quiet
    }

    /** E3 — the mark recorded when the title lookup finds no row: absent, count 0, the anchor KEPT. */
    fun absentMark(previous: CronWatchMark?): CronWatchMark =
        CronWatchMark(tipId = "", count = 0, rowId = previous?.rowId, absent = true)

    // ── PF3-2: the quiet tick's shared listing ─────────────────────

    /**
     * PF3-2 — the Bot Chat row inside a wake digest's `session.list`
     * (`include_hidden: true` — canonical chats are always hidden, so the
     * plain listing never carries them). Mapped verbatim: a BULK row has no
     * `resolved_id` (no tip resolution) and no `live_message_count`
     * (methods_session.py's bulk lane omits it on purpose) — exactly the
     * shape [sharedRowStandDown] is allowed to reason about.
     */
    fun cronRowOf(rows: List<SessionListRow>): CronWatchRow? =
        rows.firstOrNull { it.title == CRON_CHANNEL_TITLE }?.let { row ->
            CronWatchRow(
                id = row.id,
                resolvedId = row.resolvedId,
                title = row.title,
                messageCount = row.messageCount,
                liveMessageCount = row.liveMessageCount,
            )
        }

    /**
     * PF3-2 — may the watch STAND DOWN on a wake's shared listing row (no
     * exact-title lookup of its own)? The shared row is a bulk-listing row:
     * its `message_count` may legitimately differ from a title lookup's
     * `live_message_count` (the denormalized count also counts folded rows —
     * methods_profiles.py `_live_count_field`), so it may ONLY be compared
     * against a PRIOR SHARED reading, never against the watch's own
     * live-count marks. Guards: a previous shared reading exists; the watch
     * is baselined, not absent (absence→emergence is a state change the full
     * poll must record) and not mid-turn; and the count did not grow —
     * mirroring [watchPlan], a rewind is Quiet too.
     */
    fun sharedRowStandDown(lastSharedCount: Long?, row: CronWatchRow, mark: CronWatchMark?): Boolean {
        if (lastSharedCount == null) return false // first shared reading: count types must not mix
        if (mark == null || mark.absent || mark.pendingUserRowId != null) return false
        return row.messageCount <= lastSharedCount
    }

    /**
     * The transcript rows past the mark's durable anchor. Row ids are global
     * DB autoincrement, so this is exact even across a compression rotation;
     * rows without a row id never count as fresh (fail quiet, never duplicate).
     *
     * E3: a NULL anchor no longer means "nothing is fresh". A null anchor can
     * only be recorded when the baseline read saw no row ids AT ALL (older
     * stores, or a baseline before the row existed) — so any row that DOES
     * carry an id provably arrived after that mark. Dropping those rows is how
     * the first delivery after absence was absorbed as history (the PM finding).
     */
    fun freshWatchRows(mark: CronWatchMark?, rows: List<TranscriptMessage>): List<TranscriptMessage> {
        val anchor = mark?.rowId ?: return rows.filter { it.rowId != null }
        return rows.filter { (it.rowId ?: Long.MIN_VALUE) > anchor }
    }

    /** One delivered cron turn out of fresh transcript rows: the user row plus its following assistant rows. */
    data class WatchedDelivery(
        val label: String?,
        val userRowId: Long?,
        val userText: String,
        val replyText: String,
        val replyRowId: Long?,
    )

    /** Groups fresh rows into delivered turns — a `[Cronjob "…" output — …]` user row and the reply after it. */
    fun deliveriesFrom(rows: List<TranscriptMessage>): List<WatchedDelivery> {
        val out = mutableListOf<WatchedDelivery>()
        var i = 0
        while (i < rows.size) {
            val row = rows[i]
            val text = row.text.orEmpty()
            if (row.role == "user" && isCronDeliveryRow(text)) {
                val reply = StringBuilder()
                var replyRowId: Long? = null
                var j = i + 1
                while (j < rows.size && rows[j].role != "user") {
                    if (replyRowId == null) replyRowId = rows[j].rowId
                    rows[j].text?.let {
                        if (reply.isNotEmpty()) reply.append('\n')
                        reply.append(it)
                    }
                    j++
                }
                out += WatchedDelivery(
                    label = jobLabel(text),
                    userRowId = row.rowId,
                    userText = text,
                    replyText = reply.toString(),
                    replyRowId = replyRowId,
                )
                i = j
            } else {
                i++
            }
        }
        return out
    }

    /** Whitespace-folded comparison form — the live and watch paths flatten replies differently. */
    fun normalizeForDedupe(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    /**
     * E3 — does this poll's read look like a FINISHED turn? Two signals, because neither
     * alone is conclusive: the trailing fresh row is an assistant row that actually carries
     * text (the CLI fallback writes the reply row once, at the end of the turn — tool rows
     * carry no `text` in the projection, session_history.py `_history_to_messages`), AND
     * the display count did not move since the previous poll (`live_message_count`; the
     * title-lookup row exposes no end marker — `_session_row_summary`, methods_session.py:118,
     * offers only counts). A poll that lands mid-turn fails one of the two and holds.
     */
    fun turnSettled(rows: List<TranscriptMessage>, previousCount: Long, observedCount: Long): Boolean {
        if (observedCount != previousCount) return false
        val last = rows.lastOrNull() ?: return false
        return last.role == "assistant" && !last.text.isNullOrBlank()
    }

    /**
     * E3 — the deliveries this poll may NOTIFY. With an unsettled read the TRAILING turn
     * is withheld (its reply may still be growing — a new user row proves every earlier
     * turn complete by construction); a blank reply never notifies (there is nothing to read).
     */
    fun notifiableDeliveries(deliveries: List<WatchedDelivery>, settled: Boolean): List<WatchedDelivery> =
        (if (settled || deliveries.isEmpty()) deliveries else deliveries.dropLast(1))
            .filter { it.replyText.isNotBlank() }

    /**
     * Stable identity of one delivered turn (a hash of the reply text, the one
     * thing both paths see). Dedupes the live event path against the watch when
     * both notice the same CLI-fallback delivery.
     */
    fun deliveryIdentity(replyText: String): String =
        normalizeForDedupe(replyText).hashCode().toUInt().toString(16)

    /**
     * A poll that finds the turn still running looks again after this long, this many times at the most, before
     * the watch waits for its next kick: a wake that lands after the reply row (the server pushes once the turn
     * is finished) needs the settle poll to notify, and a turn that runs longer than all the looks is read by the
     * wake the server sends when it ends.
     */
    const val SETTLE_REPOLL_MS = 3_000L
    const val SETTLE_REPOLL_MAX = 20

    /** Stable dedup/replace key for a single watched delivery's notification. */
    fun watchDeliveryKey(storedId: String, userRowId: Long?): String = "cron:$storedId:row${userRowId ?: -1}"

    /** Stable dedup/replace key for a backlog batch's summary notification (tip plus row count). */
    fun watchBatchKey(storedId: String, mark: CronWatchMark): String = "cronwatch:$storedId:${mark.tipId}:${mark.count}"

    /** Where a watch batch goes — E1's routing matrix, applied ONCE per batch. */
    sealed interface WatchRouting {
        data object AppendOnly : WatchRouting
        data class Flag(val banner: CronBanner, val unreadDelta: Int) : WatchRouting
        data class Post(val banner: CronBanner, val unreadDelta: Int, val notice: CronDeliveryNotice) : WatchRouting
    }

    /**
     * One routing decision for a whole batch: viewing → append only; foreground
     * elsewhere → banner; background → ONE system notification — a single
     delivery posts alone, a backlog (N > 1) posts ONE notice, never N. The banner
     * carries the newest job's name and result; the notice carries neither.
     */
    fun routeWatchBatch(
        viewingCronChannel: Boolean,
        appInForeground: Boolean,
        deliveries: List<WatchedDelivery>,
        storedId: String,
        mark: CronWatchMark,
    ): WatchRouting {
        val newest = deliveries.lastOrNull()
        val banner = CronBanner(
            label = newest?.label,
            preview = newest?.let { previewOf(it.replyText) } ?: "",
            atMs = 0L,
        )
        return when {
            deliveries.isEmpty() -> WatchRouting.AppendOnly // nothing new to surface (e.g. the live path already routed it)
            viewingCronChannel -> WatchRouting.AppendOnly
            appInForeground -> WatchRouting.Flag(banner, deliveries.size)
            deliveries.size == 1 -> WatchRouting.Post(
                banner,
                1,
                CronDeliveryNotice(key = watchDeliveryKey(storedId, deliveries[0].userRowId)),
            )
            else -> WatchRouting.Post(
                banner,
                deliveries.size,
                CronDeliveryNotice(key = watchBatchKey(storedId, mark)),
            )
        }
    }
}

/** One delivered cron result as the app models it. The preview is the agent's reply. */
data class CronDelivery(
    /** Stable id from the completing event's seq — dedupes replayed frames. */
    val id: String,
    /** The job's name when known (transcript row); the live wire carries only the reply. */
    val label: String? = null,
    /** The reply's first line(s), preview-trimmed. */
    val preview: String,
    /** The full reply text (stored under the cron session's history key). */
    val text: String,
    val atMs: Long,
)

/** The in-app banner payload (D2 renders it; tapping opens the cron channel). */
data class CronBanner(
    val label: String?,
    val preview: String,
    val atMs: Long,
) {
    constructor(delivery: CronDelivery) : this(delivery.label, delivery.preview, delivery.atMs)
}

/**
 * A cron delivery's system-notification payload: the key to post under, and nothing else. The notice shows fixed
 * words — never the job's name or its result — on its own, private channel; [CronBanner] carries those inside the app.
 */
data class CronDeliveryNotice(
    /** Stable dedup/replace key (`cron:<stored id>:<seq>`). */
    val key: String,
)

/** Read-only state D2 and the conversation build on. */
interface CronChannelState {
    /** The cron channel's STORED session id (B1 identity — the history key), null until bound. */
    val cronStoredId: StateFlow<String?>

    /** Delivery count V hasn't seen (cleared when the cron channel becomes the visible chat). */
    val unread: StateFlow<Int>

    /** The most recent delivery (label/time/preview) — drawer + banner seeding. */
    val lastDelivery: StateFlow<CronDelivery?>

    /** Non-null while a delivery landed on a non-visible chat (D2's banner). */
    val banner: StateFlow<CronBanner?>

    /** Non-null while the backend refuses the cron session (single-owner fence) — visible, never silent. */
    val fence: StateFlow<String?>
}

/** The gateway calls the controller needs (fakes in tests; [GatewayCronGateway] in production). */
interface CronGateway {
    suspend fun listByTitle(title: String): List<SessionListRow>

    suspend fun resumeStored(storedSessionId: String, profile: String): CronBind

    suspend fun createTitled(title: String, profile: String): CronBind

    /**
     * E2 — the exact-title lookup WITH `live_message_count` (the watch's poll).
     * Default null = this gateway cannot watch (legacy fakes): the watch stands down.
     */
    suspend fun titleWatchRow(): CronWatchRow? = null

    /** E2 — `session.history` on a HELD runtime session: the durable DB re-read. Default = nothing. */
    suspend fun historyFor(runtimeSessionId: String): CronHistoryResult = CronHistoryResult()
}

/** A successful bind: the (re-minted) runtime id, the durable stored id, and the transcript seed. */
data class CronBind(
    val runtimeSessionId: String,
    val storedSessionId: String,
    val seed: List<TranscriptMessage>,
)

/** `session.list`'s result as the watch decodes it (contract-verbatim; [CronWatchRow]). */
@Serializable
private data class CronTitleLookupResult(val sessions: List<CronWatchRow> = emptyList())

/** Production adapter: the typed helpers on [GatewayClient]. */
class GatewayCronGateway(private val client: GatewayClient) : CronGateway {

    // Bots (karga-dev #15): the cron channel is the default bot's Bot Chat, whichever bot is on screen
    override suspend fun listByTitle(title: String): List<SessionListRow> = kotlinx.coroutines.withContext(BotPin.DEFAULT) {
        client.sessionList(SessionListParams(title = title, includeHidden = true)).sessions
    }

    override suspend fun resumeStored(storedSessionId: String, profile: String): CronBind = kotlinx.coroutines.withContext(BotPin.DEFAULT) {
        client.sessionResume(
            SessionResumeParams(sessionId = storedSessionId, source = "karga", profile = profile),
        ).result.let { CronBind(it.sessionId, it.storedSessionId ?: storedSessionId, it.messages) }
    }

    override suspend fun createTitled(title: String, profile: String): CronBind = kotlinx.coroutines.withContext(BotPin.DEFAULT) {
        client.sessionCreate(
            SessionCreateParams(title = title, hidden = true, source = "karga", profile = profile),
        ).let { CronBind(it.sessionId, it.storedSessionId, it.messages) }
    }

    /**
     * E2 — the watch poll: the same exact-title lookup as the bind, decoded with
     * the live count the generated subset predates. The row carries it because
     * `_session_list_by_title` passes `db=` to the row summary (methods_session.py:540-566).
     */
    override suspend fun titleWatchRow(): CronWatchRow? = kotlinx.coroutines.withContext(BotPin.DEFAULT) { titleWatchRowOfDefault() }

    private suspend fun titleWatchRowOfDefault(): CronWatchRow? {
        val params = GatewayJson.encodeToJsonElement(
            SessionListParams.serializer(),
            SessionListParams(title = CRON_CHANNEL_TITLE, includeHidden = true),
        )
        val rows = client.request("session.list", params)
            .resultAs(CronTitleLookupResult.serializer())
            .sessions
        return rows.firstOrNull { it.title == CRON_CHANNEL_TITLE }
    }

    /**
     * E2 — the fresh-row read: `session.history` re-reads the DB (methods_session.py:1993),
     * which is the whole point — the CLI fallback writes rows no live event ever carried.
     */
    override suspend fun historyFor(runtimeSessionId: String): CronHistoryResult = kotlinx.coroutines.withContext(BotPin.DEFAULT) {
        client.request(
            "session.history",
            buildJsonObject { put("session_id", JsonPrimitive(runtimeSessionId)) },
        ).resultAs(CronHistoryResult.serializer())
    }
}

/**
 * Owns the cron channel's lifecycle beside the chat V is viewing:
 * adopt-or-create the `Bot Chat` session on every Online transport, keep it
 * resumed (its events stream to this connection), route deliveries to
 * storage/unread/banner/notification, and expose open intents for the UI.
 *
 * The visible thread (when V IS on the cron channel) belongs to the
 * conversation ViewModel exactly like any chat — the controller never renders;
 * it stands down to [CronChannelPolicy.DeliveryRouting.AppendOnly] then.
 */
class CronChannelController(
    private val scope: CoroutineScope,
    private val gateway: suspend () -> CronGateway?,
    private val history: ChatHistoryStore,
    private val profile: () -> String,
    /** System-notification sink (the NotificationCoordinator); null in tests. */
    private val poster: ((CronDeliveryNotice) -> Unit)? = null,
    /** Foreground knowledge (ForegroundTracker) — gates banner vs system notification. */
    private val appInForeground: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) : CronChannelState {

    private val _cronStoredId = MutableStateFlow<String?>(null)
    override val cronStoredId: StateFlow<String?> = _cronStoredId.asStateFlow()

    private val _unread = MutableStateFlow(0)
    override val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _lastDelivery = MutableStateFlow<CronDelivery?>(null)
    override val lastDelivery: StateFlow<CronDelivery?> = _lastDelivery.asStateFlow()

    private val _banner = MutableStateFlow<CronBanner?>(null)
    override val banner: StateFlow<CronBanner?> = _banner.asStateFlow()

    private val _fence = MutableStateFlow<String?>(null)
    override val fence: StateFlow<String?> = _fence.asStateFlow()

    /** The cron session's runtime id while bound — the NotificationCoordinator suppresses the generic lane for it. */
    val cronRuntimeId = MutableStateFlow<String?>(null)

    private val _openRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val openRequests: SharedFlow<String> = _openRequests.asSharedFlow()

    /** The stored id of the chat currently on screen (the ViewModel reports binds); null = none. */
    private val visibleStoredId = MutableStateFlow<String?>(null)

    private var bindJob: Job? = null
    private var eventJob: Job? = null
    private var watchJob: Job? = null

    /** E2 — the watch's last-seen mark (hydrated from the store on the first poll; null = not yet baselined). */
    private var watchMark: CronWatchMark? = null

    /** Wakes the watch on demand: app foreground, transport Online, and every wake (N14). */
    private val watchKick = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** E2 — reply identities the LIVE path already routed (bounded; the store covers restarts). */
    private val recentLiveIdentities = ArrayDeque<String>()

    /**
     * The hold is told when the watch finds a Bot Chat turn still running, and when a poll finds it settled: no
     * event of that turn reaches the socket (it runs in the gateway process), so the watch vouches for it and the
     * TURN hold keeps the socket for it.
     */
    var onTurnState: ((running: Boolean, runtimeId: String) -> Unit)? = null

    /** E2: the looks a still-running turn gets after one kick (see [CronChannelPolicy.SETTLE_REPOLL_MAX]). */
    private var settleRepolls = 0
    private var settleJob: Job? = null

    /** The kick about to be taken is one of the watch's own looks, not a wake, a foreground or a reconnect. */
    private var settleLook = false

    /** What the hold was last told (a new connection re-derives it: the park clears the machine's turns). */
    private var turnVouchedFor = false

    /**
     * PF3-2: a quiet-eligible wake (fallback tick / service restart) is in
     * flight — its digest is taking the wake's ONE `session.list`, so the
     * Online-transition kick is HELD until [endQuietWake] decides whether the
     * watch stands down on that shared listing or pays its own title lookup.
     */
    @Volatile private var quietWakeHolding = false

    /** PF3-2: the last SHARED listing's Bot Chat `message_count` — same-type growth signal (see [CronChannelPolicy.sharedRowStandDown]). */
    private var lastSharedCronCount: Long? = null

    /** Attach to the runtime's client stream: rebind on every Online transport. */
    fun attach(clients: StateFlow<GatewayClient?>) {
        scope.launch {
            clients.collect { client ->
                bindJob?.cancel()
                eventJob?.cancel()
                watchJob?.cancel()
                cronRuntimeId.value = null
                if (client == null) return@collect
                bindJob = scope.launch {
                    client.status.collect { status ->
                        if (status is TransportStatus.Online) {
                            ensureBound()
                            if (quietWakeHolding) {
                                // PF3-2: the wake's digest is listing already — hold this kick;
                                // endQuietWake consumes it (stand-down) or releases it (full poll)
                            } else {
                                watchKick.tryEmit(Unit) // E2: check immediately on reconnect
                            }
                        }
                    }
                }
                eventJob = scope.launch {
                    cronRuntimeId.flatMapLatest { sid ->
                        if (sid == null) emptyFlow() else client.events.filter { it.frame.params.sessionId == sid }
                    }.collect { frame -> onCronEvent(frame) }
                }
                // E2/N14: the stored-transcript watch — one poll per kick (Online,
                // foreground, wake); catches CLI-fallback deliveries no live event carries
                watchJob = scope.launch { runWatchLoop(client) }
            }
        }
    }

    /**
     * Adopt-or-mint + resume. Retries with backoff inside this coroutine on
     * transient failures; a REFUSAL (single-owner fence) surfaces via [fence]
     * and waits for the next Online transition instead of spinning.
     */
    private suspend fun ensureBound() {
        if (_cronStoredId.value != null && cronRuntimeId.value != null) return
        var attempt = 0
        while (true) {
            val gw = gateway() ?: return
            try {
                val plan = CronChannelPolicy.bindPlan(gw.listByTitle(CRON_CHANNEL_TITLE))
                val bind = when (plan) {
                    is CronChannelPolicy.BindPlan.Adopt -> gw.resumeStored(plan.storedSessionId, profile())
                    is CronChannelPolicy.BindPlan.Mint -> {
                        val created = gw.createTitled(CRON_CHANNEL_TITLE, profile())
                        // duplicate-title guard: a lost create race minted an UNTITLED
                        // row (set_session_title drops conflicts) — the titled row wins.
                        when (val guard = CronChannelPolicy.mintGuard(created.storedSessionId, gw.listByTitle(CRON_CHANNEL_TITLE))) {
                            is CronChannelPolicy.BindPlan.Adopt -> {
                                log("E1 cron channel: create race lost — adopting the titled row")
                                gw.resumeStored(guard.storedSessionId, profile())
                            }
                            is CronChannelPolicy.BindPlan.Mint -> created
                        }
                    }
                }
                _fence.value = null
                _cronStoredId.value = bind.storedSessionId
                cronRuntimeId.value = bind.runtimeSessionId
                seedLastDelivery(bind.seed)
                log("E1 cron channel bound (stored=${bind.storedSessionId})")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.karga.android.contract.RpcException) {
                if (e.isOwnershipRefusal()) {
                    _fence.value = "Bot Chat is held by another surface (the desktop or a CLI chat) — deliveries will land there until it closes. ${e.message}"
                    log("E1 cron channel fenced: ${e.code} ${e.message}")
                    return // visible; retried on the next Online transition
                }
                if (!retryOrFail(++attempt, e.message ?: "rpc ${e.code}")) return
            } catch (e: Exception) {
                if (!retryOrFail(++attempt, e.message ?: e::class.simpleName ?: "error")) return
            }
        }
    }

    /** Delay-and-retry; false = give up (the next Online transition restarts the bind anyway). */
    private suspend fun retryOrFail(attempt: Int, detail: String): Boolean {
        if (attempt >= MAX_BIND_ATTEMPTS) {
            log("E1 cron channel bind gave up after $attempt attempts ($detail) — waiting for the next reconnect")
            return false
        }
        delay(BIND_RETRY_BASE_MS shl (attempt - 1).coerceAtMost(4))
        return true
    }

    private fun com.karga.android.contract.RpcException.isOwnershipRefusal(): Boolean =
        code == 4090 || message.orEmpty().contains("live owner", ignoreCase = true) ||
            message.orEmpty().contains("could not safely reserve", ignoreCase = true)

    /** The transcript seed carries the delivery rows — prime label/preview for the drawer and banner. */
    private fun seedLastDelivery(seed: List<TranscriptMessage>) {
        val lastUserRow = seed.lastOrNull { it.role == "user" }?.text ?: return
        val label = CronChannelPolicy.jobLabel(lastUserRow) ?: return
        val reply = seed.lastOrNull { it.role == "assistant" }?.text ?: return
        _lastDelivery.value = CronDelivery(
            id = "seed",
            label = label,
            preview = previewOf(reply),
            text = reply,
            atMs = now(),
        )
    }

    private fun onCronEvent(frame: GatewayFrame.Event) {
        when (frame.frame.params.type) {
            GatewayEvents.MESSAGE_COMPLETE -> {
                val payload = runCatching { frame.payloadAs(MessageCompletePayload.serializer()) }.getOrNull() ?: return
                // the wire carries only the agent's reply (R-b) — flatten like every message consumer
                onDeliveryText(payload.text.flattenText(), frame.frame.params.seq)
            }
            else -> Unit
        }
    }

    private fun onDelivery(delivery: CronDelivery, storedId: String) {
        val viewing = visibleStoredId.value == storedId
        when (val route = CronChannelPolicy.routeDelivery(viewing, appInForeground(), delivery, storedId)) {
            CronChannelPolicy.DeliveryRouting.AppendOnly -> Unit // the visible thread renders and persists it
            is CronChannelPolicy.DeliveryRouting.StoreAndFlag -> {
                store(delivery, storedId)
                _unread.value += 1
                _banner.value = route.banner
                _lastDelivery.value = delivery
            }
            is CronChannelPolicy.DeliveryRouting.StoreAndNotify -> {
                store(delivery, storedId)
                _unread.value += 1
                _banner.value = route.banner
                _lastDelivery.value = delivery
                poster?.invoke(route.notice)
            }
        }
    }

    /** Cache the reply under the cron session's OWN history key (B1) — cold-open paint; the server transcript stays the truth. */
    private fun store(delivery: CronDelivery, storedId: String) {
        scope.launch {
            val row = ChatMessage(
                id = "cron-${delivery.id}",
                role = MessageRole.ASSISTANT,
                text = delivery.text,
                timestamp = delivery.atMs,
            )
            val existing = history.load(storedId)
            if (existing.any { it.id == row.id }) return@launch // replayed frame
            history.save(storedId, existing + row)
        }
    }

    /** The ViewModel reports every visible-session bind; the cron channel itself clears unread + banner. */
    fun onVisibleSessionChanged(storedId: String?) {
        visibleStoredId.value = storedId
        if (storedId != null && storedId == _cronStoredId.value) {
            _unread.value = 0
            _banner.value = null
        }
    }

    // ── E2: the stored-transcript watch ────────────────────────────

    /**
     * Why a watch at all (the PM finding this task closes): with no live owner
     * (`tools/bot_live_delivery.py` needs a registry lease + a live session id;
     * `session.create`/`resume` deliberately claim nothing — session_lifecycle.py:121),
     * cron's `_deliver_to_bot_chat` falls back to `hermes chat --create-if-missing`
     * (scheduler_delivery.py:925-931). That CLI process writes the delivered turn
     * AND the reply into the stored Bot Chat transcript; no event reaches any
     * dashboard session — E1's live path never fires. So while online, poll the
     * title registry's own counters and read fresh rows from the DB when they grow.
     */
    /**
     * N14: kick-driven — one poll per kick, NO periodic timer. Kicks arrive on
     * an Online transport (below), an app foreground transition
     * ([onAppForegrounded]), and every wake ([onWake] — the doorbell the
     * observer sends when Bot Chat grows, or the fallback tick). A failed
     * poll simply waits for the next kick; nothing is lost (the server
     * transcript is the buffer, and the observer re-pushes).
     */
    private suspend fun runWatchLoop(client: GatewayClient) = runWatchLoop { shouldPollWatch(client.status.value) }

    private suspend fun runWatchLoop(shouldPoll: () -> Boolean) {
        turnVouchedFor = false
        while (true) {
            if (shouldPoll()) {
                if (settleLook) {
                    settleLook = false
                } else {
                    // a wake, the foreground, a reconnect: its poll starts its own count of looks
                    settleRepolls = 0
                    settleJob?.cancel()
                }
                try {
                    watchPollOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("E2 cron watch poll failed: ${e.message ?: e::class.simpleName} — waiting for the next kick")
                }
            }
            watchKick.first()
        }
    }

    /** One poll: the exact-title lookup → plan → act. Driven by the loop, by test seam, and by kicks. */
    internal suspend fun watchPollOnce() {
        val gw = gateway() ?: return
        if (_cronStoredId.value == null) return // unbound (never bound, or fenced): the bind lane owns recovery
        val row = gw.titleWatchRow() ?: return recordRowAbsent() // E3: absence is a STATE, not silence
        val next = CronChannelPolicy.watchMarkOf(row)
        if (watchMark == null) {
            watchMark = _cronStoredId.value?.let { runCatching { history.cronWatchMark(it) }.getOrNull() }
        }
        when (val plan = CronChannelPolicy.watchPlan(watchMark, next)) {
            is CronChannelPolicy.WatchPlan.Baseline -> {
                // first poll after install: baseline SILENTLY — no notification for history that was already there
                watchMark = baselineMark(gw, next)
                persistWatchMark()
                log("E2 cron watch baseline set (tip=${next.tipId} count=${next.count} rowId=${watchMark?.rowId})")
            }
            CronChannelPolicy.WatchPlan.Quiet -> Unit
            is CronChannelPolicy.WatchPlan.Growth -> {
                ensureRuntimeHeldForTip(next.tipId)
                applyFreshRows(gw, next)
            }
            is CronChannelPolicy.WatchPlan.Emerged -> {
                // E3: the row appeared after a recorded absence — its deliveries are fresh for this app
                log("E2 cron watch row emerged after absence (tip=${next.tipId} count=${next.count})")
                ensureRuntimeHeldForTip(next.tipId)
                applyFreshRows(gw, next)
            }
            is CronChannelPolicy.WatchPlan.Rotate -> {
                // compression moved the tip: re-resume the new tip through B1's lane (adopt), then read
                log("E2 cron watch tip rotated ${watchMark?.tipId} -> ${next.tipId}; re-resuming")
                rebindToTip(next.tipId)
                applyFreshRows(gw, next)
            }
        }
    }

    /**
     * E3 — the title lookup found no row: record (and persist) ABSENCE so the row that
     * appears later is fresh for this app, even across an app restart. The row-id
     * anchor is kept — row ids are global, so a returning row still only offers rows
     * past everything already seen.
     */
    private suspend fun recordRowAbsent() {
        if (watchMark?.absent == true) return
        if (watchMark == null) {
            watchMark = _cronStoredId.value?.let { runCatching { history.cronWatchMark(it) }.getOrNull() }
        }
        watchMark = CronChannelPolicy.absentMark(watchMark)
        persistWatchMark()
        stopSettleRepolls()
        vouchForTurn(running = false, cronRuntimeId.value ?: "")
        log("E2 cron watch: no ${CRON_CHANNEL_TITLE} row — absence recorded; the row that appears is fresh")
    }

    /**
     * The baseline's row-id anchor: the transcript's max row id when a runtime session is held.
     *
     * E3 — errors are never swallowed (the PM finding: a reaped runtime's 4001 used to
     * store a mark with `rowId = null`, and the first delivery was absorbed as history):
     *  - a runtime the server no longer holds, or one this socket is not attached to
     *    (4001 `not_found` / `stale_generation`: [Refusal], BL-07): rebind through B1's lane
     *    and retry ONCE;
     *  - any other failure: THROW — the mark stays unset and the next poll baselines again.
     *
     * A baseline that lands MID-TURN holds the anchor BEFORE the trailing turn's user row
     * and marks it pending: the reply that lands after the baseline belongs to a turn this
     * app observed in flight (not history), so it settles and notifies instead of orphaning.
     */
    private suspend fun baselineMark(gw: CronGateway, next: CronWatchMark): CronWatchMark {
        val runtimeId = cronRuntimeId.value ?: return next
        val rows = try {
            gw.historyFor(runtimeId).messages
        } catch (e: com.karga.android.contract.RpcException) {
            if (!e.refusal().isARebind) throw e // never a null-anchor mark born from a swallowed error
            log("E2 cron watch baseline hit a reaped runtime ($runtimeId); rebinding and retrying once")
            rebindToTip(next.tipId)
            gw.historyFor(cronRuntimeId.value ?: throw e).messages
        }
        val pending = trailingPendingUserRow(rows)
        return next.copy(
            rowId = pending?.let { it - 1 } ?: maxRowId(rows),
            pendingUserRowId = pending,
        )
    }

    /** The trailing turn's user row when the read does NOT end with a real reply (turn still running). */
    private fun trailingPendingUserRow(rows: List<TranscriptMessage>): Long? {
        val last = rows.lastOrNull() ?: return null
        if (last.role == "assistant" && !last.text.isNullOrBlank()) return null
        return rows.lastOrNull { it.role == "user" }?.rowId
    }

    /**
     * E3 — reads the fresh rows past the anchor, APPENDS them in order under the cron
     * channel's history key without notifying, and notifies ONCE per delivered turn when
     * it settles (final reply text — never a blank preview, never an orphan reply row
     * without its `[Cronjob …]` row, never two notifications for one turn):
     *  - mid-turn polls append silently and HOLD the anchor before the pending turn's
     *    user row, so the completing reply re-pairs with its user row next poll;
     *  - the settle poll (assistant tail + display count quiet since the previous poll)
     *    notifies and advances the anchor past everything read;
     *  - earlier turns in the same read are complete by construction (a newer user row
     *    proves it) and notify immediately.
     * Rows the LIVE path already routed (same reply text) notify and append nothing —
     * one delivery, one ping.
     */
    private suspend fun applyFreshRows(gw: CronGateway, next: CronWatchMark) {
        val storedId = _cronStoredId.value ?: error("cron channel unbound")
        val runtimeId = cronRuntimeId.value ?: error("cron channel runtime not held")
        val markAtPollStart = watchMark // its count is what the PREVIOUS poll observed
        val read = try {
            gw.historyFor(runtimeId)
        } catch (e: com.karga.android.contract.RpcException) {
            if (!e.refusal().isARebind) throw e // the runtime is not the server's for this socket: re-resume the stored tip through B1's lane, retry once
            log("E2 cron watch hit a reaped runtime ($runtimeId); rebinding and retrying once")
            rebindToTip(storedId)
            gw.historyFor(cronRuntimeId.value ?: throw e)
        }
        val rows = CronChannelPolicy.freshWatchRows(markAtPollStart, read.messages)
        val viewing = visibleStoredId.value == storedId
        if (!viewing && rows.isNotEmpty()) appendWatchRows(storedId, rows) // viewing: the visible thread owns render + persist

        val settled = CronChannelPolicy.turnSettled(rows, markAtPollStart?.count ?: 0L, next.count)
        val deliveries = CronChannelPolicy.deliveriesFrom(rows)
        val notify = CronChannelPolicy.notifiableDeliveries(deliveries, settled)
            .filterNot { CronChannelPolicy.deliveryIdentity(it.replyText) in recentLiveIdentities }
        if (notify.isNotEmpty()) routeWatchBatch(notify, next)

        // advance the anchor past everything dealt with; hold it before a still-growing turn's user row
        val pending = if (settled || deliveries.isEmpty()) null else deliveries.last().userRowId
        watchMark = next.copy(
            rowId = pending?.let { it - 1 } ?: maxRowId(read.messages) ?: markAtPollStart?.rowId,
            pendingUserRowId = pending,
        )
        persistWatchMark()
        if (pending != null) {
            vouchForTurn(running = true, runtimeId)
            scheduleSettleRepoll()
            log(
                "E2 cron watch: turn still running (user row $pending) — rows appended, notification held; " +
                    "looked at again in ${CronChannelPolicy.SETTLE_REPOLL_MS / 1000} s"
            )
        } else {
            stopSettleRepolls()
            vouchForTurn(running = false, runtimeId)
        }
    }

    /** Tells the hold about the running turn once per change of state. */
    private fun vouchForTurn(running: Boolean, runtimeId: String) {
        if (running == turnVouchedFor) return
        turnVouchedFor = running
        onTurnState?.invoke(running, runtimeId)
    }

    /** One more look at a still-running turn, unless the watch has looked [CronChannelPolicy.SETTLE_REPOLL_MAX] times. */
    private fun scheduleSettleRepoll() {
        settleRepolls += 1
        if (settleRepolls > CronChannelPolicy.SETTLE_REPOLL_MAX) {
            vouchForTurn(running = false, cronRuntimeId.value ?: "")
            log("E2 cron watch: the turn still runs after ${CronChannelPolicy.SETTLE_REPOLL_MAX} looks — the next kick reads it")
            return
        }
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(CronChannelPolicy.SETTLE_REPOLL_MS)
            if (watchKick.tryEmit(Unit)) settleLook = true
        }
    }

    private fun stopSettleRepolls() {
        settleRepolls = 0
        settleJob?.cancel()
        settleJob = null
    }

    /** Appends the fresh transcript rows under the cron history key — dedup by row id, then by reply text (live path). */
    private suspend fun appendWatchRows(storedId: String, rows: List<TranscriptMessage>) {
        val existing = history.load(storedId)
        val existingIds = existing.mapTo(mutableSetOf()) { it.id }
        val existingTexts = existing.mapTo(mutableSetOf()) { CronChannelPolicy.normalizeForDedupe(it.text) }
        val additions = rows.mapNotNull { row ->
            val rowId = row.rowId ?: return@mapNotNull null
            val id = "cronrow-$rowId"
            when {
                id in existingIds -> null // re-poll
                row.role != "user" && CronChannelPolicy.normalizeForDedupe(row.text.orEmpty()) in existingTexts ->
                    null // the live path already stored this reply as cron-<seq>
                else -> ChatMessage(
                    id = id,
                    role = if (row.role == "user") MessageRole.USER else MessageRole.ASSISTANT,
                    text = row.text.orEmpty(),
                    timestamp = row.timestamp?.let { (it * 1000).toLong() } ?: now(),
                )
            }
        }
        if (additions.isNotEmpty()) history.save(storedId, existing + additions)
    }

    /** E1's routing matrix, once per batch. Viewing the channel: the visible thread owns render + persist. */
    private fun routeWatchBatch(deliveries: List<CronChannelPolicy.WatchedDelivery>, next: CronWatchMark) {
        val storedId = _cronStoredId.value ?: return
        val viewing = visibleStoredId.value == storedId
        val route = CronChannelPolicy.routeWatchBatch(viewing, appInForeground(), deliveries, storedId, next)
        val batchDelivery = deliveries.lastOrNull()?.let { newest ->
            CronDelivery(
                id = "row${newest.userRowId ?: newest.replyRowId ?: 0}",
                label = newest.label,
                preview = previewOf(newest.replyText),
                text = newest.replyText,
                atMs = now(),
            )
        }
        when (route) {
            CronChannelPolicy.WatchRouting.AppendOnly -> Unit
            is CronChannelPolicy.WatchRouting.Flag -> {
                _unread.value += route.unreadDelta
                _banner.value = route.banner.copy(atMs = now())
                batchDelivery?.let { _lastDelivery.value = it }
            }
            is CronChannelPolicy.WatchRouting.Post -> {
                _unread.value += route.unreadDelta
                _banner.value = route.banner.copy(atMs = now())
                batchDelivery?.let { _lastDelivery.value = it }
                poster?.invoke(route.notice)
            }
        }
    }

    /** Ensures the tip has a held runtime session for `session.history`; rebinds through B1's lane when not. */
    private suspend fun ensureRuntimeHeldForTip(tip: String) {
        if (_cronStoredId.value == tip && cronRuntimeId.value != null) return
        rebindToTip(tip)
    }

    /** Drop the held runtime binding and re-run the adopt-or-mint bind so it lands on [tip]. */
    private suspend fun rebindToTip(tip: String) {
        cronRuntimeId.value = null
        _cronStoredId.value = null // ensureBound's early-return must not hold the old tip
        ensureBound()
        if (_cronStoredId.value != tip || cronRuntimeId.value == null) {
            throw IllegalStateException("cron channel rebind to tip $tip failed")
        }
    }

    private suspend fun persistWatchMark() {
        val storedId = _cronStoredId.value ?: return
        watchMark?.let { runCatching { history.saveCronWatchMark(storedId, it) } }
    }

    /** E2: an app foreground transition re-checks immediately (the tracker hook calls this). */
    fun onAppForegrounded() {
        watchKick.tryEmit(Unit)
    }

    /** N14 (R4c §2.5): every wake re-checks the stored transcript — the watch's "on wake" kick. */
    fun onWake() {
        watchKick.tryEmit(Unit)
    }

    /**
     * PF3-2 — a quiet-eligible wake begins: hold the Online-transition kick
     * (the wake's digest owns the ONE `session.list` this wake will issue).
     * Paired with exactly one [endQuietWake]; the runtime's wake flow runs
     * that end in a finally, so a held kick can never be dropped.
     */
    fun beginQuietWake() {
        quietWakeHolding = true
    }

    /**
     * PF3-2 — the quiet wake ends. [sharedRow] is the Bot Chat row from the
     * wake's own `session.list` (null = no listing / no row). The watch
     * STANDS DOWN on it (no title lookup this wake) when the row is
     * provably unchanged against the previous shared reading and its own
     * state is clean; otherwise the held kick is released into a full poll —
     * growth, absence, an unbaselined/pending/absent watch, a null row all
     * pay today's path. Returns whether the watch stood down.
     */
    fun endQuietWake(sharedRow: CronWatchRow?): Boolean {
        quietWakeHolding = false
        val stoodDown = sharedRow != null &&
            CronChannelPolicy.sharedRowStandDown(lastSharedCronCount, sharedRow, watchMark)
        lastSharedCronCount = sharedRow?.messageCount // recorded either way: same-type readings only
        if (stoodDown) {
            log("PF3-2 quiet tick: cron watch stood down on the shared session.list (count=${sharedRow?.messageCount})")
        } else {
            watchKick.tryEmit(Unit)
        }
        return stoodDown
    }

    /** The ViewModel reports a refused RPC on the cron session (the single-owner fence) — visible, never silent. */
    fun onCronRpcRejected(detail: String) {
        if (visibleStoredId.value != _cronStoredId.value) return
        _fence.value = detail
    }

    /** Open the cron channel (notification tap, banner tap, drawer pin) — the ViewModel consumes [openRequests]. */
    fun requestOpen() {
        _cronStoredId.value?.let { _openRequests.tryEmit(it) }
    }

    /**
     * N14.2: a wake-message notification tap opens THAT chat — the same
     * [openRequests] lane as a cron tap; the ViewModel opens any stored id it
     * receives (drawer-pick semantics, no new rail).
     */
    fun requestOpen(storedId: String) {
        _openRequests.tryEmit(storedId)
    }

    private companion object {
        const val MAX_BIND_ATTEMPTS = 5
        const val BIND_RETRY_BASE_MS = 2_000L
    }
    // ── JVM-test seams (drive the real paths without a transport) ───────

    /** The bind coroutine's body, once — the wire path is covered in CronChannelWireTest. */
    internal suspend fun bindOnceForTest() = ensureBound()

    /** One completed delivery (reply text + event seq) — the single delivery entry point. */
    internal fun onDeliveryText(text: String, seq: Long?) {
        val storedId = _cronStoredId.value ?: return
        if (text.isBlank()) return
        rememberLiveDelivery(text) // E2: the watch must not re-notify this reply
        onDelivery(
            CronDelivery(
                id = seq?.toString() ?: "t${now()}",
                label = _lastDelivery.value?.label?.takeIf { it != "seed" }, // the wire carries no job name (R-b)
                preview = previewOf(text),
                text = text,
                atMs = now(),
            ),
            storedId,
        )
    }

    internal fun maxBindAttemptsForTest(): Int = MAX_BIND_ATTEMPTS

    /** E2 — one watch poll, outside the loop (tests drive the full path). */
    internal suspend fun watchPollOnceForTest() = watchPollOnce()

    /** N14 — the watch's kick channel: Online, foreground, and every wake (doorbell / fallback tick). */
    internal fun watchKickForTest() = watchKick

    /** E2: the looks a still-running turn has had since its last settle. */
    internal fun settleRepollsForTest() = settleRepolls

    /** The watch loop as production starts it, over the test's gateway (one poll per kick, the settle looks). */
    internal fun startWatchForTest() {
        watchJob = scope.launch { runWatchLoop { true } }
    }

    /** E2 — the current watch mark (tests assert baseline/advance). */
    internal fun watchMarkForTest(): CronWatchMark? = watchMark

    /** E2 — the live-path dedupe window (bounded; the store covers restarts). */
    private fun rememberLiveDelivery(replyText: String) {
        recentLiveIdentities.addLast(CronChannelPolicy.deliveryIdentity(replyText))
        while (recentLiveIdentities.size > LIVE_DEDUPE_WINDOW) recentLiveIdentities.removeFirst()
    }
}

/** E2 — the watch polls only while the transport is Online; every other status pauses it. */
internal fun shouldPollWatch(status: TransportStatus): Boolean = status is TransportStatus.Online

/** What the watch's read rebinds on (BL-07): a runtime the server no longer holds, or one this socket is not attached to. */
private val Refusal.isARebind: Boolean get() = this == Refusal.Gone || this == Refusal.AttachFirst

private fun maxRowId(rows: List<TranscriptMessage>): Long? =
    rows.maxOfOrNull { it.rowId ?: Long.MIN_VALUE }?.takeIf { it != Long.MIN_VALUE }

private const val LIVE_DEDUPE_WINDOW = 16

/** One line, whitespace-folded, preview-trimmed (NotificationPolicy's shape, without the notify dependency). */
internal fun previewOf(text: String): String {
    val single = text.replace(Regex("\\s+"), " ").trim()
    return if (single.length <= PREVIEW_MAX) single else single.take(PREVIEW_MAX - 1) + "…"
}

private const val PREVIEW_MAX = 60
