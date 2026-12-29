package com.karga.android.net

import com.karga.android.contract.Gateway
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayJson
import com.karga.android.contract.GatewayWire
import com.karga.android.contract.RpcException
import com.karga.android.contract.lenient
import com.karga.android.contract.resultAs
import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.ApprovalResult
import com.karga.android.contract.generated.FileAttachResult
import com.karga.android.domain.FileAttachPolicy
import com.karga.android.contract.generated.ClarifyResult
import com.karga.android.contract.generated.ClientCapabilitiesResult
import com.karga.android.contract.generated.ConfigGetParams
import com.karga.android.contract.generated.ConfigGetResult
import com.karga.android.contract.generated.GatewayEventParams
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.contract.generated.GatewayReadyPayload
import com.karga.android.contract.generated.OpenRequestEntry
import com.karga.android.contract.generated.PingResult
import com.karga.android.contract.generated.PromptSubmitResult
import com.karga.android.contract.generated.RequestCancelPayload
import com.karga.android.contract.generated.RpcEvent
import com.karga.android.contract.generated.RpcRequest
import com.karga.android.contract.generated.SessionCreateParams
import com.karga.android.contract.generated.SessionCreateResult
import com.karga.android.contract.generated.SessionEventsSinceResult
import com.karga.android.contract.generated.SessionInterruptResult
import com.karga.android.contract.generated.SessionListParams
import com.karga.android.contract.generated.SessionListResult
import com.karga.android.contract.generated.SessionMostRecentResult
import com.karga.android.contract.generated.SessionResumeParams
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.contract.generated.ServerRequestMethods
import com.karga.android.contract.generated.ValueResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/** Connection lifecycle surfaced to the app (drives the status chip). */
sealed interface TransportStatus {
    data object Idle : TransportStatus
    data object Connecting : TransportStatus
    data class Online(val epoch: String) : TransportStatus
    data class WaitingToRetry(val attempt: Int, val delayMs: Long, val detail: String) : TransportStatus

    /** Non-retryable (pairing/dashboard auth/device key) — the UI surfaces it. */
    data class Halted(val detail: String) : TransportStatus
    data object Stopped : TransportStatus
}

/** Emitted on [GatewayClient.resync] after every `gateway.ready`. */
sealed interface ResyncSignal {
    /** First-ever connect (no stored epoch) — nothing to replay. */
    data object Fresh : ResyncSignal

    /** Backend restarted (epoch changed): watermarks reset; the session layer re-syncs from scratch. */
    data class Full(val newEpoch: String, val oldEpoch: String?) : ResyncSignal

    /** Missed frames restored for one session via `session.events.since`. One per watermarked session, in no order. */
    data class Replayed(val sessionId: String, val count: Int, val truncated: Boolean) : ResyncSignal

    /**
     * BL-10 r2: the replays of a connection are over, and these are the verdicts of the sessions that were answered on
     * that connection, by session id (none when there was no watermark, or none answered). Once per `gateway.ready` on
     * a connection that replays or has nothing to replay, before the connection settles as online; not after [Full],
     * which is the whole word on a restarted backend. A session's own [Replayed] says nothing about any other session: a
     * chat that took the first to come for its own read another chat's `truncated` as its own, or its own as another's.
     */
    data class Settled(val verdicts: Map<String, ReplayVerdict>) : ResyncSignal
}

/** The call wasn't sent — socket down and queueing not requested. */
class NotConnectedException(what: String) : IllegalStateException("not connected: $what")

/** Outbound offline queue full ([ConnectionConfig.outboxCapacity]). */
class OutboxOverflowException(capacity: Int) : IllegalStateException("offline outbox full ($capacity)")

/**
 * A request the server did not answer within [ConnectionConfig.rpcTimeoutMs]. An ordinary failure, deliberately not a
 * `CancellationException`: `withTimeout`'s own exception is one, and every caller rethrows those as cancellation, so a
 * session.resume Hermes was slow to answer ended the chat's load in silence and left its skeleton up for good
 * (S9, 2026-11-27).
 */
class RpcTimeoutException(timeoutMs: Long) : IllegalStateException("no answer within $timeoutMs ms")

/** The connection dropped while a call was in flight. */
class ConnectionLostException(detail: String) : IllegalStateException("connection lost: $detail")

/** The client was stopped while a call was in flight or parked. */
class ClientStoppedException : IllegalStateException("gateway client stopped")

/** The open requests of a resume's answer alone (BL-06), read where the answer arrives while its rows are decoded elsewhere. */
@Serializable
private class OpenRequestsOnly(@SerialName("open_requests") val openRequests: List<OpenRequestEntry>? = null)

/** The method a request was asked by, as `request.cancel` names it. */
private fun AgentPrompt.Active.methodWord(): String = when (this) {
    is AgentPrompt.Approval -> ServerRequestMethods.APPROVAL
    is AgentPrompt.Clarify -> ServerRequestMethods.CLARIFY
    is AgentPrompt.Secret -> ServerRequestMethods.SECRET
    is AgentPrompt.Sudo -> ServerRequestMethods.SUDO
    is AgentPrompt.VaultCode -> ServerRequestMethods.VAULT_CODE
    is AgentPrompt.VaultUnlock -> ServerRequestMethods.VAULT_UNLOCK_PROMPT
    is AgentPrompt.VaultSaveLogin -> ServerRequestMethods.VAULT_SAVE_LOGIN
    is AgentPrompt.Generic -> method
}

/**
 * The A3 transport orchestrator: everything between a raw [GatewayTransport]
 * and the app.
 *
 * - **Correlation** — client calls get numeric ids; response frames complete
 *   parked [kotlinx.coroutines.CompletableDeferred]s. Typed helpers per v1
 *   method below; [request] is the generic escape hatch.
 * - **Events** — one [SharedFlow] (session-partitionable via [eventsFor]);
 *   per-session `seq` watermarks persist through [WatermarkStore] at
 *   [WatermarkPolicy]'s write-through rate.
 * - **Server requests** — decoded to [AgentPrompt], answered with plain
 *   JSON-RPC response frames (`respond*`); `request.cancel` withdrawals
 *   arrive as [AgentPrompt.Cancelled] and clear [openPrompts].
 * - **Resilience** — jittered capped exponential backoff ([BackoffPolicy]),
 *   close-code classification ([CloseCodes], sidecar B4 contract),
 *   `session.events.since` replay on same-epoch reconnect, full re-sync
 *   signal on epoch change, offline outbox flushed FIFO on reconnect.
 *   N8: the loop parks while no usable network exists ([NetworkMonitor])
 *   and the backoff ladder resets after a healthy session.
 * - **Heartbeat** — app-level `gateway.ping`, 15 s foreground / 60 s
 *   background (PROTOCOL.md; N8: it feeds the dashboard's scale-to-zero
 *   marker; WS-layer pings are hop-local and never cross the sidecar).
 *   ≥ [ConnectionConfig.maxMissedPings] unanswered pings force a reconnect.
 *
 * Protocol: docs/PROTOCOL.md. JVM-testable: no Android imports; transport,
 * watermarks, backoff, time, network, foreground and scope are all injected.
 */
class GatewayClient(
    private val transport: GatewayTransport,
    private val watermarks: WatermarkStore = InMemoryWatermarks(),
    private val config: ConnectionConfig = ConnectionConfig(),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val backoff: BackoffPolicy = BackoffPolicy(),
    private val now: () -> Long = System::currentTimeMillis,
    /** N8 P3: network awareness; null (registration refused) = today's always-try behaviour. */
    private val network: NetworkMonitor? = null,
    /** N8 P1: foreground state — heartbeat cadence + backoff cap. */
    private val isForeground: () -> Boolean = { true },
    /** N8: registration hook for the bg→fg signal (the runtime wires [com.karga.android.notify.ForegroundTracker]). */
    private val onForegroundGained: ((() -> Unit) -> Unit)? = null,
    /** FX1-8 (AUD1 instrumentation): connect-phase marks (connect/ready/online)
     *  feed [ConnectTiming] — one `VxConnect` logcat line per connect. */
    private val onPhase: (String) -> Unit = {},
    /** Link stability: where the outbound guard's burst lines go (the device log by default; a test's sink otherwise). */
    private val onLinkWarning: (String) -> Unit = LinkLog::warn,
    /** Bots (karga-dev #15): names each frame's bot and learns which bot each session is; null names none. */
    private val routing: BotRouting? = null,
    /**
     * BL-06: where the helpers read an answer that can be large (a resume's rows, a listing, a replay): never on the
     * caller's thread, which is the chat's when the port asks. The caller gets the answer back on its own thread.
     * Empty by default, so a test keeps its own scheduler.
     */
    private val compute: CoroutineContext = EmptyCoroutineContext,
) : ConnectionOwner.Link {

    private val ownJobs = SupervisorJob(scope.coroutineContext[Job])
    private val ownScope = CoroutineScope(scope.coroutineContext + ownJobs)

    init {
        // N8: the single bg→fg signal — one immediate reconnect attempt and
        // one immediate ping. No second lifecycle observer: the runtime hands
        // over the existing ForegroundTracker's hook.
        onForegroundGained?.invoke { foregroundKick.value += 1 }
    }

    /**
     * N8: foreground-return signal — interrupts pauses, backoff waits and
     * the heartbeat interval. N16 P1: a state BUMP, not a replay-0 event:
     * a kick that lands while nobody is watching (attempt in flight,
     * between waits) survives until the next wait instead of being dropped.
     */
    private val foregroundKick = MutableStateFlow(0)

    // ── public state surfaces ───────────────────────────────────────────

    private val _status = MutableStateFlow<TransportStatus>(TransportStatus.Idle)
    override val status: StateFlow<TransportStatus> = _status.asStateFlow()

    /** Every routed event except `gateway.ready` / `request.cancel` (consumed internally). */
    private val _events = MutableSharedFlow<GatewayFrame.Event>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<GatewayFrame.Event> = _events.asSharedFlow()

    /** One session's events (PROTOCOL.md Gotchas: filter client-side by session_id). */
    fun eventsFor(sessionId: String) = events.filter { it.frame.params.sessionId == sessionId }

    private val _prompts = MutableSharedFlow<AgentPrompt>(extraBufferCapacity = PROMPT_BUFFER)
    val prompts: SharedFlow<AgentPrompt> = _prompts.asSharedFlow()

    private val _resync = MutableSharedFlow<ResyncSignal>(extraBufferCapacity = RESYNC_BUFFER)
    val resync: SharedFlow<ResyncSignal> = _resync.asSharedFlow()

    /** Frames that failed protocol decode (QA signal; normally zero). */
    val malformedFrames = AtomicLong(0)

    /**
     * PF2-4 (docs/research/PF2-app-performance.md): event-bus emissions that
     * had no collector and therefore can never be delivered (replay = 0, so a
     * value emitted while nobody subscribes is gone the moment the buffer
     * moves on) — QA signal, normally zero, counted like [malformedFrames].
     *
     * Scope note: TRUE per-subscriber DROP_OLDEST displacement (a slow
     * collector >1024 frames behind while the buffer keeps moving) is not
     * observable through kotlinx.coroutines' public API — `tryEmit` always
     * succeeds under DROP_OLDEST and per-subscriber lag is not exposed. This
     * counter covers the provable half: the zero-subscriber instant during
     * e.g. a replay burst racing the session layer's subscribe. The check
     * and the emit are not atomic, so a subscribe racing an emission can
     * over-count by one — acceptable for a QA signal, never under-counts
     * delivery that actually happened *without* a collector present at the
     * decision point.
     */
    val droppedEvents = AtomicLong(0)

    /** The single emission path for the live event bus (PF2-4 counting). */
    private fun emitEvent(frame: GatewayFrame.Event) {
        if (_events.subscriptionCount.value == 0) droppedEvents.incrementAndGet()
        _events.tryEmit(frame)
    }

    /**
     * Link stability (BRIEF "Link stability", 2026-12-02): what the outbound guard ([OutboundRateGuard]) held
     * back, per connection, summed over every connection of this client: QA counters like [malformedFrames].
     * [outboundBursts] counts the seconds over the limit, [outboundPeakPerSecond] the most frames any one second
     * presented. The sidecar counts the same frames by connection id (`proxy.rs`, `/health` `connections`).
     */
    val outboundWaited = AtomicLong(0)
    val outboundRefused = AtomicLong(0)
    val outboundBursts = AtomicLong(0)
    val outboundPeakPerSecond = AtomicLong(0)

    /** The current connection's guard: a fresh one per attempt ([beginAttempt]), on the client's own clock. */
    @Volatile
    internal var outbound: OutboundRateGuard = newOutboundGuard()
        private set

    private fun newOutboundGuard() = OutboundRateGuard(now = now, warn = onLinkWarning)

    /** The guard is per connection: its totals join the client's before the next connection gets a fresh one. */
    private fun foldOutbound() {
        val guard = outbound
        outboundWaited.addAndGet(guard.waited.toLong())
        outboundRefused.addAndGet(guard.refused.toLong())
        outboundBursts.addAndGet(guard.bursts.toLong())
        outboundPeakPerSecond.updateAndGet { maxOf(it, guard.peakPerSecond.toLong()) }
    }

    /**
     * X1-A: what the last reconnect replay reported per session, kept for the
     * session layer's seed decision ([CacheFirstSeed]) — the ring's own verdict on
     * whether it could cover the gap. Cleared per attempt in [beginAttempt].
     */
    private val replayVerdicts = ConcurrentHashMap<String, ReplayVerdict>()

    /** X1-A: the last replay verdict for [sessionId] this attempt; null = no replay ran for it. */
    fun replayVerdict(sessionId: String): ReplayVerdict? = replayVerdicts[sessionId]

    /**
     * X1-A: the highest event seq stamped for [sessionId] in this attempt (null =
     * nothing seen). Stamped on receipt, so it runs AHEAD of what the session layer
     * has applied — a mismatch is the conservative answer, never a lost row.
     */
    fun seqFor(sessionId: String): Long? = seqCache[sessionId]

    /** X1-A: the seq a reconnect replay will start from for [sessionId]. */
    suspend fun storedSeqFor(sessionId: String): Long? = watermarks.snapshot().seqs[sessionId]

    /**
     * BL-24: [sessionId]'s chat was deleted on the server: a reconnect asks nothing about it. Its watermark is forgotten,
     * and an event of it that arrives later stamps none again, so the replay of a chat that is gone is never asked for.
     */
    suspend fun forgetReplay(sessionId: String) {
        forgottenReplays += sessionId
        seqCache -= sessionId
        watermarks.removeSeq(sessionId)
    }

    /** BL-24: the sessions [forgetReplay] forgot, by runtime id: their events watermark nothing. */
    private val forgottenReplays = ConcurrentHashMap.newKeySet<String>()

    /**
     * X1-A + X1-B: wait for the reconnect catch-up (the per-session replay) to
     * settle, without sending anything and without waiting for the rest of phase 2.
     * The seed decision needs the replay verdict — that verdict is its proof — and
     * this is the earliest moment the verdict exists (HQ10-04: the old wait was for
     * capabilities + the serial replay + the outbox flush).
     */
    suspend fun awaitCatchUp() {
        if (!gateOpen) catchUpSignal?.await()
    }

    /** Currently open, unanswered server requests (restored on replay). */
    fun openPrompts(): List<AgentPrompt.Active> = openPromptMap.values.toList()

    /** The request [id] is over, by an answer that says so (an expired wait): it is not open any more. */
    fun settled(id: String) {
        openPromptMap.remove(id)
    }

    /**
     * BL-04: where a session's event ring ends, and what its rows say of the turn that runs, as the newest answer about the
     * session says it: the epoch its `seq` counts in, the newest `seq`, and whether the last row is a commentary beside
     * a tool call still open ([ReplayStamp.calling]).
     */
    data class ReplayStamp(val epoch: String?, val lastSequence: Long?, val calling: Boolean?)

    private val replayStamps = ConcurrentHashMap<String, ReplayStamp>()

    /**
     * BL-04: the [ReplayStamp] of the newest resume's answer about [sessionId], learned as [sessionFence] is. A chat
     * opened while a turn runs asks for the turn's events from well behind that end, under that epoch, and reads its
     * rows by what their last row says of the turn.
     */
    fun replayStamp(sessionId: String): ReplayStamp? = replayStamps[sessionId]

    private fun learnStamp(result: JsonObject?) {
        result ?: return
        val sid = result["session_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return
        val epoch = result["replay_epoch"]?.jsonPrimitive?.contentOrNull
        val last = result["last_sequence"]?.jsonPrimitive?.longOrNull
        // of the last row alone, and only of an answer that carries rows: one without them says nothing of the turn
        val calling = (result["messages"] as? JsonArray)?.lastOrNull()?.let(::callsTool)
        if (epoch == null && last == null && calling == null) return
        val before = replayStamps[sid]
        replayStamps[sid] = ReplayStamp(epoch, last, calling ?: before?.calling)
    }

    /**
     * BL-04: whether a transcript row is an assistant's commentary beside a tool call (Hermes 1.0 while the tool runs:
     * `finish_reason: "tool_calls"`, or `tool_calls` named; the tool's row is filed only when the call ends). The
     * generated row keeps neither key, so it is read here, from the raw answer. Null of a row that names neither, and
     * of anything that is not a row.
     */
    private fun callsTool(row: JsonElement?): Boolean? {
        val obj = row as? JsonObject ?: return null
        val reason = obj["finish_reason"]?.jsonPrimitive?.contentOrNull
        val calls = obj["tool_calls"] as? JsonArray
        if (reason == null && calls == null) return null
        return reason == "tool_calls" || !calls.isNullOrEmpty()
    }

    // ── internals ───────────────────────────────────────────────────────

    private class PendingCall(val deferred: CompletableDeferred<GatewayFrame.Response>) {
        @Volatile var parked: Boolean = false
    }

    private val pending = ConcurrentHashMap<Long, PendingCall>()
    private val outbox = Outbox(config.outboxCapacity)
    private val openPromptMap = ConcurrentHashMap<String, AgentPrompt.Active>()
    private val nextId = AtomicLong(0)
    private val seqCache = ConcurrentHashMap<String, Long>()
    private val lastPersistAt = ConcurrentHashMap<String, Long>()

    /** Canonical session authority fences (`revision`, `execution_generation`) learned from replies and events. */
    data class SessionFence(val revision: Long, val executionGeneration: Long)

    @Volatile private var _isSessionAuthority: Boolean = false

    /** True when the current connection's `gateway.ready` advertised Hermes 1.0.0's `session_authority`. */
    val isSessionAuthority: Boolean get() = _isSessionAuthority

    /** BL-12: the socket attempt that already said it names its attachments ([describeOnce]), so that it says it once per socket. */
    @Volatile private var described: CompletableDeferred<GatewayReadyPayload>? = null

    private val sessionFences = ConcurrentHashMap<String, SessionFence>()

    fun sessionFence(sessionId: String): SessionFence? = sessionFences[sessionId]

    fun updateSessionFence(
        sessionId: String,
        revision: Long,
        executionGeneration: Long,
        authoritative: Boolean = false,
    ) {
        if (sessionId.isBlank() || revision < 0L || executionGeneration < 0L) return
        if (authoritative) {
            sessionFences[sessionId] = SessionFence(revision, executionGeneration)
            return
        }
        sessionFences.compute(sessionId) { _, existing ->
            if (existing == null) {
                SessionFence(revision, executionGeneration)
            } else {
                SessionFence(
                    revision = maxOf(existing.revision, revision),
                    executionGeneration = maxOf(existing.executionGeneration, executionGeneration),
                )
            }
        }
    }

    private fun learnFence(obj: JsonObject?, fallbackSessionId: String? = null, authoritative: Boolean = false) {
        obj ?: return
        val sid = obj["session_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: fallbackSessionId?.takeIf { it.isNotBlank() }
            ?: return
        val rev = obj["revision"]?.jsonPrimitive?.longOrNull
        val gen = obj["execution_generation"]?.jsonPrimitive?.longOrNull
        if (rev != null && gen != null) {
            updateSessionFence(sid, rev, gen, authoritative = authoritative)
        } else if (rev != null || gen != null) {
            val prev = sessionFences[sid] ?: return
            updateSessionFence(
                sid,
                revision = rev ?: prev.revision,
                executionGeneration = gen ?: prev.executionGeneration,
                authoritative = authoritative,
            )
        }
    }

    private sealed interface EndCause {
        data class Closed(val code: Int?, val reason: String?) : EndCause
        data class Failed(val cause: Throwable) : EndCause

        fun describe(): String = when (this) {
            is Closed -> "closed ${code ?: '?'}${reason?.let { " " + it } ?: ""}"
            is Failed -> cause.message ?: cause::class.simpleName ?: "failure"
        }
    }

    /** Per-connect-attempt rendezvous, swapped by [beginAttempt] before transport.connect(). */
    @Volatile private var connectedSignal: CompletableDeferred<Unit>? = null
    @Volatile private var readySignal: CompletableDeferred<GatewayReadyPayload>? = null
    @Volatile private var endSignal: CompletableDeferred<EndCause>? = null
    @Volatile private var socketUp: Boolean = false

    /**
     * FX1-2 (AUD1 F1): the settle gate. Online is declared on `gateway.ready`
     * — the transport truth — but consumers keep strict phase-2 ordering
     * (capabilities → replay → outbox flush): event/prompt frames that
     * arrive before phase 2 settles are buffered in [gateBuffer], and
     * public [rpc] calls queue behind [settleSignal] so a fresh bind can
     * never interleave with replay. Opened (drained) when phase 2 settles,
     * and on every path that ends an attempt so no waiter is stranded.
     */
    @Volatile private var settleSignal: CompletableDeferred<Unit>? = null

    /**
     * X1-B: settled when the reconnect replay is done — the moment a resume can be
     * decided, which is strictly earlier than the settle gate (capabilities and the
     * outbox may still be in flight). Completed on every path that ends an attempt
     * so no waiter is stranded.
     */
    @Volatile private var catchUpSignal: CompletableDeferred<Unit>? = null
    @Volatile private var gateOpen: Boolean = false
    private val gateBuffer = ConcurrentLinkedQueue<String>()

    private var pumpJob: Job? = null
    private var loopJob: Job? = null
    private var heartbeatJob: Job? = null

    // ── lifecycle ───────────────────────────────────────────────────────

    /** Starts pump + connection loop (idempotent). */
    override fun start() {
        if (loopJob?.isActive == true) return
        _status.value = TransportStatus.Connecting
        pumpJob = ownScope.launch { transport.events.collect(::onTransportEvent) }
        loopJob = ownScope.launch { connectionLoop() }
    }

    /**
     * Stops everything (terminal for this instance). In-flight and parked
     * calls fail with [ClientStoppedException].
     */
    override fun stop() {
        foldOutbound()
        transport.disconnect()
        openGate()
        ownJobs.cancel()
        heartbeatJob = null
        pumpJob = null
        loopJob = null
        pending.values.forEach { it.deferred.completeExceptionally(ClientStoppedException()) }
        pending.clear()
        _status.value = TransportStatus.Stopped
    }

    // ── connection loop ─────────────────────────────────────────────────

    private suspend fun connectionLoop() {
        var attempt = 0
        var authRejects = 0
        while (ownScope.isActive) {
            attempt = awaitUsableNetwork(attempt) // N8 P3
            _status.value = TransportStatus.Connecting
            onPhase("connect") // FX1-8: attempt start — the timing baseline
            val ready = CompletableDeferred<GatewayReadyPayload>()
            val connected = CompletableDeferred<Unit>()
            val end = CompletableDeferred<EndCause>()
            beginAttempt(ready, connected, end)

            transport.connect()

            // Phase 1: socket up + `gateway.ready`, bounded by readyTimeout.
            val readyPayload = when (val outcome = awaitConnectOutcome(ready, end)) {
                is ConnectOutcome.Ended -> {
                    openGate()
                    var verdict = verdictOf(outcome.cause)
                    // A just-paired key can be refused for a moment (sidecar
                    // allowlist lag, 47 ms after /pair in the field) — the
                    // very first 401s are retried before we call it a hard halt.
                    if (verdict.action == CloseCodes.Action.HALT && CloseCodes.isAuthReject(outcome.cause.failureOrNull(), httpCodeOf0(outcome.cause)) &&
                        ++authRejects <= MAX_AUTH_RETRIES
                    ) {
                        verdict = CloseCodes.Verdict(CloseCodes.Action.RETRY_BACKOFF, "${verdict.detail} — retrying ($authRejects/$MAX_AUTH_RETRIES)")
                    }
                    if (verdict.action == CloseCodes.Action.HALT) {
                        _status.value = TransportStatus.Halted(verdict.detail)
                        return
                    }
                    attempt = retryAfter(++attempt, verdict)
                    continue
                }
                ConnectOutcome.TimedOut -> {
                    openGate()
                    transport.disconnect()
                    attempt = retryAfter(++attempt, timeoutVerdict())
                    continue
                }
                is ConnectOutcome.Ready -> outcome.payload
            }

            authRejects = 0
            // Phase 2 + 3: capabilities → resync → flush → Online → run until end.
            val onlineStart = now() // N8 P5: how long this session stays Online
            val verdict = runOnlineAttempt(readyPayload, end)
            when {
                verdict == null || verdict.action == CloseCodes.Action.HALT -> {
                    _status.value = TransportStatus.Halted(verdict?.detail ?: "halted")
                    return
                }
                verdict.action == CloseCodes.Action.RETRY_NOW -> attempt = 0
                else -> {
                    // N8 P5: a session that stayed Online ≥ 60 s proved the
                    // path works — its failure starts the ladder over instead
                    // of climbing it (a flapping drop still counts).
                    if (now() - onlineStart >= HEALTHY_SESSION_MS) attempt = 0
                    attempt = retryAfter(++attempt, verdict)
                }
            }
        }
    }

    /**
     * One online attempt. Returns the disconnect verdict (null = halted).
     * FX1-2: Online + heartbeat start on `gateway.ready`; phase 2
     * (capabilities → resync/replay → flush) then settles the gate —
     * events/prompts drain and queued public RPCs proceed in strict order.
     */
    private suspend fun runOnlineAttempt(
        readyPayload: GatewayReadyPayload,
        end: CompletableDeferred<EndCause>,
    ): CloseCodes.Verdict? {
        _status.value = TransportStatus.Online(readyPayload.replayEpoch)
        onPhase("ready") // FX1-8: gateway.ready received (Online + heartbeat start)
        startHeartbeat()
        try {
            // X1-B (HQ10-04): capabilities and the reconnect catch-up are independent
            // trips — capabilities answers nothing the replay needs — so both go on
            // the wire together. The gate still opens for their conjunction, so the
            // FX1-2 ordering (replay frames before live ones) is untouched.
            coroutineScope {
                val capabilities = async {
                    val capsId = nextRpcId()
                    performRpc(capsId, Gateway.capabilities(capsId))
                }
                val catchUp = async { runCatchUp(readyPayload) }
                catchUp.await()
                settleCatchUp() // X1-B: a resume may be decided now; the gate still waits for both
                capabilities.await()
            }
            flushOutbox()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stopHeartbeat()
            openGate() // never leave queued rpc waiters stranded on a dead attempt
            transport.disconnect() // clean slate for the next attempt
            return CloseCodes.Verdict(CloseCodes.Action.RETRY_BACKOFF, e.message ?: "setup failed")
        }

        openGate()
        onPhase("online") // FX1-8: capabilities + resync/replay + outbox settled

        val cause = end.await()
        stopHeartbeat()
        failUnparked { ConnectionLostException(cause.describe()) }
        return verdictOf(cause)
    }

    /** X1-B: the catch-up leg of phase 2 — what the app must know before it can ask for a session. */
    private suspend fun runCatchUp(readyPayload: GatewayReadyPayload) {
        val storedEpoch = watermarks.snapshot().epoch
        // BL-10 r2: the verdicts are this connection's own, never one kept from before ([replayVerdicts] stays readable
        // for the session layer); null: a restarted backend, which Full says whole
        val verdicts: Map<String, ReplayVerdict>? = when (ResyncPolicy.decide(storedEpoch, readyPayload.replayEpoch)) {
            ResyncPolicy.Plan.FRESH -> {
                watermarks.setEpoch(readyPayload.replayEpoch)
                _resync.emit(ResyncSignal.Fresh)
                emptyMap()
            }
            ResyncPolicy.Plan.REPLAY -> replayWatermarkedSessions()
            ResyncPolicy.Plan.FULL -> {
                watermarks.clear(readyPayload.replayEpoch)
                _resync.emit(ResyncSignal.Full(readyPayload.replayEpoch, storedEpoch))
                null
            }
        }
        // the replays of this connection are over (there were none to run on a first connect)
        if (verdicts != null) _resync.emit(ResyncSignal.Settled(verdicts))
    }

    /** X1-B: release the waiters whose only dependency was the replay verdict. */
    private fun settleCatchUp() {
        catchUpSignal?.complete(Unit)
    }

    private fun beginAttempt(
        ready: CompletableDeferred<GatewayReadyPayload>,
        connected: CompletableDeferred<Unit>,
        end: CompletableDeferred<EndCause>,
    ) {
        readySignal = ready
        connectedSignal = connected
        endSignal = end
        socketUp = false
        settleSignal = CompletableDeferred()
        catchUpSignal = CompletableDeferred()
        gateOpen = false
        gateBuffer.clear()
        replayVerdicts.clear()
        foldOutbound() // the last connection's guard is summed before this one gets its own
        outbound = newOutboundGuard()
    }

    /** FX1-2: settle the current attempt and drain gated frames in order. */
    private fun openGate() {
        gateOpen = true
        settleSignal?.complete(Unit)
        catchUpSignal?.complete(Unit) // a dead attempt releases catch-up waiters too
        while (true) {
            val text = gateBuffer.poll() ?: break
            onFrame(text)
        }
    }

    private sealed interface ConnectOutcome {
        data class Ready(val payload: GatewayReadyPayload) : ConnectOutcome
        data class Ended(val cause: EndCause) : ConnectOutcome
        data object TimedOut : ConnectOutcome
    }

    private suspend fun awaitConnectOutcome(
        ready: CompletableDeferred<GatewayReadyPayload>,
        end: CompletableDeferred<EndCause>,
    ): ConnectOutcome = withTimeoutOrNull(config.readyTimeoutMs) {
        select {
            ready.onAwait { ConnectOutcome.Ready(it) }
            end.onAwait { ConnectOutcome.Ended(it) }
        }
    } ?: ConnectOutcome.TimedOut

    /** Applies the verdict's delay; returns the (unchanged) attempt number. */
    private suspend fun retryAfter(attempt: Int, verdict: CloseCodes.Verdict): Int {
        val delayMs = when (verdict.action) {
            CloseCodes.Action.RETRY_NOW -> 0L
            // N8 P3: the background ceiling is higher — a reachable but
            // failing sidecar must not cost 120 wakeups/hour overnight.
            else -> backoff.next(attempt, backoffCapMs())
        }
        // N16 P2 (R4e C1): when the monitor knows the route is gone, the
        // wait's reason IS the route fact — "tailscale appears off" /
        // "waiting for network" — not the transport's generic verdict. The
        // write precedes the backoff suspension, so it is observable.
        val detail = network?.state?.value?.takeIf { !networkUsable(it) }?.let(::parkDetail) ?: verdict.detail
        _status.value = TransportStatus.WaitingToRetry(attempt, delayMs, detail)
        if (delayMs > 0) waitUnlessForegroundKick(delayMs)
        return attempt
    }

    /** N8 P3: the wait ends early when V returns to the app. N16 P1: the
     *  kick is a state bump — a kick that landed earlier in this wait
     *  window still interrupts it. */
    private suspend fun waitUnlessForegroundKick(ms: Long) {
        val seen = foregroundKick.value
        withTimeoutOrNull(ms) { foregroundKick.first { it > seen } }
    }

    /** N8 P3: foreground caps at the policy's own ceiling; background raises it to [ConnectionConfig.backgroundBackoffCapMs]. */
    private fun backoffCapMs(): Long =
        if (isForeground()) backoff.maxMs
        else maxOf(backoff.maxMs, config.backgroundBackoffCapMs)

    /**
     * N8 P3: parks the loop while no usable network exists (no default
     * network, or the host is tailnet-only and the VPN is down). Exits on
     * (a) the network turning usable — which also resets the backoff
     * ladder, (b) a foreground kick — one attempt now, monitor
     * notwithstanding, or (c) the 15-minute safety valve — one attempt
     * anyway, so a stale callback can never wedge the client. A null
     * [NetworkMonitor] (registration refused) = today's always-try loop.
     *
     * N16 P1 (R4e C1/C3): a FOREGROUND app never parks silently — it gets
     * one attempt NOW with the exact reason on the status; the attempt's
     * failure walks the (foreground-capped) backoff ladder and re-enters
     * here. The valve stays the background bound.
     */
    private suspend fun awaitUsableNetwork(attempt: Int): Int {
        val monitor = network ?: return attempt
        monitor.refresh() // N8.1: the callback trail can be stale — re-read live state before parking
        val state = monitor.state.value
        if (networkUsable(state)) return attempt
        _status.value = TransportStatus.WaitingToRetry(attempt, 0, parkDetail(state))
        if (isForeground()) return attempt // N16 P1: attempt once now; the park reason stays visible until it lands
        return when (waitForNetworkOrKick(monitor)) {
            // The network just came back — the immediate resume pairs with
            // a fresh backoff ladder (R3a P3).
            PauseExit.NETWORK -> 0
            // Foreground kick or safety valve: attempt now, ladder as-is.
            else -> attempt
        }
    }

    /** N16 (R4e C1): the park detail names the exact fact — a present network
     *  with no VPN on a tailnet-only host is "Tailscale appears off", not
     *  generic "waiting for network". */
    private fun parkDetail(state: NetworkState): String =
        if (state.hasNetwork && !state.hasVpn && requiresTailnetVpn(config.host)) TAILSCALE_APPEARS_OFF else WAITING_FOR_NETWORK

    /** One parked wait: first of network-usable / foreground kick / the 15-minute valve. */
    private suspend fun waitForNetworkOrKick(monitor: NetworkMonitor): PauseExit = coroutineScope {
        val usable = CompletableDeferred<Unit>()
        val kicked = CompletableDeferred<Unit>()
        val kickSeen = foregroundKick.value
        val watchers = listOf(
            launch { monitor.state.first { networkUsable(it) }; usable.complete(Unit) },
            launch { foregroundKick.first { it > kickSeen }; kicked.complete(Unit) },
        )
        try {
            withTimeoutOrNull(PAUSE_SAFETY_MS) {
                select {
                    usable.onAwait { PauseExit.NETWORK }
                    kicked.onAwait { PauseExit.KICK }
                }
            } ?: PauseExit.SAFETY
        } finally {
            watchers.forEach { it.cancel() }
        }
    }

    private enum class PauseExit { NETWORK, KICK, SAFETY }

    private fun networkUsable(state: NetworkState): Boolean =
        state.hasNetwork && (state.hasVpn || !requiresTailnetVpn(config.host))

    private fun verdictOf(cause: EndCause): CloseCodes.Verdict = when (cause) {
        is EndCause.Closed -> CloseCodes.onClosed(cause.code ?: -1, cause.reason ?: "")
        is EndCause.Failed -> CloseCodes.onFailure(cause.cause, httpCodeOf(cause.cause))
    }

    private fun timeoutVerdict(): CloseCodes.Verdict =
        CloseCodes.Verdict(CloseCodes.Action.RETRY_BACKOFF, "gateway.ready timeout")

    private fun EndCause.failureOrNull(): Throwable? = (this as? EndCause.Failed)?.cause

    private fun httpCodeOf0(cause: EndCause): Int? = cause.failureOrNull()?.let(::httpCodeOf)

    private fun httpCodeOf(t: Throwable): Int? = (t as? OkHttpTransport.UpgradeFailedException)?.httpCode

    // ── frame pump ──────────────────────────────────────────────────────

    private fun onTransportEvent(event: TransportEvent) {
        when (event) {
            TransportEvent.Connected -> {
                socketUp = true
                connectedSignal?.complete(Unit)
            }
            is TransportEvent.Frame -> onFrame(event.text)
            is TransportEvent.Disconnected -> {
                socketUp = false
                endSignal?.complete(EndCause.Closed(event.code, event.reason))
            }
            is TransportEvent.Failure -> {
                socketUp = false
                endSignal?.complete(EndCause.Failed(event.cause))
            }
        }
    }

    private fun onFrame(text: String) {
        val frame = try {
            GatewayWire.decode(text)
        } catch (e: Exception) {
            malformedFrames.incrementAndGet()
            return
        }
        // FX1-2: responses and gateway.ready must always flow (phase 2 and
        // the ready handshake live on them); events and server requests
        // wait for the settle gate so consumer ordering is unchanged.
        if (!gateOpen && frame !is GatewayFrame.Response &&
            !(frame is GatewayFrame.Event && frame.frame.params.type == GatewayEvents.GATEWAY_READY)
        ) {
            gateBuffer.add(text)
            return
        }
        try {
            when (frame) {
                is GatewayFrame.Response -> onResponseFrame(frame)
                is GatewayFrame.Event -> onEventFrame(frame)
                is GatewayFrame.ServerRequest -> onServerRequest(frame)
            }
        } catch (e: Exception) {
            malformedFrames.incrementAndGet()
        }
    }

    private fun onResponseFrame(frame: GatewayFrame.Response) {
        // JSON-RPC 2.0 §5: a response carries exactly one of result/error. An
        // id-only frame is invalid input — visible in the QA counter, never
        // completed into a pending call (A8 / A7-F1).
        if (frame.frame.result == null && frame.frame.error == null) {
            malformedFrames.incrementAndGet()
            return
        }
        // srq-string ids would answer *our answers* — the protocol sends none.
        val id = GatewayWire.numericId(frame) ?: return
        pending[id]?.deferred?.complete(frame)
    }

    private fun onEventFrame(frame: GatewayFrame.Event) {
        when (frame.frame.params.type) {
            GatewayEvents.GATEWAY_READY -> {
                val payload = try {
                    Gateway.decodeGatewayReady(frame)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (unreadable: Exception) {
                    if (unreadable !is SerializationException && unreadable !is IllegalArgumentException) throw unreadable
                    // BL-41: a ready the model cannot read is still a ready gateway. The epoch is read by hand (empty when
                    // the gateway says none, or says it in another shape), and the connect goes on: dropped, it waited for
                    // the ready timeout on every attempt, for ever. What [GatewayClient] reads of the payload is the epoch
                    GatewayReadyPayload(
                        changeEvents = false,
                        replayEpoch = handRead(frame, "replay_epoch")?.contentOrNull ?: "",
                    )
                }
                _isSessionAuthority = handRead(frame, "session_authority")?.booleanOrNull == true
                readySignal?.complete(payload)
            }
            GatewayEvents.REQUEST_CANCEL -> {
                val payload = runCatching { Gateway.decodeRequestCancel(frame) }.getOrNull() ?: return
                withdrawPrompt(payload)
            }
            else -> {
                if (frame.frame.params.type == "session.updated") {
                    learnFence(
                        frame.frame.params.payload as? JsonObject,
                        fallbackSessionId = frame.frame.params.sessionId,
                        authoritative = false,
                    )
                }
                trackWatermark(frame)
                emitEvent(frame)
            }
        }
    }

    /** A primitive of a `gateway.ready` payload read by hand: null when the key is missing, or not a primitive. */
    private fun handRead(frame: GatewayFrame.Event, key: String): JsonPrimitive? =
        (frame.frame.params.payload as? JsonObject)?.get(key) as? JsonPrimitive

    private fun withdrawPrompt(payload: RequestCancelPayload) {
        val sessionId = openPromptMap.remove(payload.id)?.sessionId
        _prompts.tryEmit(
            AgentPrompt.Cancelled(
                srqId = payload.id,
                sessionId = sessionId,
                method = payload.method,
                reason = payload.reason,
            ),
        )
    }

    private fun onServerRequest(frame: GatewayFrame.ServerRequest) {
        // srq params are always objects on the wire; anything else counts as malformed.
        val params = frame.frame.params as? JsonObject ?: throw IllegalArgumentException("srq params not an object")
        val prompt = AgentPrompt.decode(frame.frame.id, frame.frame.method, params)
        openPromptMap[frame.frame.id] = prompt
        _prompts.tryEmit(prompt)
    }

    /** The seq and its epoch are taken from the same frame (BL-09): a seq stamped in one epoch never counts in another. */
    private fun trackWatermark(frame: GatewayFrame.Event) {
        val sid = frame.frame.params.sessionId ?: return
        if (sid in forgottenReplays) return
        val seq = frame.frame.params.seq ?: return
        val epoch = frame.replayEpoch
        val latest = seqCache[sid] ?: Long.MIN_VALUE
        if (seq > latest) seqCache[sid] = seq
        val elapsed = now() - (lastPersistAt[sid] ?: 0L)
        if (WatermarkPolicy.shouldPersist(frame.frame.params.type, elapsed)) {
            lastPersistAt[sid] = now()
            ownScope.launch { watermarks.setSeq(sid, seq, epoch) }
        }
    }

    // ── RPC core ────────────────────────────────────────────────────────

    private fun nextRpcId(): Long = nextId.incrementAndGet()

    /**
     * Send one call and await its correlated response frame.
     *
     * @param queueIfOffline park the frame in the outbox when the socket is
     *   down; the caller suspends until a reconnect flushes it and the ack
     *   arrives. Parked calls carry no timeout of their own — connection
     *   liveness governs, and caller cancellation withdraws the frame.
     */
    private suspend fun rpc(
        id: Long,
        wire: String,
        queueIfOffline: Boolean = false,
        /**
         * X1-B (HQ10-04 i): put this call on the wire now instead of queueing behind
         * the phase-2 settle gate. Only safe for calls whose REPLY is a correlated
         * response — the gate re-orders non-response frames, so an early call cannot
         * interleave with replay; it just stops costing a round trip BEHIND phase 2.
         */
        sendEarly: Boolean = false,
        expectedAttempt: CompletableDeferred<GatewayReadyPayload>? = null,
        /** BL-65: how long the answer is waited for; the config's limit unless a call says its own. */
        timeoutMs: Long = config.rpcTimeoutMs,
    ): GatewayFrame.Response {
        val scoped = routing?.scope(wire, BotPin.current())
        val response = rpcScoped(id, scoped?.wire ?: wire, queueIfOffline, sendEarly, expectedAttempt, timeoutMs)
        if (scoped != null && response.frame.error == null) routing.learn(scoped, response.frame.result)
        return response
    }

    private suspend fun rpcScoped(
        id: Long,
        wire: String,
        queueIfOffline: Boolean,
        sendEarly: Boolean,
        expectedAttempt: CompletableDeferred<GatewayReadyPayload>?,
        timeoutMs: Long,
    ): GatewayFrame.Response {
        // FX1-2: queue behind phase-2 settle — replay must finish before a
        // fresh bind's RPCs land, exactly as when Online gated phase 2.
        if (!sendEarly) settleSignal?.await()
        if (expectedAttempt != null && (readySignal !== expectedAttempt || !socketUp)) {
            throw NotConnectedException("gateway connection changed")
        }
        if (queueIfOffline && !socketUp) return parkAndAwait(id, wire)
        val call = PendingCall(CompletableDeferred())
        noteOutbound(wire)
        outbound.awaitToken()
        pending[id] = call
        try {
            if (!transport.send(wire)) {
                if (queueIfOffline) return parkAndAwait(id, wire)
                throw NotConnectedException("send refused, id=$id")
            }
            return awaitAnswer(call, timeoutMs)
        } finally {
            pending.remove(id)
        }
    }

    /** Link stability: every frame about to go out is counted; the guard's burst line goes to [onLinkWarning]. */
    private fun noteOutbound(wire: String) = outbound.onSend(wire)

    private suspend fun parkAndAwait(id: Long, wire: String): GatewayFrame.Response {
        val call = PendingCall(CompletableDeferred())
        call.parked = true
        pending[id] = call // register BEFORE parking: a flush must find us
        try {
            if (!outbox.add(id, wire)) throw OutboxOverflowException(config.outboxCapacity)
            return call.deferred.await()
        } catch (e: CancellationException) {
            outbox.remove(id)
            throw e
        } finally {
            pending.remove(id)
        }
    }

    /** Loop-internal call: never queues, bounded by the ready timeout. */
    /** The answer to [call], or [RpcTimeoutException] once [timeoutMs] passes without one. */
    private suspend fun awaitAnswer(call: PendingCall, timeoutMs: Long = config.rpcTimeoutMs): GatewayFrame.Response = try {
        withTimeout(timeoutMs) { call.deferred.await() }
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
        currentCoroutineContext().ensureActive() // the caller itself was cancelled: that stays a cancellation
        throw RpcTimeoutException(timeoutMs)
    }

    private suspend fun performRpc(id: Long, rawWire: String): GatewayFrame.Response {
        val scoped = routing?.scope(rawWire, BotPin.current())
        val wire = scoped?.wire ?: rawWire
        val call = PendingCall(CompletableDeferred())
        noteOutbound(wire)
        outbound.awaitToken()
        pending[id] = call
        try {
            if (!transport.send(wire)) throw NotConnectedException("send refused, id=$id")
            return awaitAnswer(call)
        } finally {
            pending.remove(id)
        }
    }

    private fun failUnparked(build: () -> Exception) {
        pending.values.forEach { call ->
            if (!call.parked) call.deferred.completeExceptionally(build())
        }
        // Parked calls survive disconnects by design — they await the flush.
    }

    // ── typed request helpers (v1 subset) ───────────────────────────────

    suspend fun ping(): PingResult {
        val id = nextRpcId()
        return Gateway.decodePing(rpc(id, Gateway.ping(id)))
    }

    suspend fun capabilities(): ClientCapabilitiesResult {
        val id = nextRpcId()
        return Gateway.decodeCapabilities(rpc(id, Gateway.capabilities(id)))
    }

    suspend fun sessionCreate(params: SessionCreateParams): SessionCreateResult {
        val id = nextRpcId()
        val response = rpc(id, Gateway.sessionCreate(id, params))
        learnFence(response.frame.result as? JsonObject, authoritative = true)
        return Gateway.decodeSessionCreate(response)
    }

    /**
     * BL-06: [onAnswer] runs where the answer arrives, on the caller's thread, before its rows are decoded on
     * [compute]: the router counts there what reached it before the answer, whose text the rows hold. The open
     * requests are read there too, small as they are: a withdrawal the socket delivers during the decode is handled
     * first, and a list read after it would put the withdrawn request back as open, a card that cannot be answered.
     * BL-11: the answer comes back with what it says of the chat's messages by identity beside the result
     * ([Gateway.ResumeAnswer]).
     */
    suspend fun sessionResume(params: SessionResumeParams, onAnswer: () -> Unit = {}): Gateway.ResumeAnswer {
        val id = nextRpcId()
        // BL-03: the requests known as open when the ask goes out. The answer's list is complete for the chat on
        // Hermes 1.0 (karga-core sees to it): one of this chat that it no longer has is over, and is withdrawn. A
        // request asked after the ask went out is in no such snapshot, and stays
        val knownBefore = openPromptMap.values.toList()
        // X1-B: the seed request is the one call whose answer V is waiting for, and a
        // response frame cannot overtake a replayed one — so it goes out as soon as
        // the socket is up rather than behind capabilities' round trip.
        val response = rpc(id, Gateway.sessionResume(id, params), sendEarly = true)
        val result = response.frame.result as? JsonObject
        learnFence(result, authoritative = true)
        if (response.frame.error == null) {
            onAnswer()
            settleUnlisted(result, knownBefore)
            // BL-41: what can be read is shown; what [settleUnlisted] withdraws is decided on the whole list
            rememberOpenRequests(openRequestsOf(result, salvage = true))
            learnStamp(result)
        }
        return withContext(compute) {
            noteResumeAnswer(response, omit = params.omitMessages)
            Gateway.decodeSessionResume(response)
        }
    }

    /**
     * BL-03: a resume's answer that lists the chat's open requests (`open_requests`; null says nothing, as on the
     * older wire) is that chat's whole list: a request the phone knew as open when the ask went out, of the chat the
     * answer names, that the list no longer has was answered elsewhere, timed out or was withdrawn while the phone was
     * away. It is withdrawn as a `request.cancel` withdraws it. A replay's list is not taken for complete ([replayOneSession]
     * only adds): the ring can be cut.
     */
    private fun settleUnlisted(result: JsonObject?, knownBefore: List<AgentPrompt.Active>) {
        val open = openRequestsOf(result) ?: return
        val session = result?.get("session_id")?.jsonPrimitive?.contentOrNull ?: return
        val listed = open.mapTo(HashSet()) { it.id }
        knownBefore.forEach { known ->
            if (known.sessionId != session || known.srqId in listed) return@forEach
            if (openPromptMap.remove(known.srqId) != null) {
                _prompts.tryEmit(AgentPrompt.Cancelled(known.srqId, known.sessionId, known.methodWord(), "resolved"))
            }
        }
    }

    /**
     * BL-09: one content-free line per resume's answer, under the chat's turn tag (`VxTurn`, beside its timing line):
     * the rows the answer carried, its size in characters, and whether the transcript was left out. Numbers only. A
     * large answer is measured where it is decoded ([compute]), never on the caller's thread.
     */
    private fun noteResumeAnswer(response: GatewayFrame.Response, omit: Boolean) {
        val result = response.frame.result as? JsonObject ?: return
        val rows = (result["messages"] as? JsonArray)?.size ?: 0
        // as LinkLog: a plain-JVM test has no android.util.Log, and the line is diagnostic
        runCatching { android.util.Log.i("VxTurn", "resume rows=$rows size=${result.toString().length} omit=$omit") }
    }

    suspend fun sessionMostRecent(): SessionMostRecentResult {
        val id = nextRpcId()
        return Gateway.decodeSessionMostRecent(rpc(id, Gateway.sessionMostRecent(id)))
    }

    suspend fun sessionList(): SessionListResult {
        val id = nextRpcId()
        val response = rpc(id, Gateway.sessionList(id))
        return withContext(compute) { Gateway.decodeSessionList(response) }
    }

    /** E1: the title-registry lookup (`session.list {title, include_hidden}` — Desktop's canonical-chat resolve). */
    suspend fun sessionList(params: SessionListParams): SessionListResult {
        val id = nextRpcId()
        val response = rpc(id, Gateway.sessionList(id, params))
        return withContext(compute) { Gateway.decodeSessionList(response) }
    }

    /**
     * D8: delete one stored session (`session.delete {session_id}`), for the older wire only. Hermes 1.0's session
     * authority answers it with -32601: a legacy handler behind the authority would write behind its receipts, so the
     * fallback is kept out on purpose (`tui_gateway/ws_legacy_fallback.py`); there the delete is
     * `session.mutate operation=delete` behind the fences (`StoredChatDeleteRpc` sends both, as the port deletes).
     * R5c: `profile` selects the store (methods_session.py:1191) — the drawer's legacy rows ride it. Throws
     * [com.karga.android.contract.RpcException] — code 4023 = the session is
     * ACTIVE (skip + report), 4007 = not found.
     */
    suspend fun sessionDelete(sessionId: String, profile: String? = null): String {
        val id = nextRpcId()
        return Gateway.decodeSessionDelete(rpc(id, Gateway.sessionDelete(id, sessionId, profile))).deleted
    }

    /** D8 PM live check: the loaded chats — `session_key` matches list rows' stored ids. R5c: profile-scoped. */
    suspend fun sessionActiveList(profile: String? = null): com.karga.android.contract.generated.SessionActiveListResult {
        val id = nextRpcId()
        return Gateway.decodeSessionActiveList(rpc(id, Gateway.sessionActiveList(id, profile)))
    }

    /** D8 PM live check: close an idle-loaded chat (by its ACTIVE-ROW id) before deleting it. */
    suspend fun sessionClose(sessionId: String): Boolean {
        val id = nextRpcId()
        return Gateway.decodeSessionClose(rpc(id, Gateway.sessionClose(id, sessionId))).closed
    }

    suspend fun sessionInterrupt(sessionId: String): SessionInterruptResult {
        val id = nextRpcId()
        return Gateway.decodeSessionInterrupt(rpc(id, Gateway.sessionInterrupt(id, sessionId)))
    }

    /**
     * A1 mid-turn steering: `session.steer` injects text into the live turn's
     * next tool result without interrupting it (contract: SessionCorrection).
     * `status "queued"` = accepted, `"rejected"` = the session is idle (send
     * as a normal next prompt instead — methods_session.py: "'rejected' makes
     * the client queue it as a normal next prompt").
     */
    suspend fun sessionSteer(sessionId: String, text: String): com.karga.android.contract.SessionSteerResult {
        val params = kotlinx.serialization.json.buildJsonObject {
            put("session_id", kotlinx.serialization.json.JsonPrimitive(sessionId))
            put("text", kotlinx.serialization.json.JsonPrimitive(text))
        }
        return request("session.steer", params).resultAs(com.karga.android.contract.SessionSteerResult.serializer())
    }

    /** `/stop`'s second half (Desktop parity): kill every background process, answer the count. */
    suspend fun processStop(): com.karga.android.contract.ProcessStopResult {
        return request("process.stop", kotlinx.serialization.json.buildJsonObject { })
            .resultAs(com.karga.android.contract.ProcessStopResult.serializer())
    }

    suspend fun configGet(key: String): ConfigGetResult {
        val id = nextRpcId()
        return Gateway.decodeConfigGet(
            rpc(id, Gateway.configGet(id, key, ConfigGetParams(key = key))),
        )
    }

    /**
     * BL-04: `session.events.since` after [lastSeen], as a late join of a running turn asks for its events. With
     * [replayEpoch], on Hermes 1.0, the replay is asked for under the session's epoch ([Gateway.eventsSince]); a client
     * that is no session authority sends none, as its wire refuses a key it does not know.
     */
    suspend fun eventsSince(sessionId: String, lastSeen: Long, replayEpoch: String? = null): SessionEventsSinceResult {
        val id = nextRpcId()
        val response = rpc(id, Gateway.eventsSince(id, sessionId, lastSeen, replayEpoch.takeIf { isSessionAuthority }))
        return withContext(compute) { Gateway.decodeEventsSince(response) }
    }

    /**
     * Submit a prompt. While offline the frame parks in the outbox (FIFO,
     * in-order flush on reconnect) and the ack arrives after the reconnect —
     * the natural "type in the tunnel" behavior for outbound prompts.
     */
    suspend fun promptSubmit(sessionId: String, text: String, queued: Boolean? = null): PromptSubmitResult {
        val id = nextRpcId()
        val wire = Gateway.promptSubmit(id, sessionId, text, queued)
        return Gateway.decodePromptSubmit(rpc(id, wire, queueIfOffline = true))
    }

    /**
     * BL-11: a prompt under the phone's own [submissionId], so that Hermes 1.0 answers a repeat with the same
     * admission. Never parked: a frame that could not go out, or whose answer was lost, ends here as it would without
     * a queue ([NotConnectedException], [ConnectionLostException], [RpcTimeoutException], [ClientStoppedException]), and
     * the caller sends the same frame again under the same id on a connection that is up. The answer is read as a
     * word beside the result ([Gateway.decodeAdmission]).
     */
    suspend fun submitPrompt(
        sessionId: String,
        text: String,
        submissionId: String,
        queued: Boolean? = null,
        attachments: List<Gateway.Attachment> = emptyList(),
    ): Gateway.PromptAdmission {
        val id = nextRpcId()
        val wire = Gateway.promptSubmit(id, sessionId, text, queued, submissionId = submissionId, attachments = attachments)
        return Gateway.decodeAdmission(rpc(id, wire, queueIfOffline = false))
    }

    /**
     * BL-12: says once per socket, right before the first picture goes out on it, that this client names its attachments
     * itself (`runtime.describe`, Hermes 1.0's canonical contract). From then on `image.attach_bytes` keeps a picture
     * without queuing it for the next plain prompt, so a picture goes only with the message that names it
     * ([submitPrompt]). The frame is the gateway's own, with no bot on it ([BotRouting]). Nothing waits for its answer,
     * which says nothing the app reads; a refusal, or a lost answer, is logged and that is all: the server then queues
     * pictures as before, and a submit that names its own takes exactly those, whatever else was staged
     * (`gateway/session_controls.py`, `submit`). Only a session authority is asked: the older wire knows no such method,
     * and keeps its queue. The frame goes on the wire before the caller's, which waits for the settle gate as every
     * public call does, and Hermes serves a socket's frames in order.
     */
    private fun describeOnce() {
        val attempt = readySignal ?: return
        if (!_isSessionAuthority || described === attempt) return
        described = attempt
        val id = nextRpcId()
        ownScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val response = performRpc(id, Gateway.runtimeDescribe(id))
                response.frame.error?.let { android.util.Log.w(TAG, "runtime.describe: the server refused it: ${it.code} ${it.message}") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w(TAG, "runtime.describe: not answered: ${failure.javaClass.simpleName}")
            }
        }
    }

    /**
     * Attach one image for the message that names it (`image.attach_bytes`; BL-12). The bytes are base64-encoded here;
     * the gateway sniffs the real type from the magic bytes and answers with it. Not queued offline: an attach without
     * a live socket must fail so the caller can surface it instead of sending text alone.
     */
    suspend fun imageAttachBytes(sessionId: String, bytes: ByteArray, filename: String? = null): Gateway.AttachedImage {
        describeOnce()
        val id = nextRpcId()
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val wire = Gateway.imageAttachBytes(id, sessionId, b64, filename)
        return Gateway.decodeImageAttach(rpc(id, wire))
    }

    /**
     * N15: stage one non-image file for the next prompt (`file.attach` with
     * the bytes as a data URL — the remote-upload path Hermes Desktop uses
     * when the file is not gateway-visible). Returns the `@file:` ref that
     * the caller places in the prompt text. Not queued offline, like image
     * attaches: without a live socket it must fail visibly, not silently.
     */
    suspend fun fileAttach(sessionId: String, bytes: ByteArray, name: String, mime: String): FileAttachResult {
        val id = nextRpcId()
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val wire = Gateway.fileAttach(id, sessionId, FileAttachPolicy.dataUrl(mime, b64), name)
        return Gateway.decodeFileAttach(rpc(id, wire))
    }

    /** Capture one socket attempt for an attach followed by a mutation; neither RPC can cross reconnects. */
    internal fun boundRequests(): BoundRequests? {
        val attempt = readySignal ?: return null
        if (!socketUp || status.value !is TransportStatus.Online) return null
        return BoundRequests(attempt) { method, params -> sendRequest(method, params, attempt) }
    }

    internal class BoundRequests(
        val connection: Any,
        val request: suspend (String, JsonObject) -> GatewayFrame.Response,
    )

    /** Generic escape hatch for methods without a typed helper yet. */
    suspend fun request(method: String, params: JsonElement? = null): GatewayFrame.Response =
        sendRequest(method, params)

    /**
     * BL-65: one call on the socket as it is now, waited for up to [timeoutMs] rather than the config's limit: for a
     * write whose answer comes when a model has written a summary, from seconds to minutes. The socket going before the
     * answer fails the call ([NotConnectedException]); nothing is parked or sent again.
     */
    internal suspend fun requestWithin(method: String, params: JsonObject, timeoutMs: Long): GatewayFrame.Response {
        val attempt = readySignal ?: throw NotConnectedException("no socket attempt")
        if (!socketUp || status.value !is TransportStatus.Online) throw NotConnectedException("socket down")
        return sendRequest(method, params, expectedAttempt = attempt, timeoutMs = timeoutMs)
    }

    private suspend fun sendRequest(
        method: String,
        params: JsonElement?,
        expectedAttempt: CompletableDeferred<GatewayReadyPayload>? = null,
        timeoutMs: Long = config.rpcTimeoutMs,
    ): GatewayFrame.Response {
        val id = nextRpcId()
        val wire = GatewayJson.encodeToString(
            RpcRequest.serializer(),
            RpcRequest(jsonrpc = "2.0", id = id, method = method, params = params),
        )
        val response = rpc(id, wire, expectedAttempt = expectedAttempt, timeoutMs = timeoutMs)
        if (method == "session.resume") {
            noteResumeAnswer(response, omit = (params as? JsonObject)?.get("omit_messages")?.jsonPrimitive?.booleanOrNull == true)
        }
        if (method == "session.resume" || method == "session.create" || method == "session.mutate") {
            val fallbackSid = (params as? JsonObject)?.get("session_id")?.jsonPrimitive?.contentOrNull
            learnFence(
                response.frame.result as? JsonObject,
                fallbackSessionId = fallbackSid,
                authoritative = method != "session.mutate",
            )
        }
        return response
    }

    // ── server-request answering (plain response frames) ────────────────

    /** True when the answer frame went out on an open socket. */
    private fun sendAnswer(prompt: AgentPrompt.Active, wire: String): Boolean {
        // A request Hermes already withdrew (request.cancel: answered elsewhere, timed out) takes no answer. This used
        // to throw on the main thread: V, 2026-11-26, a clarify that timed out at 22:23:59 was answered at 22:24:22
        // and the app died. The card is told "not delivered" instead.
        if (!openPromptMap.containsKey(prompt.srqId)) return false
        // An answer is one tap of the user's, never a flood: it is counted (the burst line names it) but never held
        // back or refused, so a card is never "not delivered" because of the guard.
        noteOutbound(wire)
        val sent = transport.send(wire)
        if (sent) openPromptMap.remove(prompt.srqId)
        return sent
    }

    fun respondApproval(prompt: AgentPrompt.Approval, choice: ApprovalChoice, all: Boolean? = null): Boolean =
        sendAnswer(
            prompt,
            GatewayWire.srqAnswer(
                prompt.srqId,
                ApprovalResult(choice = choice, all = all),
                ApprovalResult.serializer(),
            ),
        )

    /** What Hermes came back with for an approval answer sent as `approval.respond`. */
    enum class ApprovalOutcome {
        /** The agent runs with the answer, and every attached device hears the request withdrawn. */
        Delivered,
        /** The request was already settled (answered or timed out elsewhere): nothing waits for an answer any more. */
        Settled,
        /** Hermes could not apply the answer: the request is still open, and the card asks again. */
        Refused,
        /** Nothing went out, or no answer came back. */
        Unsent,
    }

    /**
     * Answers an approval through Hermes' own `approval.respond` (M2.0, A2): the request is then withdrawn for every
     * attached device, where an answer frame reaches the agent through this socket only and leaves another device's
     * card standing. A `resolved` of 1 or more is [ApprovalOutcome.Delivered]; 0 is [ApprovalOutcome.Settled]. A
     * Hermes without the method gets the answer frame, as before.
     *
     * A refusal is read as [Refusal] reads it (BL-07). Only a chat the server no longer has settles the request:
     * nothing waits there. A chat this socket is not attached to is resumed once, and the answer goes again under the
     * id the server gives it; any other refusal, and a second one, leave the request open, so the card asks again.
     */
    suspend fun answerApproval(prompt: AgentPrompt.Approval, choice: ApprovalChoice, all: Boolean? = null): ApprovalOutcome {
        if (!socketUp || status.value !is TransportStatus.Online) return ApprovalOutcome.Unsent
        val response = try {
            request("approval.respond", approvalParams(prompt, prompt.params.sessionId, choice, all))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return ApprovalOutcome.Unsent
        }
        val error = response.frame.error ?: return approvalOutcome(response)
        if (error.code == SRQ_UNSUPPORTED_CODE) {
            return if (respondApproval(prompt, choice, all)) ApprovalOutcome.Delivered else ApprovalOutcome.Unsent
        }
        return when (error.refusal()) {
            Refusal.Gone -> ApprovalOutcome.Settled
            Refusal.AttachFirst -> attachAndAnswerAgain(prompt, choice, all)
            Refusal.TryLater, Refusal.Refused -> ApprovalOutcome.Refused
        }
    }

    private fun approvalParams(prompt: AgentPrompt.Approval, sessionId: String?, choice: ApprovalChoice, all: Boolean?): JsonObject =
        buildJsonObject {
            sessionId?.let { put("session_id", it) }
            // the approval's own id, the one Hermes files it under; without it Hermes would answer the oldest one
            put("request_id", prompt.params.requestId)
            put("choice", GatewayJson.encodeToJsonElement(ApprovalChoice.serializer(), choice).jsonPrimitive.content)
            all?.let { put("all", it) }
        }

    /** `resolved` of the answer to an `approval.respond`: 1 or more is delivered, 0 is settled elsewhere. */
    private fun approvalOutcome(response: GatewayFrame.Response): ApprovalOutcome {
        val resolved = (response.frame.result as? JsonObject)?.get("resolved")?.jsonPrimitive?.intOrNull ?: 0
        return if (resolved >= 1) ApprovalOutcome.Delivered else ApprovalOutcome.Settled
    }

    /**
     * The chat the request was asked in, resumed once without its transcript, and the answer again under the runtime id
     * the server gives it now. The resume and the second answer are asked once each: a resume that fails or is refused,
     * and an answer that is refused again, leave the request open ([ApprovalOutcome.Refused]).
     */
    private suspend fun attachAndAnswerAgain(prompt: AgentPrompt.Approval, choice: ApprovalChoice, all: Boolean?): ApprovalOutcome {
        val asked = prompt.params.sessionId ?: return ApprovalOutcome.Refused
        val resumed = try {
            request("session.resume", buildJsonObject {
                put("session_id", asked)
                put("defer_history", true)
                put("omit_messages", true)
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return ApprovalOutcome.Refused
        }
        if (resumed.frame.error != null) return ApprovalOutcome.Refused
        val live = (resumed.frame.result as? JsonObject)?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: asked
        val again = try {
            request("approval.respond", approvalParams(prompt, live, choice, all))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return ApprovalOutcome.Unsent
        }
        if (again.frame.error != null) return ApprovalOutcome.Refused
        return approvalOutcome(again)
    }

    /** Single-question clarify; empty string = cancel-all (a result without `answers`, per the contract). */
    fun respondClarify(prompt: AgentPrompt.Clarify, answer: String): Boolean {
        // Upstream's multi-question set: a lone value answers the first question
        // (the single-question card is the one-entry list).
        val result =
            if (answer.isEmpty()) {
                ClarifyResult(answers = null)
            } else {
                ClarifyResult(answers = mapOf((prompt.params.questions.firstOrNull()?.qid ?: "q") to answer))
            }
        return sendAnswer(prompt, GatewayWire.srqAnswer(prompt.srqId, result, ClarifyResult.serializer()))
    }

    /** Batch clarify: one answer per question id. */
    fun respondClarifyBatch(prompt: AgentPrompt.Clarify, answers: Map<String, String>): Boolean =
        sendAnswer(
            prompt,
            GatewayWire.srqAnswer(prompt.srqId, ClarifyResult(answers = answers), ClarifyResult.serializer()),
        )

    /** Masked inputs (sudo/secret/vault.*): `""` = declined. */
    fun respondValue(prompt: AgentPrompt.Active, value: String): Boolean =
        sendAnswer(prompt, GatewayWire.srqAnswer(prompt.srqId, ValueResult(value = value), ValueResult.serializer()))

    /** Desktop-pane bridges and unknown methods — error result, never stall the agent. */
    fun respondUnsupported(
        prompt: AgentPrompt.Active,
        message: String = "Karga has no desktop surface for this request",
    ): Boolean = sendAnswer(prompt, GatewayWire.srqError(prompt.srqId, SRQ_UNSUPPORTED_CODE, message))

    /** Answer with a raw result object (future methods). */
    fun respondJson(prompt: AgentPrompt.Active, result: JsonObject): Boolean =
        sendAnswer(prompt, GatewayWire.srqAnswerElement(prompt.srqId, result))

    // ── reconnect replay ────────────────────────────────────────────────

    /** The replays of this connection, and what each of them answered; one refused as gone has no verdict (BL-10 r2). */
    private suspend fun replayWatermarkedSessions(): Map<String, ReplayVerdict> {
        val snapshot = watermarks.snapshot()
        // X1-B (HQ10-04 ii): one trip per watermarked session, and they are
        // independent — the serial `for` made a three-session reconnect pay three RTTs
        // back to back (≈1 s of it on a 320 ms path). Fan out; the per-session order
        // is inside each leg (the ring's own order), so strict ordering is unchanged.
        return coroutineScope {
            snapshot.seqs.entries.sortedBy { it.key }.map { (sessionId, lastSeen) ->
                async { replayOneSession(sessionId, lastSeen, snapshot.sessionEpochs[sessionId]) }
            }.awaitAll().filterNotNull().associateBy { it.sessionId }
        }
    }

    /**
     * BL-09: a session authority is asked under the epoch the seq counts in, where the store knows it. Without it Hermes
     * 1.0 answers as truncated, with no event, so every reconnect read as one that lost events and the whole chat was
     * read again. A seq kept by an older app has no epoch, and is asked for without one, as before; the older wire's
     * contract refuses a key it does not know, and is never asked this way.
     */
    private suspend fun replayOneSession(sessionId: String, lastSeen: Long, epoch: String?): ReplayVerdict? {
        val id = nextRpcId()
        val result = try {
            // BL-41: an epoch read by hand from a ready the model could not is empty when the gateway said none: asked without
            val response = performRpc(id, Gateway.eventsSince(id, sessionId, lastSeen, epoch?.takeIf { isSessionAuthority && it.isNotEmpty() }))
            withContext(compute) { Gateway.decodeEventsSince(response) }
        } catch (unreadable: SerializationException) {
            // BL-41: an answer that still cannot be read ([Gateway.decodeEventsSince] reads what it can) says nothing
            // that can be placed. It is one truncated replay, as Hermes answers a replay it cannot whole: the watermark
            // stays where it was, so the chat reads itself again (BL-10 r2), and the connection stays. Read as a failed
            // setup, it tore the connect down on every attempt, and the phone never came online
            return truncated(sessionId, lastSeen)
        } catch (refused: RpcException) {
            // Hermes keeps a session's replay only while it holds that session: one detached on the last disconnect,
            // reaped, evicted or torn down after its idle time is refused with 4001 (karga-dev #26). Nothing is left to
            // replay from it, so its watermark is forgotten here; asking again on every reconnect, and reading that one
            // refusal as a failed setup, kept a phone that had opened a stored chat from ever coming back online.
            // Events of that session watermarks it anew when they come, and the chat on screen resumes its stored id as
            // it does after any stale session (GatewayChatPort). Only a session the server says it no longer has is
            // forgotten (BL-07). A server that cannot answer now ends the connect, and the next one asks again. Any other
            // refusal is this chat's alone: it counts as a replay that was cut, so the chat reads itself again and the
            // connection stays (BL-62: thrown, it ended every connect that followed, and no chat could be used)
            when (refused.refusal()) {
                Refusal.TryLater -> throw refused
                Refusal.Gone -> watermarks.removeSeq(sessionId)
                else -> return truncated(sessionId, lastSeen)
            }
            return null
        }
        // the epoch the answer's events count in: a session's own on a session authority, none on the older wire
        val sessionEpoch = result.epoch.takeIf { isSessionAuthority }
        result.events.forEach { raw ->
            val params = runCatching {
                GatewayJson.decodeFromJsonElement(GatewayEventParams.serializer(), raw)
            }.getOrNull() ?: return@forEach
            emitEvent(GatewayFrame.Event(RpcEvent(jsonrpc = "2.0", method = "event", params = params), replayEpoch = sessionEpoch))
        }
        seqCache[sessionId] = maxOf(seqCache[sessionId] ?: Long.MIN_VALUE, result.latestSeq)
        // the answer's epoch and its latest seq are kept together
        watermarks.setSeq(sessionId, result.latestSeq, sessionEpoch)
        val verdict = ReplayVerdict(sessionId, count = result.count.toInt(), truncated = result.truncated, latestSeq = result.latestSeq)
        replayVerdicts[sessionId] = verdict
        rememberOpenRequests(result.openRequests)
        // BL-06: read after the decode, and in no danger: the settle gate keeps every event and server request of
        // this connection back in [gateBuffer] until the replay and the capabilities are settled, so no withdrawal
        // can be handled before this list, and none that comes after it is undone by it
        _resync.emit(ResyncSignal.Replayed(sessionId, result.count.toInt(), result.truncated))
        return verdict
    }

    /** BL-41: the verdict of a replay whose answer could not be read: nothing placed, the seq as it was, said truncated. */
    private suspend fun truncated(sessionId: String, lastSeen: Long): ReplayVerdict {
        val verdict = ReplayVerdict(sessionId, count = 0, truncated = true, latestSeq = lastSeen)
        replayVerdicts[sessionId] = verdict
        _resync.emit(ResyncSignal.Replayed(sessionId, 0, true))
        return verdict
    }

    /**
     * The requests the server lists as still open for a session, in an event replay or in a resume's answer (M2.0):
     * remembered as open and said on [prompts]. A chat the phone opens cold, or joins while a turn runs, then
     * shows the card asked in it. One the phone cannot read is skipped, as an unreadable replayed event is.
     */
    private fun rememberOpenRequests(open: List<OpenRequestEntry>?) {
        open.orEmpty().forEach { entry ->
            val prompt = try {
                AgentPrompt.decode(entry.id, entry.method, entry.params)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unreadable: Exception) {
                null
            } ?: return@forEach
            openPromptMap[entry.id] = prompt
            _prompts.tryEmit(prompt)
        }
    }

    /**
     * Only the `open_requests` of a resume's answer, read where the answer arrives; the rest is decoded on [compute].
     * Null when they cannot be read: the full decode says so. With [salvage] (BL-41) an entry that cannot be read is
     * left out and the others kept; without, one such entry makes the list null, as a list that decides a withdrawal
     * must be whole to be complete.
     */
    private fun openRequestsOf(result: JsonElement?, salvage: Boolean = false): List<OpenRequestEntry>? {
        val rows = result as? JsonObject ?: return null
        return try {
            (if (salvage) lenient(OpenRequestsOnly.serializer(), rows) else GatewayJson.decodeFromJsonElement(OpenRequestsOnly.serializer(), rows))?.openRequests
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unreadable: SerializationException) {
            null
        }
    }

    /** The parked frames go out in arrival order, each with room from the outbound guard (link stability). */
    private suspend fun flushOutbox() {
        while (true) {
            val entry = outbox.peekFirst() ?: break
            if (pending[entry.id] == null) {
                outbox.removeFirst() // caller cancelled while parked
                continue
            }
            noteOutbound(entry.wire)
            outbound.awaitToken()
            if (!transport.send(entry.wire)) break // socket died mid-flush; rest stays parked
            outbox.removeFirst()
        }
    }

    // ── heartbeat ───────────────────────────────────────────────────────

    private fun startHeartbeat() {
        if (config.heartbeatIntervalMs <= 0) return
        heartbeatJob = ownScope.launch {
            var missed = 0
            while (isActive) {
                // N8 P1: 15 s foreground / 60 s background; the wait ends
                // early on a foreground return → one ping at once. N16 P1:
                // per-iteration epoch — a kick that landed mid-attempt
                // still produces the immediate ping.
                val kickSeen = foregroundKick.value
                withTimeoutOrNull(heartbeatIntervalMs()) { foregroundKick.first { it > kickSeen } }
                try {
                    val id = nextRpcId()
                    withTimeout(config.pongTimeoutMs) { performRpc(id, Gateway.ping(id)) }
                    missed = 0
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    missed++ // a timed-out pong counts exactly like a failure
                    if (missed >= config.maxMissedPings) {
                        transport.disconnect() // → Disconnected → reconnect + replay
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    missed++
                    if (missed >= config.maxMissedPings) {
                        transport.disconnect() // → Disconnected → reconnect + replay
                        return@launch
                    }
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    /** N8 P1: foreground cadence; background coerced to ≥ foreground so a bogus bg value can never speed pings up. */
    private fun heartbeatIntervalMs(): Long =
        if (isForeground()) config.heartbeatIntervalMs
        else maxOf(config.backgroundHeartbeatIntervalMs, config.heartbeatIntervalMs)

    companion object {
        /** Consecutive 401s tolerated (with backoff) before the client halts as "not paired". */
        const val MAX_AUTH_RETRIES = 5
        private const val EVENT_BUFFER = 1024
        private const val PROMPT_BUFFER = 64
        private const val RESYNC_BUFFER = 16

        /** JSON-RPC error code for "method not supported by this client". */
        const val SRQ_UNSUPPORTED_CODE = -32601

        /** N8 P5: Online duration that resets the backoff ladder on drop. */
        const val HEALTHY_SESSION_MS = 60_000L

        /** N8 P3: parked-loop safety valve — one attempt anyway after this long. */
        const val PAUSE_SAFETY_MS = 15 * 60_000L

        /** N8 P3: [TransportStatus.WaitingToRetry.detail] while the loop is parked. */
        const val WAITING_FOR_NETWORK = "waiting for network"

        private const val TAG = "KargaGateway"

        /** N16: park detail when the host is tailnet-only, a network exists,
         *  but no VPN does — the fact R4e demanded on screen (C1). */
        const val TAILSCALE_APPEARS_OFF = "tailscale appears off"
    }
}
