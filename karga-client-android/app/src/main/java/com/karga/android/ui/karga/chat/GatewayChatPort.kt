package com.karga.android.ui.karga.chat

import com.karga.android.contract.Gateway
import com.karga.android.contract.GatewayFrame
import com.karga.android.contract.GatewayJson
import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.contract.generated.GatewayEventParams
import com.karga.android.contract.generated.GatewayEvents
import com.karga.android.contract.generated.MessageCompletePayload
import com.karga.android.contract.generated.RpcEvent
import com.karga.android.contract.generated.SessionCreateParams
import com.karga.android.contract.generated.SessionListParams
import com.karga.android.contract.generated.ReviewSummaryPayload
import com.karga.android.contract.generated.SlashExecResult
import com.karga.android.contract.generated.CommandsCatalogResult
import com.karga.android.contract.generated.StatusUpdatePayload
import com.karga.android.contract.generated.ToolCompletePayload
import com.karga.android.contract.generated.ToolStartPayload
import com.karga.android.contract.generated.TurnStatus
import kotlinx.serialization.Serializable
import com.karga.android.contract.generated.PromptSubmitStatus
import com.karga.android.contract.generated.SessionResumeParams
import com.karga.android.contract.generated.SessionResumeResult
import com.karga.android.contract.payloadAs
import com.karga.android.contract.resultAs
import com.karga.android.domain.SlashCommands
import com.karga.android.net.AgentPrompt
import com.karga.android.net.ClientStoppedException
import com.karga.android.net.ConnectionLostException
import com.karga.android.net.GatewayClient
import com.karga.android.net.MessageOutbox
import com.karga.android.net.NotConnectedException
import com.karga.android.net.OutboundMessage
import com.karga.android.net.Refusal
import com.karga.android.net.RpcTimeoutException
import com.karga.android.net.SessionStore
import com.karga.android.net.TransportStatus
import com.karga.android.net.SentPicture
import com.karga.android.net.refusal
import com.karga.android.net.refusalIs
import com.karga.android.net.refusalText
import com.karga.android.ui.chat.HermesRestartStatus
import com.karga.android.ui.chat.HermesRestart
import com.karga.android.ui.chat.DeliveryTarget
import com.karga.android.ui.chat.DeliveryChange
import com.karga.android.ui.chat.HeldMessage
import com.karga.android.ui.chat.WaitingMessage
import com.karga.android.ui.chat.message
import com.karga.android.ui.chat.toOutbound
import com.karga.android.ui.chat.turnIds
import com.karga.android.ui.chat.AttachOutcome
import com.karga.android.ui.chat.ChatResync
import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.McpServerRow
import com.karga.android.ui.chat.MemoryStatus
import com.karga.android.ui.chat.SkillGroup
import com.karga.android.ui.chat.ToolsetSummary
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.StagedAttachment
import com.karga.android.ui.chat.SteerResult
import com.karga.android.ui.chat.promptOf
import com.karga.android.ui.chat.ResumedRows
import com.karga.android.ui.chat.resumedRows
import com.karga.android.ui.chat.isNoticeTurn
import com.karga.android.ui.chat.sentAttachments
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.TurnApproval
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TurnQuestion
import com.karga.android.ui.chat.TurnSecret
import com.karga.android.ui.chat.TurnSecretKind
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.chat.OWN_THREAD_RULE
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import com.karga.android.contract.generated.ClarifyQuestion
import com.karga.android.contract.generated.InflightTurn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay

/**
 * The Karga chat transport (todo #110, approvals #113). A send goes to karga-core over the app's gateway client,
 * which relays it to Hermes. It uses the same session and prompt calls as the legacy conversation: `session.create`
 * with source `karga` once, then `prompt.submit` per message. The Karga screens see text deltas, approvals asked
 * during the turn, and then complete.
 *
 * Every failure reaches the screen as an [IOException], so the reply shows as interrupted and the app keeps running.
 * A refusal Hermes answers is read as [Refusal] reads it (BL-07): a chat the server does not hold under the phone's id,
 * or this socket is not attached to, is resumed once and the send is made again in the same chat; a new chat is opened
 * only when the stored chat itself is gone, and a refusal that stands ends the turn as Failed, in Hermes' words.
 */
internal class GatewayChatPort(
    private val clients: StateFlow<GatewayClient?>,
    private val sessions: SessionStore,
    /** What Hermes answers over REST, through karga-core. Null when the app has no server to ask. */
    private val hermes: com.karga.android.net.HermesHttp? = null,
    private val pins: com.karga.android.net.ChatPinsHttp? = null,
    /**
     * Where the re-attach watcher, the answers of cards and the return to the app run, and where its flows are collected
     * by the controller: the chat's one scope (BL-06), so the port's state changes on the controller's thread only.
     */
    private val scope: CoroutineScope,
    /** The pictures sent with a message, kept by the row the server files it under; null keeps none. */
    private val sentPictures: com.karga.android.net.SentImageStore? = null,
    /** The paired server's Hermes profile name (for `profiles.describe` / `profiles.configure`; karga-core aims it at its configured profile). */
    private val profile: () -> String = { "default" },
    /**
     * Bots (karga-dev #15): whether the bot on screen is the server's default bot. karga-core's pin, branch and
     * export route reads and writes the default bot's store only (K68), so another bot's drawer lists its chats over
     * the socket and has no pins, branches or exports.
     */
    private val onDefaultBot: () -> Boolean = { true },
    /**
     * The app back in the foreground (karga #29), as MainActivity.onStart says so through the runtime; null where it
     * never returns. Each emission asks the server about the open chat ([settleOnReturn]).
     */
    returns: Flow<Unit>? = null,
    /**
     * BL-30: whether the chat on screen is now as the server has it, as the port comes to say it on a return
     * ([settleOnReturn]) or on a re-attach ([reattach]): true when it is, or needs nothing; false when it could not be
     * settled. What the screen's speed is measured from ([com.karga.android.ui.chat.PaintTiming.settled]).
     */
    private val settled: (Boolean) -> Unit = {},
    /**
     * BL-06: where a large answer is read and mapped (a resume's rows, the drawer's pages, the model menu), never on
     * the chat's thread. What is decided from an answer is decided back on the caller's thread, and nothing of the
     * router is touched on [compute]. Empty by default, so a test keeps its own scheduler.
     */
    private val compute: CoroutineContext = EmptyCoroutineContext,
    /** Whether the calling thread is the port's own; the event router checks it, as the controller checks its writes. */
    private val onOwnThread: () -> Boolean = { true },
    /**
     * BL-11: where the messages Hermes is not known to have outlive the chat and the app; null keeps none, and a send
     * under an id then only waits for the connection and repeats its frame in this run.
     */
    private val outbox: MessageOutbox? = null,
    /** BL-11: the paired server's host, to tell the entries of one server from another's when one is forgotten. */
    private val server: () -> String = { "" },
) : TypedChatPort {

    /** The ids of the chat on screen, stored and runtime: what waits there is no mark (A4). */
    fun onScreenIds(): Set<String> = setOfNotNull(ownStored.value, openRuntime, runningSession)

    /**
     * The stored id of the chat on screen, once it has one (a new chat has one after its first send): what a question
     * about the chat on screen asks ([beginTurn], [refreshRows], [sendRows]), and what the outbox keys its entries by.
     * Not what the follower follows: that is [openChat].
     */
    private val ownStored = MutableStateFlow<String?>(null)
    val openStoredChat: StateFlow<String?> get() = ownStored


    // declared before the init below: the reconnect watcher it starts may emit here at once
    private val chatResyncs = MutableSharedFlow<ChatResync>(extraBufferCapacity = 4)

    override val resyncs: Flow<ChatResync> = chatResyncs

    init {
        // Hermes detaches a chat whose socket closed and stops its running turn after a 20 s grace window
        // (tui_gateway ws_orphan_reap_grace_s); only session.resume re-attaches it. A reconnect therefore
        // re-attaches the open chat at once, so a network blip or a moment in another app does not kill
        // the reply (V, 2026-11-25: "your messages … kill the mid-run call") nor turn the next message
        // into a new chat.
        scope.launch {
            clients.flatMapLatest { it?.resync ?: kotlinx.coroutines.flow.emptyFlow() }.collect { signal -> reattach(signal) }
        }
        // karga #29: a return to the app with the socket up hears from nobody, so the open chat is asked what the server holds
        if (returns != null) scope.launch { returns.collect { settleOnReturn() } }
    }

    @Volatile private var lastReattach = 0L

    private suspend fun reattach(signal: com.karga.android.net.ResyncSignal) {
        // a restarted backend lost the runtime session and any reply it was running. A reply on screen would otherwise
        // spin forever: say it is not running. BL-03: the stored chat survives that on Hermes 1.0, so the open chat is
        // then re-attached and its rows read as after any reconnect, below (a chat the server no longer has is refused
        // there, and the next prompt opens a new one, BL-07). No replay verdict comes for a restart, so its transcript is read
        if (signal is com.karga.android.net.ResyncSignal.Full) {
            // the numbers start over with the epoch (karga #23)
            passedOn.clear()
            caughtUp = null
            // whatever the router still held as running is gone with the backend
            logTurn()
            endTurn()
            chatResyncs.tryEmit(ChatResync(turns = null, running = false, askedAt = System.nanoTime()))
        } else if (signal !is com.karga.android.net.ResyncSignal.Settled) {
            // BL-10 r2: one signal per connection, once its replays are over. A chat's own Replayed said nothing about the
            // open chat: the first to come was acted on, of whatever chat, so its `truncated` was another chat's (a whole
            // replay of the open chat was read again, and a cut one was trusted)
            return
        }
        // BL-11: a turn found over by the rows read at its start was that socket's. Its end may come again in this
        // connection's replay, before the start of the turn that runs now: routed as any end before a start is, it ends
        // the turn the rows named, and the start that follows asks for its own rows again
        overTurn = false
        // BL-10 r2: an open under way, or one that answered NotConnected and is still wanted, attaches the chat itself:
        // the controller asks again as soon as the connection is up, and that resume attaches the chat. A re-attach
        // here read the transcript a second time on a cold start
        if (openingChat == wanted || awaitingOpen == wanted) return
        // as a return settles it: nothing of the chat before is re-attached while the screen is a new one's ([leaveChat])
        val own = sessions.own()?.takeUnless { leftForNew.value } ?: run { settled(true); return }
        val stored = own.storedSessionId ?: run { settled(true); return }
        val client = clients.value ?: return
        // asked now: a return to the app right after this asks nothing more for [REATTACH_ONCE_MS]
        lastReattach = android.os.SystemClock.elapsedRealtime()
        // karga #23: a whole replay brought everything that happened while no socket was attached, and the router
        // passed it on, so the screen is up to date: the transcript is not read again (V's chat: 553 KB, 16 s, on
        // every return to the app). The answer still re-attaches the chat on the server, and says what runs there
        // and what it waits for. Read before the running turn is named below: this is what the router says runs.
        // BL-10 r2: whole is the open chat's own verdict, on this connection, by its runtime id or its stored id;
        // without one (no watermark, a replay refused, a restarted backend) the transcript is read
        val verdict = (signal as? com.karga.android.net.ResyncSignal.Settled)?.let { it.verdicts[own.runtimeSessionId] ?: it.verdicts[stored] }
        val whole = verdict != null && !verdict.truncated
        val routerRuns = runningTurnId != null || ownRunning
        try {
            val askedAt = System.nanoTime()
            // BL-06: a transcript read here is read with the chat's events held from before the ask and replayed after
            // its rows ([withEventsHeld]). A whole replay that agrees with the router reads none: the screen's turns are
            // left as it left them, and the events held meanwhile follow its answer
            withEventsHeld(scope, client, startsGoThrough = false) { answered ->
                var replayed = false
                // under [settling] from the resume on: a read for the chat on screen that fires as the connection is back
                // waits for this, and asks with the runtime id the server gives the chat now, not with the one it had before
                val resumed = settling.withLock {
                    // BL-08: the transcript is left out only while the screen holds the chat's rows ([rowsDelivered]): a
                    // chat whose open is still waiting, or whose rows never came, is read although the replay is whole
                    val deferred = whole && rowsDelivered
                    // the count is the one at the answer that carries the rows
                    val first = client.sessionResume(
                        SessionResumeParams(sessionId = stored, source = "karga", deferHistory = deferred, omitMessages = deferred),
                        onAnswer = if (deferred) ({}) else answered,
                    )
                    // the router and the server disagree on what runs: the turn's start or its end never reached the
                    // screen, and the transcript has it
                    val kept = deferred && (first.result.running == true) == routerRuns
                    val resumed = if (deferred && !kept) {
                        client.sessionResume(SessionResumeParams(sessionId = stored, source = "karga"), onAnswer = answered)
                    } else {
                        first
                    }
                    if (resumed.result.sessionId != own.runtimeSessionId) {
                        remember(own.copy(runtimeSessionId = resumed.result.sessionId))
                        if (runningSession == own.runtimeSessionId) runningSession = resumed.result.sessionId
                    }
                    openChat.value = stored
                    ownStored.value = openChat.value
                    openRuntime = resumed.result.sessionId
                    // without the transcript the screen's turns are left as the replay left them
                    replayed = deferred && kept
                    resumed
                }
                // the chat is on screen again, as after a return: a turn that runs there is followed, unless a send's flow takes it still
                followWhatRuns()
                // the reply's end may have been sent while no socket was attached: the transcript has it either way
                val running = resumed.result.running == true
                if (running) {
                    nameRunning(resumed.ids)
                } else {
                    endTurn()
                }
                // with the transcript, the rows go to the screen and the stream is placed from their end, as a join places it
                if (replayed) {
                    resyncWith(resumed.result, resumed.ids.takeIf { it.listed }, null, askedAt)
                } else {
                    // BL-04: a turn the router never named is one the screen did not see start: rebuilt from its events where the ring holds them
                    val events = if (running && !routerRuns) eventsOfTurn(client, resumed.result) else null
                    if (events != null) {
                        // as a turn's start: the reasoning's clock begins with the turn
                        resetTurn()
                        heldInRows = -1
                    }
                    sendRows(resumed, askedAt, running, fromStart = events != null)
                    events?.forEach { dispatch(scope, client, it, listening = true) }
                }
                android.util.Log.i(TAG, "reconnect: chat re-attached running=$running messages=${resumed.result.messages.size}")
                settled(true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "reconnect: re-attach failed: ${failure.javaClass.simpleName}")
            settled(false)
        }
    }

    /**
     * The app is back in the foreground (karga #29): the open chat is asked what the server holds now, as a reconnect
     * asks it ([reattach]). The socket can have stayed up the whole while (K53 keeps it warm for three minutes, and a
     * live turn holds it), so no reconnect came to re-attach the chat, and nothing else told the screen what became of
     * the reply it shows: a turn that ended on the server stayed as running on screen: back from a notification
     * tap, the chat sat on "Thinking" under a reply that had ended minutes before, with the composer still the
     * running one.
     *
     * The chat is asked about without its transcript, as a reconnect asks: a small round trip. The transcript is read
     * only when the screen and the server disagree on what runs, so a return to a reply that streams costs nothing
     * more (karga #23: the read was 16 s on a long chat, on every return). A socket that is not up re-attaches the
     * chat when it comes back; a re-attach that just ran (a wake brought the socket up before the activity) asked already.
     */
    private suspend fun settleOnReturn() {
        val client = onlineNow() ?: return
        // an open under way, or one awaited, brings the chat's rows and attaches the chat itself: nothing to settle (BL-10 r2)
        if (openingChat == wanted || awaitingOpen == wanted) return
        val now = android.os.SystemClock.elapsedRealtime()
        // asked already: the re-attach that just ran settled the chat, or is settling it
        if (now - lastReattach < REATTACH_ONCE_MS) return settled(true)
        lastReattach = now
        try {
            // under [settling] for both asks, as an open or a re-attach is: the chat is the current one throughout, and
            // a chat opened meanwhile is settled in its turn, with nothing of this one landing on its record
            settling.withLock {
                val own = sessions.own()?.takeUnless { leftForNew.value } ?: run { settled(true); return }
                val stored = own.storedSessionId ?: run { settled(true); return }
                val askedAt = System.nanoTime()
                val routerRuns = runningTurnId != null || ownRunning
                val first = client.sessionResume(SessionResumeParams(sessionId = stored, source = "karga", deferHistory = true, omitMessages = true))
                rememberRuntime(first)
                // as a re-attach: a turn that runs in the chat on screen is followed, unless a send's flow takes it still
                followWhatRuns()
                val serverRuns = first.result.running == true
                // nothing runs anywhere, and the screen holds the chat's rows: there is nothing to settle. Without
                // them (BL-08: an open still waiting, or one that was refused) the transcript is read for what it holds
                if (!routerRuns && !serverRuns && rowsDelivered) {
                    android.util.Log.i(TAG, "return: chat asked, nothing runs")
                    settled(true)
                    return
                }
                // the reply on screen is the one the server streams: it is left to its stream. A turn of another device whose
                // prompt the router never learned is not trusted to be the same one: the rows say which it is
                val shown = runningPrompt
                // BL-11: by identity where the answer names the turn that runs (the id its prompt went out under), else by text
                val startedId = first.ids.started?.inputId
                val sameTurn = routerRuns && serverRuns && when {
                    noticeRunning -> true
                    startedId != null && runningSentAs != null -> startedId == runningSentAs
                    // the bot's own turn over the turn before: its record's prompt is no prompt to compare
                    shown != null -> isSamePrompt(first.result.inflight?.user, shown)
                    ownRunning -> true
                    else -> false
                }
                if (sameTurn && rowsDelivered) {
                    resyncWith(first.result, first.ids.takeIf { it.listed }, null, askedAt)
                    android.util.Log.i(TAG, "return: chat asked, the reply on screen runs on")
                    settled(true)
                    return
                }
                // the screen shows a turn the server is not running, or the server runs one the screen never saw start: the
                // transcript is the truth about both. BL-06: read with the events held, for its pieces that stream meanwhile
                // are in no row (withEventsHeld)
                withEventsHeld(scope, client, startsGoThrough = false) { answered ->
                    val resumed = client.sessionResume(SessionResumeParams(sessionId = stored, source = "karga"), onAnswer = answered)
                    rememberRuntime(resumed)
                    if (resumed.result.running == true) {
                        nameRunning(resumed.ids)
                        noteRunning(resumed.result.inflight)
                    } else {
                        logTurn()
                        endTurn()
                    }
                    // BL-04: a turn the router never named is one the screen did not see start: rebuilt from its events where the ring holds them
                    val events = if (resumed.result.running == true && !routerRuns) eventsOfTurn(client, resumed.result) else null
                    if (events != null) {
                        // as a turn's start: the reasoning's clock begins with the turn
                        resetTurn()
                        heldInRows = -1
                    }
                    sendRows(resumed, askedAt, running = resumed.result.running == true, fromStart = events != null)
                    events?.forEach { dispatch(scope, client, it, listening = true) }
                    android.util.Log.i(TAG, "return: chat settled running=${resumed.result.running == true} messages=${resumed.result.messages.size}")
                }
                settled(true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "return: chat not settled: ${failure.javaClass.simpleName}")
            settled(false)
        }
    }

    /** Approvals still waiting for an answer, by request id. An answer that is delivered removes its entry. */
    private val approvals = ConcurrentHashMap<String, AgentPrompt.Approval>()

    /** Questions still waiting for an answer, by request id. */
    private val questions = ConcurrentHashMap<String, AgentPrompt.Clarify>()

    /** Clarify sets (several questions in one request) by request id: asked one at a time, each answer a `clarify.lock`. */
    private val clarifySets = ConcurrentHashMap<String, ClarifySequence>()

    /** The open turn's channel, where the next question of a set takes the card's place. Set for the life of `send`'s flow. */
    @Volatile
    private var turnChannel: SendChannel<TypedChatUpdate>? = null

    /** Secrets and passwords still waiting for an answer, by request id (F13). */
    private val secrets = ConcurrentHashMap<String, AgentPrompt.Active>()

    // One content-free timing line per turn (VxTurn), to tell network from model time when a reply feels slow.
    @Volatile private var turnStarted = 0L
    @Volatile private var sessionReadyAt = 0L
    @Volatile private var firstEventAt = 0L
    @Volatile private var firstTokenAt = 0L

    private fun markEvent(token: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (firstEventAt == 0L) firstEventAt = now
        if (token && firstTokenAt == 0L) firstTokenAt = now
    }

    private fun logTurn() {
        if (turnStarted == 0L) return
        val now = android.os.SystemClock.elapsedRealtime()
        fun since(t: Long) = if (t == 0L) "-" else "${t - turnStarted}ms"
        android.util.Log.i("VxTurn", "session=${since(sessionReadyAt)} first_event=${since(firstEventAt)} first_token=${since(firstTokenAt)} done=${now - turnStarted}ms")
        turnStarted = 0L
    }

    /** The session of the reply in progress, so Stop can ask Hermes to stop it. */
    @Volatile
    private var runningSession: String? = null

    override fun send(text: String): Flow<TypedChatUpdate> = send(text, emptyList())

    override fun send(text: String, pictures: List<SentPicture>): Flow<TypedChatUpdate> = under(text, pictures, null, emptyList())

    override fun send(text: String, pictures: List<SentPicture>, id: String): Flow<TypedChatUpdate> = under(text, pictures, id, emptyList())

    override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> = under(text, pictures, id, staged)

    /**
     * [send] under the message's own [id] (BL-11) with [staged], what was staged with it (BL-12). On a session authority (Hermes 1.0 through a karga-core that passes
     * ids) the frame goes out under that `submission_id`, and a submit that could not go out, or whose answer was lost,
     * is not a failure: the port waits for the connection for as long as the turn is wanted, and submits the same frame
     * again under the same id, which Hermes answers with the same admission. [TypedChatUpdate.Unsent] says the message
     * waits for the connection, [TypedChatUpdate.Admitted] that Hermes has it. An admission that says the turn is over
     * ends the send with the rows, read once. Without an id, or on the older wire, a send is as it was: the frame is
     * parked by the client while offline, and a lost answer ends the turn as interrupted. The send itself is
     * [SendUnderId], which this flow builds, runs and cleans up after.
     */
    private fun under(text: String, pictures: List<SentPicture>, id: String?, staged: List<StagedAttachment>): Flow<TypedChatUpdate> = channelFlow {
        turnChannel = this
        // the send is a class of its own, in small functions: as one flow body, its loop, handlers and end were laid out
        // again for each of its suspension points, one state machine past what ART compiles (scripts/qa-karga-dex.py)
        val sending = SendUnderId(text, pictures, id, staged, this)
        try {
            if (sending.run()) awaitClose { }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            throw failure
        } catch (failure: Exception) {
            throw IOException(failure.message ?: "The prompt failed.", failure)
        } finally {
            sending.done()
        }
    }

    /**
     * One send under its message's id ([under]): a class of its own, its state in fields and its steps in small suspend
     * functions, living as long as the send's flow. Inner, to reach the port's state of the turn as the flow body did.
     */
    private inner class SendUnderId(
        private val text: String,
        private val pictures: List<SentPicture>,
        private val id: String?,
        private val staged: List<StagedAttachment>,
        private val scope: ProducerScope<TypedChatUpdate>,
    ) {
        /** BL-11: the id the frame goes out under. The message keeps it through every retry; only one that goes into a new chat, because the one it was typed in is gone, gets another. */
        private var submission = id

        /** BL-11: the id this send is under, for when its flow ends. */
        private var mine = id

        /** BL-11: a submit under an id is sent again when its answer was lost, and is safe to send again for that reason. */
        private var repeated = false

        /** BL-11: a submit of this run that lost its answer: the socket can say Online for a moment after it failed. */
        private var failed = false

        /** BL-12: the message's pictures that are on the server, named by its submit; a path Hermes no longer has asks for the bytes once more ([uploadAgain]), and the list is the new one's from then on. */
        private var up = staged.filter { it.onServer }

        /** BL-12: the message's pictures whose bytes are on the phone and are not up (added with no connection, behind a reply, brought back by a restart): they go up inside this send, on every attempt, right before the submit that names them. */
        private val held = staged.filter { it.held != null && !it.onServer }

        /** BL-12: what this send put on a session of the older wire, each with its session: the next prompt there would take whatever the session holds, so it comes off first if this message's own prompt did not go out. */
        private val queued = mutableListOf<Pair<String, String>>()

        /** BL-12: whether the older wire's prompt took everything the session held, this send's pictures among them. */
        private var submitted = false
        private var reuploaded = false

        /** BL-12: whether the message moved to another chat than the one its pictures went up in. */
        private var replaced = false

        /** BL-12: whether its pictures are gone from the server with no bytes left to put them up again, so its tiles say to attach them again. */
        private var picturesGone = false

        /** What follows the session of the attempt under way: its events, and the requests it brings. */
        private var jobs = emptyList<Job>()

        /**
         * The send, from its first attempt to its end. True when the prompt is taken and the turn's events are still to
         * come to the flow, which then waits for its close; false when the send ended in here.
         */
        suspend fun run(): Boolean {
            submissionId = id
            // BL-11: a submit under an id is sent again when its answer was lost, and is safe to send again for that reason
            repeated = id != null && outbox?.of(chatKey())?.any { it.id == id && it.state == OutboundMessage.State.Sent } == true
            lastSubmitted = text
            turnStarted = android.os.SystemClock.elapsedRealtime()
            firstEventAt = 0L
            firstTokenAt = 0L
            while (true) {
                val live = awaitConnection()
                val ids = submission != null && live.isSessionAuthority
                if (repeated && !ids) {
                    // BL-11: the older wire cannot tell a repeat from a new message. As before, nothing is sent again on
                    // its own: the entry leaves, and the turn is the person's to Retry, as a message of that wire
                    submission?.let { dropEntry(it) }
                    turnChannel = null
                    scope.close()
                    return false
                }
                try {
                    return !attempt(live, ids)
                } catch (picture: PictureRefused) {
                    // BL-12: the server would not take a picture as its message's send put it up: nothing goes out for the message
                    endRefused(picture.name)
                    return false
                } catch (refused: RpcException) {
                    if (!recover(live, refused, ids)) return false
                    return true
                } catch (lost: Exception) {
                    // BL-11: under an id, a frame that could not go out or whose answer was lost goes again under the same
                    // id once the connection is back; Hermes answers it with the same admission. Without one, as before
                    if (!ids || !lost.lostAnswer()) throw lost
                    jobs.forEach { it.cancel() }
                    repeated = true
                    failed = true
                    // BL-12: the attempt was lost whole, bytes or answer: the next socket gets its own
                    reuploaded = false
                }
            }
        }

        /**
         * BL-11: the client to send on. Under an id the connection is waited for as long as the turn is wanted, and the
         * screen hears that the message waits for it; without one there is none to wait for, as before.
         */
        private suspend fun awaitConnection(): GatewayClient {
            if (id == null) return clients.value ?: throw IOException("This phone is not connected to the Karga server yet.")
            // BL-11: a socket that just dropped can say Online for a moment yet: never a spin on a submit refused at once
            if (failed && onlineNow() != null) delay(REASK_MS)
            // BL-11: the connection is waited for as long as the turn is wanted
            if (onlineNow() == null) scope.send(TypedChatUpdate.Unsent)
            return awaitOnlineUnchecked() ?: throw IOException("This phone is not connected to the Karga server yet.")
        }

        /**
         * One attempt on [live], a session authority or the older wire ([ids]): the chat's session is opened and followed,
         * the message's pictures are put up, and its prompt is submitted, until the server takes it. True when the
         * admission says the turn is over already: the rows are read once, and this send ends with them. What the attempt
         * cannot see to itself is thrown for [run]: a picture the server would not take, a refusal, a lost answer.
         */
        private suspend fun attempt(live: GatewayClient, ids: Boolean): Boolean {
            val sessionId = openSession(live)
            // BL-12: on the older wire, what a send before left on this session without its prompt comes off now
            if (!ids) takeOffLeft(live, sessionId)
            picturesFor(live, sessionId, ids, newChat = false)
            val over = try {
                submitUntilTaken(sessionId) { submit(live, it, ids) }
            } catch (refused: RpcException) {
                // BL-12: Hermes refuses a submit that names pictures it cannot take as `invalid_params`, a path it no
                // longer has and an empty list alike, and says nothing that tells them apart (`admit_attachments`).
                // The bytes go up once more and the message goes again under its id with the new paths: a repeat
                // with the same bytes is the same admission, whatever the paths. Only then, and once: any other
                // refusal, or a second one, is the turn's end as before. A picture with no bytes left (a message
                // that came back from the outbox) cannot go up again, and the refusal stands
                if (!ids || up.isEmpty() || reuploaded || !refused.refusalIs("invalid_params")) throw refused
                reuploaded = true
                up = uploadAgain(live, sessionId, up) ?: picturesGoneAs(refused)
                submitUntilTaken(sessionId) { submit(live, it, ids) }
            }
            if (over) endedBeforeUs(live)
            return over
        }

        /** Opens the chat's session on [live] and follows it: from here its events, and the requests it brings, are this send's. */
        private suspend fun openSession(live: GatewayClient): String {
            val sessionId = sessionFor(live)
            sessionReadyAt = android.os.SystemClock.elapsedRealtime()
            runningSession = sessionId
            jobs = scope.subscribe(live, sessionId)
            return sessionId
        }

        /**
         * BL-12: the pictures the submit of this attempt names, [up]. Into a new chat ([newChat]), which may be another
         * bot's and holds nothing of the old one's pictures (the folder is the bot's own), the message's pictures that
         * were on the server go up again there, each from its bytes; the ones whose bytes are on the phone and are not up
         * go up on every attempt, right before the submit that names them. A picture with no bytes left ends the message
         * as one nothing can be sent for.
         */
        private suspend fun picturesFor(live: GatewayClient, sessionId: String, ids: Boolean, newChat: Boolean) {
            var onServer = staged.filter { it.onServer }
            if (newChat && ids && onServer.isNotEmpty()) onServer = uploadAgain(live, sessionId, onServer) ?: picturesGoneAs(RpcException(0, PICTURES_NOT_ATTACHED))
            // BL-12: the pictures that are not up go up now, right before the submit that names them
            if (held.isNotEmpty()) up = onServer + putUp(live, sessionId, held, ids, queued) else if (newChat && ids) up = onServer
        }

        /** BL-12: a picture of the message has no bytes left to go up again: nothing can go up for it, and [refused] stands, with its tiles saying to attach them again. */
        private fun picturesGoneAs(refused: RpcException): Nothing {
            picturesGone = true
            throw refused
        }

        /**
         * BL-07: [refused] says the server does not hold the chat under the id the phone has, or this socket is not attached
         * to it. The stored chat is resumed once, and the message goes again under the runtime id the server gives it: the
         * same chat, so the bot knows what was said before. Before, any 4001 was read as "the session is gone": the chat
         * was forgotten and the message sent into a new one. A server that cannot answer now, asked as often as it is
         * asked again ([submitUntilTaken]), and a refusal that stands end the turn as Failed, in Hermes' own words.
         * False when this send ended in here, true when the message went from the session recovered to.
         */
        private suspend fun recover(live: GatewayClient, refused: RpcException, ids: Boolean): Boolean {
            // a server that cannot answer now, asked as often as it is asked again, and a refusal that stands:
            // the turn ends as Failed, in Hermes' own words
            if (refused.refusal() == Refusal.TryLater || refused.refusal() == Refusal.Refused) {
                endFailed(refused)
                return false
            }
            jobs.forEach { it.cancel() }
            val sessionId = try {
                recoverStaleSession(live)
            } catch (resume: RpcException) {
                // only a resume that says the chat itself is gone opens a new one (its record is forgotten with it,
                // recoverStaleSession), and the screen says so in a line; any other refusal of the resume ends the turn
                if (resume.refusal() != Refusal.Gone) {
                    endFailed(resume)
                    return false
                }
                intoNewChat(live)
            }
            runningSession = sessionId
            jobs = scope.subscribe(live, sessionId)
            try {
                picturesFor(live, sessionId, ids, newChat = replaced)
                val again = submitUntilTaken(sessionId) { submit(live, it, ids) }
                if (again) {
                    endedBeforeUs(live)
                    return false
                }
            } catch (picture: PictureRefused) {
                endRefused(picture.name)
                return false
            } catch (again: RpcException) {
                // sent again, once: whatever the server says now stands
                endFailed(again)
                return false
            }
            return true
        }

        /**
         * BL-11: a message that goes into a new chat, because the one it was typed in is gone, is a new message there: it
         * has a new id, since the old one belongs to a chat the server no longer holds, and the screen says so in a line.
         * The new chat's session on [live].
         */
        private suspend fun intoNewChat(live: GatewayClient): String {
            scope.send(TypedChatUpdate.ComposerNote(KargaChatCopy.CHAT_GONE_NEW_CHAT))
            replaced = true
            submission?.let { dropEntry(it) }
            submission = submission?.let { newSubmissionId() }
            submissionId = submission
            mine = submission
            repeated = false
            submission?.let { scope.send(TypedChatUpdate.Resent(it)) }
            return sessionFor(live)
        }

        /** Ends the turn as Failed, in Hermes' own words: the screen reads that, not the Stop of an interrupted reply. */
        private suspend fun endFailed(reason: String) {
            jobs.forEach { it.cancel() }
            turnChannel = null
            submission?.let { dropEntry(it) }
            scope.send(TypedChatUpdate.Failed(reason, picturesGone))
            scope.close()
        }

        private suspend fun endFailed(refused: RpcException) = endFailed(refused.refusalText())

        /** BL-12: the server would not take the picture [name] as this send put it up: the message is the composer's again, and its entry leaves. */
        private suspend fun endRefused(name: String) {
            jobs.forEach { it.cancel() }
            turnChannel = null
            submission?.let { dropEntry(it) }
            scope.send(TypedChatUpdate.PicturesRefused(name))
            scope.close()
        }

        /**
         * Submits the phone's prompt on [sessionId]. Under [submission], on a session authority ([ids]), the frame
         * goes out under that id and is never parked ([GatewayClient.submitPrompt]): its entry says Sent before it
         * goes, and leaves when Hermes says it has the message. BL-12: there it names exactly [up], the message's own
         * pictures, and no key when it has none (Hermes refuses an empty list); on the older wire the server hands
         * whatever was staged to the next prompt, and pictures staged on another session are attached to this one
         * first, as before. True when the admission says the turn is over already: the rows are read once, and this
         * send ends with them.
         */
        private suspend fun submit(client: GatewayClient, sessionId: String, ids: Boolean): Boolean {
            submitting = text
            val key = submission
            val admitted = try {
                // karga-dev #21, the older wire: pictures this phone staged on another session are attached to this one before the prompt goes
                if (!ids) restage(client, sessionId)
                if (key != null) {
                    // BL-11: the entry says the frame is about to go out, as Sent: it went out, and no answer is known yet
                    if (outbox?.sent(key, text) != true) keep(key, text, OutboundMessage.State.Sent)
                    if (ids) client.submitPrompt(sessionId, text, key, attachments = up.map { Gateway.Attachment(it.path!!, it.mime!!) })
                    else Gateway.PromptAdmission(client.promptSubmit(sessionId, text), null)
                } else {
                    Gateway.PromptAdmission(client.promptSubmit(sessionId, text), null)
                }
            } catch (failure: Throwable) {
                submitting = null
                throw failure
            }
            // BL-12: on the older wire the prompt took everything the session held, this send's pictures among them
            if (!ids) submitted = true
            // BL-11: what the answer says of the next start is set here, in the same step as the answer and before
            // anything suspends (the entry's leaving, a read of the rows, the word to the screen): the turn's start
            // comes in between, and a start that finds none of this, nor the prompt being submitted, is taken for
            // another device's and asked about in a chat. Not for an admission that is over: its turn is long gone
            val started = admitted.started || admitted.result.status == PromptSubmitStatus.STREAMING
            if (!admitted.over) {
                // M2.0: what the server did with the prompt says whose the turn that starts next is. Only while no
                // start came before the answer: a start that beat the ack was decided by the rows (beginTurn), and the
                // flag must not stay for another device's later turn
                ownStartsNext = started && runningTurnId == null
                ownQueuedPrompt = text.takeIf { admitted.result.status == PromptSubmitStatus.QUEUED || admitted.result.status == PromptSubmitStatus.REDIRECTED }
                ownFollowsRunning = admitted.result.status == PromptSubmitStatus.STEERED
            }
            submitting = null
            if (key != null) dropEntry(key)
            // the prompt took every picture this phone had staged: the older wire's queue is the server's
            if (!ids) stagedPictures.clear()
            if (admitted.over) {
                // BL-11: the turn is over (it ran and ended, or was lost with a restart): the rows are the truth about it.
                // Hermes' word is the screen's first, so that the message is its own from here: the rows may end the turn
                // by its text again, and one in no row ends as interrupted, with a Retry that is a new message (the same
                // id would be answered unknown for good)
                if (ids && key != null) scope.send(TypedChatUpdate.Admitted(key))
                return true
            }
            if (repeated && started && runningTurnId == null) {
                // BL-11: the turn started while this phone was away. The re-attach may have read the rows before it
                // did: read once more; a turn they show running is the phone's own from here
                when (refreshRows(scope, client)) {
                    true -> {
                        if (runningTurnId == null) rowsNamedRunning = true
                        runningTurnId = runningTurnId ?: JOINED_TURN_ID
                        // the word was for that turn, and must not stay for a start that comes after it (another device's)
                        ownStartsNext = false
                    }
                    // BL-11: the rows say nothing runs: the turn ran and ended before them (its events are held behind the
                    // re-attach, or went to a socket that is gone). As for an admission that is over, Hermes' word is
                    // the screen's first and the rows are the truth about it: this send ends with them
                    false -> {
                        if (ids && key != null) scope.send(TypedChatUpdate.Admitted(key))
                        return true
                    }
                    // not read: the turn is left to its start, as a first send's is
                    null -> Unit
                }
            }
            // BL-11: the rows said whose turn runs, by the id of its admission; where they named another, this
            // message's is not the one they named, whatever its text
            val namedOurs = runningSentAs == null || runningSentAs == key
            if (repeated && started && !ownRunning && runningTurnId != null && namedOurs) {
                // BL-11: the turn runs already, and was shown from the rows as one not started here. It is the
                // phone's own: one turn on screen, and its stream goes on to this send
                ownRunning = true
                runningSentAs = key
                noticeRunning = false
                runningPrompt = lastSubmitted
            }
            // BL-11: the screen is told Hermes has the message, after the rows named the turn it goes on to
            if (ids && key != null) scope.send(TypedChatUpdate.Admitted(key))
            // BL-12: an answer that names the row keeps the pictures with it; Hermes 1.0's names none, on a `queued`
            // admission as on a `started` one (its `AdmissionReceipt` has no such field), so the pictures wait by
            // the id the message went out under, and the rows that hold the message file them ([filePictures])
            if (admitted.result.userRowId != null) keepPictures(admitted.result.userRowId, pictures)
            else if (key != null && pictures.isNotEmpty()) {
                while (unfiledPictures.size >= UNFILED_PICTURES) unfiledPictures.remove(unfiledPictures.keys.first())
                unfiledPictures[key] = pictures
            }
            return false
        }

        /** BL-11: a turn that is over is the rows': read once, shown, and this send's flow ends with them. */
        private suspend fun endedBeforeUs(client: GatewayClient) {
            jobs.forEach { it.cancel() }
            endTurn()
            if (refreshRows(scope, client) == true) {
                rowsNamedRunning = true
                runningTurnId = JOINED_TURN_ID
            }
            turnChannel = null
            scope.close()
        }
        /**
         * The flow's end, however it came (the prompt taken, the turn over, the send cancelled, a failure): nothing of
         * this send stays behind in the port.
         */
        fun done() {
            // BL-11: no send of this id is under way any more; a later one under another id is left alone
            if (submissionId == mine) submissionId = null
            // BL-11: a send cancelled before its close (Stop, Edit on the message that waits, another chat opened over
            // it) leaves no channel behind for the next turn's start to speak into, and no flag saying the next start
            // is this send's own
            if (turnChannel === scope) {
                turnChannel = null
                ownStartsNext = false
            }
            jobs.forEach { it.cancel() }
            // BL-12: the pictures this send put on a session of the older wire and never submitted are remembered here
            leftBehind(submitted, queued)
        }
    }

    /**
     * BL-12: at a send's end, on the older wire, the pictures it put on a session that its prompt never took (stopped,
     * edited, the chat left, the answer lost before the prompt went out) would go with the next prompt there: they are
     * remembered to come off before it ([takeOffLeft]), and no prompt stages them on another session again.
     */
    private fun leftBehind(submitted: Boolean, queued: List<Pair<String, String>>) {
        if (submitted || queued.isEmpty()) return
        queued.forEach { (session, path) ->
            val on = leftOn.getOrPut(session) { mutableListOf() }
            if (path !in on) on += path
            stagedPictures.remove(path)
        }
    }

    /** Whether [this] is a call's answer lost with the connection: the frame may or may not have reached Hermes. */
    private fun Exception.lostAnswer(): Boolean =
        this is NotConnectedException || this is ConnectionLostException || this is RpcTimeoutException || this is ClientStoppedException

    /** BL-12: the server would not take a picture as its message's send put it up; [name] is the picture's. */
    private class PictureRefused(val name: String) : Exception(name)

    /**
     * BL-12: the message's pictures whose bytes are on the phone go up now, inside its send, right before the submit that
     * names them. On the wire of ids the server keeps each for the message that names it. On the older wire it queues each
     * on the session for the next prompt, as [attach] does, and it is [stagedPictures]' from here, for the cross and for
     * a prompt on another session; each goes to [queued], with its session, for the send's end. A lost connection is
     * thrown as it came, for the send to do both again.
     * @throws PictureRefused the server would not take a picture (too large, not a picture, or its file is gone)
     */
    private suspend fun putUp(client: GatewayClient, sessionId: String, held: List<StagedAttachment>, ids: Boolean, queued: MutableList<Pair<String, String>>): List<StagedAttachment> = held.map { item ->
        val bytes = item.held?.bytes() ?: throw PictureRefused(item.attachment.name)
        val again = try {
            // BL-12: on the older wire an upload cut before its answer would leave a picture on the session that no path
            // names, for the next prompt to take: it is waited for instead, to its answer or the connection's end, even
            // when the send is cancelled, so that it can be taken off. On the wire of ids an unnamed picture is no message's
            if (ids) client.imageAttachBytes(sessionId, bytes, item.attachment.name)
            else withContext(NonCancellable) { client.imageAttachBytes(sessionId, bytes, item.attachment.name) }
        } catch (refused: RpcException) {
            when (refused.refusal()) {
                Refusal.Gone, Refusal.AttachFirst -> throw refused
                else -> throw PictureRefused(item.attachment.name)
            }
        }
        if (!again.attached || again.path == null || (ids && again.mime == null)) throw PictureRefused(item.attachment.name)
        if (!ids) {
            stagedPictures[again.path] = StagedPicture(sessionId, item.attachment.name, bytes)
            queued += sessionId to again.path
        }
        // BL-12: a send cancelled while it waited for that answer (Stop, Edit, the chat left) ends here, its picture remembered
        // above: nothing of it goes out, in particular no prompt that would have taken the picture
        currentCoroutineContext().ensureActive()
        item.copy(path = again.path, mime = again.mime)
    }

    /** BL-12: by session of the older wire, the pictures sends put on it whose prompt never went out: they come off before the next prompt there. */
    private val leftOn = HashMap<String, MutableList<String>>()

    /**
     * BL-12: the pictures sends before put on [sessionId] and never submitted come off it now, before this send's prompt
     * would take them. A word of the server's that says no is logged and stands (a session it dropped lost them anyway);
     * a connection lost meanwhile keeps them here to come off another time, and ends this send as a lost answer does.
     */
    private suspend fun takeOffLeft(client: GatewayClient, sessionId: String) {
        val left = leftOn.remove(sessionId).orEmpty()
        left.forEachIndexed { index, path ->
            try {
                val response = client.request("image.detach", buildJsonObject {
                    put("session_id", sessionId)
                    put("path", path)
                })
                response.frame.error?.let { android.util.Log.w(TAG, "detach: a picture left on the session did not come off: ${it.code} ${it.message}") }
                stagedPictures.remove(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (lost: Exception) {
                if (!lost.lostAnswer()) throw lost
                leftOn[sessionId] = (left.drop(index) + (leftOn[sessionId].orEmpty())).toMutableList()
                throw lost
            }
        }
    }

    // ── the outbox (BL-11) ───────────────────────────────────────────────

    /**
     * BL-11: the chat an open is under way for, as the outbox keys it: known from the moment the screen asks for the
     * chat (the id it gives, or the record's for a launch's restore), before the open lands, so that a message sent
     * while the chat loads is kept for it at once. Null once the chat is the port's own, or the open was given up.
     */
    private val openingKey = MutableStateFlow<String?>(null)

    /**
     * The outbox's key of the chat on screen: the one being opened, else the port's own stored id, else the new chat's
     * of the bot on screen. That key is `new:` for the default bot and `new:<name>` for another, the same before the
     * roster is known (when the bot's name is the gateway's profile) and after it.
     */
    private fun chatKey(): String = openingKey.value ?: ownStored.value ?: newChatKey()

    private fun newChatKey(): String = OutboundMessage.newChat(profile().takeUnless { onDefaultBot() })

    private fun newSubmissionId(): String = java.util.UUID.randomUUID().toString()

    private suspend fun keep(id: String, wire: String, state: OutboundMessage.State) {
        outbox?.put(OutboundMessage(id = id, chat = chatKey(), server = server(), bot = profile(), wire = wire, shown = wire, state = state, created = System.currentTimeMillis()))
    }

    private suspend fun dropEntry(id: String) {
        outbox?.remove(id)
    }

    override suspend fun keep(message: WaitingMessage) {
        // BL-12: the bytes a waiting picture still holds are the outbox's too, in a file of its own
        outbox?.put(message.toOutbound(chatKey(), server(), profile()), message.staged.map { it.held })
    }

    override suspend fun drop(id: String) = dropEntry(id)

    override suspend fun held(): List<HeldMessage> {
        // BL-12: only the wire of ids sends a message again with the pictures it names; on the older wire they are marked to be attached again
        val namesPictures = repeatsUnderId() != false
        // BL-12: a picture's bytes are read from the outbox's folder when they are needed, never by this read
        return outbox?.of(chatKey()).orEmpty().map { HeldMessage(it.message(namesPictures) { outbox?.bytes(it) }, it.state == OutboundMessage.State.Sent) }
    }

    /** The port's own chat as the server knows it, by its stored id; null for a new chat nothing was sent into, and after it is left. */
    override fun storedChat(): String? = ownStored.value

    /** BL-24: the same chat as a flow, for the chat list's mark: one truth with [storedChat]. */
    override val storedChatFlow: StateFlow<String?> get() = ownStored

    /**
     * The client's word from its last `gateway.ready`: a client that is waiting to reconnect still knows its wire, so
     * a Retry on the older wire is a new message at once, and goes when the socket is back, as before BL-11.
     */
    override fun repeatsUnderId(): Boolean? = clients.value?.isSessionAuthority

    /**
     * Listens for this session's requests and, while the open chat has no watcher (M2.0), for its events. It starts
     * before the prompt goes out, so the first delta or approval is not missed. While [watch] follows the chat, its one
     * router covers every turn of the chat, the phone's own included, and these collectors stay out of its way. An event
     * that comes again after a reconnect is known here by the same numbers as there ([passedOnAlready], BL-61).
     */
    private fun ProducerScope<TypedChatUpdate>.subscribe(client: GatewayClient, sessionId: String): List<Job> {
        fun isThisTurn(id: String?): Boolean = id != null && (id == sessionId || id == runningSession)
        val events = launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.filter { isThisTurn(it.frame.params.sessionId) }.collect { if (!routerRunning && !passedOnAlready(it)) route(this, client, it) }
        }
        val asks = launch(start = CoroutineStart.UNDISPATCHED) {
            client.prompts.collect { if (!routerRunning && isThisTurn(promptSession(it))) routePrompt(it) }
        }
        // a request Hermes withdrew (its wait timed out, or it was answered elsewhere) leaves the turn: its card can no
        // longer be answered (V, 2026-11-26: a clarify that timed out stayed up, and answering it crashed the app)
        val withdrawn = launch(start = CoroutineStart.UNDISPATCHED) {
            client.prompts.collect { if (it is AgentPrompt.Cancelled && !routerRunning) withdraw(it.srqId) }
        }
        return listOf(events, asks, withdrawn)
    }

    /**
     * Submits the phone's prompt on [id] until the server takes it or says something final (BL-07). A refusal that says
     * the server cannot answer now is asked again, the same send, after 2 s, 4 s and 8 s: the turn keeps its working
     * line meanwhile, and the fourth refusal stands. Any other refusal is thrown at once. Only a refusal Hermes answered
     * is ever sent again here: a submit whose answer was lost may have been admitted, and is repeated only under its id
     * (BL-11), by the send itself. Returns what [submit] says of the turn being over already.
     */
    private suspend fun submitUntilTaken(id: String, submit: suspend (String) -> Boolean): Boolean {
        for (wait in RETRY_WAITS_MS) {
            try {
                return submit(id)
            } catch (refused: RpcException) {
                if (refused.refusal() != Refusal.TryLater) throw refused
                delay(wait)
            }
        }
        return submit(id)
    }

    // ── the open chat's running turn (M2.0) ──────────────────────────────
    // A chat is one stream of turns on the server, whoever starts them. The port names the turn that runs right now
    // and whose it is, and every event and request goes to the screen of that turn: the phone's own send, or the
    // watcher, which shows another device's turn from the server's rows (no event carries its prompt text, M0's F-B).

    /**
     * The stored id of the chat the follower follows ([followChat]): the one an open or a re-attach settled on. It is
     * not the chat on screen: from New chat none is followed until a chat is opened again or named as the phone's own,
     * and a chat a message creates is not set on it. Questions about the chat on screen ask [ownStored].
     */
    private val openChat = MutableStateFlow<String?>(null)

    /** The open chat's runtime id on the server; a reconnect can give it another one. */
    @Volatile
    private var openRuntime: String? = null

    /**
     * Held while the chat on screen is settled on the server: opened from the list ([openChat]), restored by a launch
     * ([history]) or re-attached after a reconnect ([reattach]). Until that is done the session it has there is not
     * known, and the record still names the chat that was on screen before. A call that speaks for the chat on screen therefore takes its session through
     * [settledSession], and never asks for the chat before (karga-dev #27: a stored chat's own level was read as the
     * bot's default, because the read fired as the chat opened and went out without the chat's session).
     */
    private val settling = Mutex()

    /**
     * True from [leaveChat] until a chat is the current one again ([remember]). The screen has left its chat for a
     * new one, and until [forgetSession] has cleared the last chat's record a read would still find it (karga-dev #27:
     * a new chat read the chat before's level). No chat is current meanwhile, so nothing is asked or sent for one.
     */
    private val leftForNew = MutableStateFlow(false)

    /**
     * Counted at the start of every open ([openChat], [history]) and at every leaving of a chat ([leaveChat],
     * [forgetSession]): the wanted open of the moment. A resume's answer makes its chat the current one only while the
     * open that asked for it is still the wanted one, compared under [settling] once the answer is in (BL-10): two chats
     * opened quickly left the port on the slower one's, and the screen on the other. An answer that lost writes nothing.
     */
    private var wanted = 0L

    /**
     * Whether the screen holds the open chat's rows (BL-08): set as an open or a re-attach reads them, or as the phone
     * starts a chat of its own, and cleared when the screen leaves its chat. A reconnect that missed nothing, and a
     * return to the app, ask for the chat without its transcript only while this is set. Before, one whole replay was
     * taken for a screen that was up to date, and a chat whose open was still waiting, or was refused, stayed blank.
     */
    private var rowsDelivered = false

    /**
     * BL-10 r2: the open that is reading its chat now ([settleChat] is under way), and the wanted open that answered
     * [ChatOpen.NotConnected] and waits for the connection (-1: none; the count of an open starts at 1). Either attaches the chat itself, the second once
     * the controller asks again as the connection is up, so a re-attach leaves the chat alone meanwhile: it would read
     * the transcript a second time. The waiting number goes stale as [wanted] moves on: another open, a new chat, a forget.
     */
    @Volatile
    private var openingChat = -1L

    @Volatile
    private var awaitingOpen = -1L

    /** The watcher's channel, open while the chat is followed; the router runs while it is. */
    @Volatile
    private var watchChannel: SendChannel<TypedChatUpdate>? = null

    /** Whether [watch]'s router is running: the phone's own sends then leave the events to it. */
    @Volatile
    private var routerRunning = false

    /** The turn running right now, by the id its `message.start` carried, or [JOINED_TURN_ID] for one the phone joined. */
    @Volatile
    private var runningTurnId: String? = null

    /** The running turn is this phone's own send. */
    private var ownRunning = false

    /**
     * BL-11: the running turn was named by rows (a join, a read after a repeat's answer, a return to the app) and its
     * `message.start` has not been seen since. Hermes runs one turn at a time in a session and sends its events in
     * order, and rows that say a turn runs were read before its complete was sent: so a start that comes now, with no
     * end seen since, is that turn's own start, held or live, and begins no turn ([beginTurn]). Cleared by [endTurn]
     * and by that start.
     */
    @Volatile
    private var rowsNamedRunning = false

    /**
     * BL-11: the events up to the next `message.complete` belong to a turn that is over by the rows read at its start:
     * they go nowhere ([beginTurn], [routeEvent]). The rows hold that turn; a turn it would have begun on the screen
     * would have no prompt, and its pieces would land on whatever runs. Cleared by [endTurn], by that complete, by a
     * re-attach and by a join that says nothing runs.
     */
    @Volatile
    private var overTurn = false

    /** The prompt this phone is submitting, until the server answers. */
    @Volatile
    private var submitting: String? = null

    /** An own prompt the server acknowledged as streaming: the turn that starts next is the phone's, and only the next one. */
    private var ownStartsNext = false

    /** An own prompt the server queued: the turn that starts once the running one ends may be the phone's. */
    private var ownQueuedPrompt: String? = null

    /** An own prompt the server steered into the running turn: that turn's end ends the phone's send too. */
    private var ownFollowsRunning = false

    /** karga-dev #21: a picture this phone staged on the server: on which session, with the bytes to stage it again. The older wire alone (BL-12). */
    private data class StagedPicture(val session: String, val name: String, val bytes: ByteArray)

    /**
     * The pictures staged so far, by the server's path: on the older wire they go with the next prompt, or are taken off
     * by the chip's cross (karga-dev #21). BL-12: on the wire of ids each message holds its own pictures, and the port
     * keeps no list.
     */
    private val stagedPictures = LinkedHashMap<String, StagedPicture>()

    /** Whether the turn that ended last was the phone's own, so what follows a reply reaches the right screen. */
    private var lastTurnOwn = true

    /** The prompt of the running turn as the server names it: the rows' for another device's, the phone's own for its own; null until known. */
    @Volatile
    private var runningPrompt: String? = null

    /**
     * The running turn is the bot's own, over the turn before (karga #29). Its record's prompt is no prompt of the person's, and
     * the rows of the turn before are not swapped for it while it streams: they hold another text than the pieces do.
     */
    @Volatile
    private var noticeRunning = false

    /** The prompt this phone sent last: the turn the server acknowledges as streaming is that one's. */
    @Volatile
    private var lastSubmitted: String? = null

    /** The turn's events are held while the server is asked whose turn it is and what its rows are. */
    private var holding = false

    /** BL-06: the hold is a read's ([withEventsHeld]): a turn's start goes through it at once, and holds what follows under its own name. */
    private var holdLetsStarts = false

    /** BL-06: the work that asks about a turn's start (beginTurn). Its hold is [holding] too, so a read's replay that ends meanwhile leaves it on. */
    private var turnAsked: Job? = null

    /** BL-06: where in [held] the items of the turn whose start went through a read's hold begin; what came before is the read's to replay. */
    private var heldForTurn = -1

    /** What waits meanwhile, in its order: the events, and the requests Hermes asks, and their withdrawals. */
    private sealed interface Held {
        data class Event(val event: GatewayFrame.Event) : Held
        data class Ask(val prompt: AgentPrompt) : Held
        data class Withdrawal(val id: String) : Held
    }

    private val held = ArrayList<Held>()

    /** How many of the held events arrived before the server's answer: its rows hold their text already. -1 without an answer. */
    private var heldInRows = -1

    /** Counted each time the held list is emptied (BL-09): a count of it taken under an earlier one names other items. */
    private var heldGeneration = 0L

    /** The rows read are of a turn whose start the phone saw: the pieces held before the answer place the stream exactly. */
    private var rowsFollowed = false

    // ── where the running turn's reply is, in the server's coordinates (M2.0) ───────────────────
    // The server stamps every piece of a reply with its `segment` and its `offset` in that segment, in UTF-16 units
    // (tui_gateway/stream_segments.py), and starts the offset again at each interim: a commentary beside tool calls
    // closes the segment and the answer streams as the next one. So a piece's place in the whole reply is where its
    // segment began plus its offset. Counted here in UTF-16 units, as Kotlin measures a string.

    /** What the screen holds of the running turn's reply: a piece continues from here. */
    private var streamShown = 0

    /** The end of the reply as the server has streamed it so far, held or shown. */
    private var streamEnd = 0

    /** The segment the stream is in; -1 until a piece or a seal after the latest rows says it. */
    private var streamSegment = -1

    /** Where the current segment began in the whole reply. */
    private var streamBase = 0

    /** An interim closed a segment after the latest rows, before any piece said which segment is current. */
    private var streamSealed = false

    /** What the screen holds of the reply once the pieces the rows hold are counted (a turn seen from its start). */
    private var rowsReply = 0

    // when the reasoning started and whether its end was sent, so "Thought for Ns" is written once, when the reply begins
    private var reasoningStarted: Long? = null
    private var reasoningEnded = false

    /**
     * The turns of the open chat that this phone did not start, live (M2.0). Collected from the moment the phone has
     * a chat: one that runs on the server when the phone joins is shown from the server's rows and followed from
     * there, and one another device starts later is shown when it starts. A chat opened in its place is followed
     * instead. Nothing is collected while the connection is down; the chat is resumed on reconnect as before.
     */
    override fun watch(): Flow<TypedChatUpdate> = flow {
        // the chat the phone already has is the open one before any path names it: followed, and the one on screen,
        // unless the screen left it for a new one (BL-11)
        val own = sessions.own()?.storedSessionId?.takeUnless { leftForNew.value }
        if (openChat.value == null) openChat.value = own
        if (ownStored.value == null && !leftForNew.value) ownStored.value = own
        // one buffer between the chat's followers and the screen: whoever sends, the collector is the only reader
        val out = Channel<TypedChatUpdate>(Channel.BUFFERED)
        watchChannel = out
        try {
            coroutineScope {
                val follower = launch(start = CoroutineStart.UNDISPATCHED) { followChat(this, out) }
                try {
                    for (update in out) emit(update)
                } finally {
                    follower.cancel()
                }
            }
        } finally {
            watchChannel = null
        }
    }

    /**
     * Follows the open chat, and the next one when it is replaced (F17): a turn running there as the phone joins is
     * shown from the server's rows, and every turn it starts from now on is routed, on [out].
     */
    private suspend fun followChat(scope: CoroutineScope, out: SendChannel<TypedChatUpdate>) {
        var followed: String? = null
        openChat.collect { stored ->
            if (stored == followed) return@collect
            followed = stored
            follower?.cancel()
            follower = null
            // no chat is followed while the screen is a new one's ([leaveChat]): what the follower held and asked ends with
            // it, and the chat before is joined again as one opened from the list
            if (stored != null) follower = scope.launch(start = CoroutineStart.UNDISPATCHED) { followOne(this, out, stored) }
        }
    }

    /** The follower of the chat followed now; replaced when another chat is opened. */
    private var follower: Job? = null

    /**
     * One chat, until it is replaced or the watcher goes away: its router ends with it. What a follower put up it
     * takes down only while it is still the follower of the moment: one that was replaced runs its end after its
     * successor began, and must not switch the successor's router off under it.
     *
     * karga #23: the router listens to the client the runtime serves, not to the one the chat was opened under. The
     * runtime replaces its client — a new object on a new socket — after a park, on a wake, and whenever the current
     * one is not live (ClientRuntime, ConnectionOwner). The listeners were started once, on the first client, for the
     * life of the chat: after a return to the app they heard nothing of it again, and the router being on kept the
     * turn's own listeners out of the way. No reply text and no card reached the screen (V, 2026-12-14: "stuck on
     * Thinking, no reply ever").
     */
    private suspend fun followOne(scope: CoroutineScope, out: SendChannel<TypedChatUpdate>, stored: String) {
        val me = Any()
        followerToken = me
        // the client the runtime serves, once its connection is up (it may have changed while the phone waited), for
        // however long that takes: a follower ends when its chat is replaced or the watch ends, and until then the chat
        // is wanted (BL-08: a launch before the socket is up must still join the chat when it comes; the follower used
        // to give up after [HISTORY_WAIT_MS], and the chat had no live watcher from then on)
        val client = awaitOnlineUnchecked() ?: return
        holding = true
        routerRunning = true
        try {
            coroutineScope {
                // the listeners, on the client the runtime serves; a client published in its place restarts them
                launch(start = CoroutineStart.UNDISPATCHED) {
                    clients.collectLatest { live -> if (live != null) listen(scope, this, live) }
                }
                joinOpenChat(scope, client, stored)
                replayHeld(scope, client)
                awaitCancellation()
            }
        } finally {
            if (followerToken === me) {
                followerToken = null
                routerRunning = false
                holding = false
                holdLetsStarts = false
                heldForTurn = -1
                held.clear()
                heldGeneration++
                caughtUp = null
            }
        }
    }

    /**
     * The number of the last event the router passed on for a session, by session id (karga #23), with the epoch that
     * number counts in. A reconnect replays from the watermark kept on disk, which can be older than what the screen was
     * shown (the write is rate-limited), so an event can come again. By its number it is known, and is not routed twice:
     * the reply's text would be appended a second time now that the screen is no longer replaced by the transcript on a
     * reconnect. Counted from again on a new epoch: the gateway's (BL-09 clears all), and a session's own, for Hermes 1.0
     * gives each session one and starts its numbering over when that changes; a low number under a new epoch is no
     * repeat of a high one under the old.
     */
    private val passedOn = ConcurrentHashMap<String, Passed>()

    private data class Passed(val seq: Long, val epoch: String?) {
        /** Whether this bound holds [event]: numbered up to it, in its epoch (a frame that names no epoch counts in it). */
        fun holds(event: GatewayFrame.Event): Boolean {
            val seq = event.frame.params.seq ?: return false
            val another = event.replayEpoch != null && epoch != null && event.replayEpoch != epoch
            return !another && seq <= this.seq
        }
    }

    /** Whether the router, or a send's own listener ([subscribe]), passed this event on already, by its number in its epoch; one without a number is never held back. */
    private fun passedOnAlready(event: GatewayFrame.Event): Boolean {
        val session = event.frame.params.sessionId ?: return false
        val seq = event.frame.params.seq ?: return false
        val epoch = event.replayEpoch
        val last = passedOn[session]
        val another = epoch != null && last != null && epoch != last.epoch
        if (last != null && !another && seq <= last.seq) return true
        // a frame that names no epoch (the older wire) counts in the one kept for the session
        passedOn[session] = Passed(seq, epoch ?: last?.epoch)
        return false
    }

    /** Which follower is the one of the moment; [followOne] compares it at its end, before it puts anything back. */
    private var followerToken: Any? = null

    /**
     * The router's listeners, on one client, for as long as that client is heard: the chat's events, its requests and
     * their withdrawals. Work an event starts that outlives it is launched on the follower's [work] scope, so it
     * survives a change of client.
     */
    private suspend fun listen(work: CoroutineScope, listeners: CoroutineScope, live: GatewayClient) = coroutineScope {
        // while the chat is asked about, every event is held: the chat's runtime id is known only from its answer
        launch(start = CoroutineStart.UNDISPATCHED) {
            live.events.collect {
                if ((holding || isOpenChat(it.frame.params.sessionId)) && !passedOnAlready(it)) route(work, live, it, listening = true)
            }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            // a request the answer lists is said while the chat is still asked about (GatewayClient.sessionResume):
            // it waits with the events, and is asked for its chat when they are replayed
            live.prompts.collect { if (holding || isOpenChat(promptSession(it))) routeAsk(it) }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            live.prompts.collect { if (it is AgentPrompt.Cancelled) routeWithdrawal(it.srqId) }
        }
    }

    /**
     * A request Hermes asks in the open chat's turn. While the server is asked about a turn it waits with the
     * events: which screen takes it is said with that turn, and nothing is to land on the turn before it.
     * Nothing a request makes the router throw ends the listening: the failure is logged by its class.
     */
    private suspend fun routeAsk(prompt: AgentPrompt) = quietly {
        if (holding) held += Held.Ask(prompt) else routePrompt(prompt)
    }

    /** A withdrawal, in its order behind the request it ends: one that overtook its request would leave that card up for good. */
    private suspend fun routeWithdrawal(id: String) = quietly {
        if (holding) held += Held.Withdrawal(id) else withdraw(id)
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "watch: request not routed: ${failure.javaClass.simpleName}")
        }
    }

    /**
     * Work of the router that outlives one event: a turn's start, the rows read at its end. Nothing it throws ends
     * the listening for the chat; the failure is logged by its class, and that work ends.
     */
    private fun CoroutineScope.launchQuietly(block: suspend CoroutineScope.() -> Unit): Job = launch {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "watch: work ended early: ${failure.javaClass.simpleName}")
        }
    }

    /**
     * BL-09: the transcript read for the open chat just now, by [openChat] or [history]: its answer, and where the
     * follower's hold on the chat's events stood when that arrived. The join that follows ([joinOpenChat]) asks about the
     * chat without its rows, and shows a turn that runs from these when they hold it.
     */
    private inner class TranscriptRead(stored: String) {
        /** The chat as the server names it: the stored id its answer gave, else the one the phone asked by. */
        var stored = stored

        lateinit var resumed: Gateway.ResumeAnswer

        /** Whether the follower held the chat's events as the answer arrived. */
        var followed = false

        /** How many of the held events arrived before the answer: their text is in these rows. */
        var heldBefore = 0

        /** The held list's generation at the answer: a count of a list emptied since names other items. */
        var generation = 0L

        /**
         * BL-04: what the answer's last row says of the turn that runs (the raw rows', not the decoded ones'), kept as
         * the client learned it of this answer: the join maps these rows again later, and an answer heard meanwhile
         * must not speak for them.
         */
        var calling: Boolean? = null

        /** Counted as the answer arrives, before its rows are decoded off this thread (BL-06). */
        val answered: () -> Unit = {
            followed = holding
            heldBefore = held.size
            generation = heldGeneration
        }
    }

    private var transcriptRead: TranscriptRead? = null

    /** A turn that runs on the server as the phone joins it is shown from the server's rows and followed from here. */
    private suspend fun joinOpenChat(scope: CoroutineScope, client: GatewayClient, stored: String) {
        // the screen has left this chat for a new one while the follower waited for the connection (BL-08): there is
        // no chat to join, and nothing of this one may become current again
        if (leftForNew.value) return
        // BL-09: asked without its rows. Before, the chat was read whole a second time here, after [openChat] or
        // [history] had read it. A transcript still being read is waited for first, so this answer says what runs
        // after it; nothing running, nothing more is read
        awaitSettled()
        val askedAt = System.nanoTime()
        // the server appends a piece to its rows before it emits it: what arrived before an answer is in rows read
        // next. Counted as the answer arrives, before its rows are decoded off this thread: a piece that streams meanwhile
        // is in no row
        var beforeAnswer = -1
        val about = try {
            client.sessionResume(SessionResumeParams(sessionId = stored, source = "karga", deferHistory = true, omitMessages = true), onAnswer = { beforeAnswer = held.size })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "watch: chat not resumed on join: ${failure.javaClass.simpleName}")
            return
        }
        heldInRows = beforeAnswer
        rowsFollowed = false
        rememberRuntime(about)
        // Bots (F38): the chat joined is another bot's, opened over a reply still running where it was. That reply
        // keeps running in its own bot; nothing of it belongs to this chat.
        val left = runningSession
        if (left != null && left != about.result.sessionId && about.result.running != true) {
            runningSession = null
            runningTurnId = null
            rowsNamedRunning = false
            ownRunning = false
        }
        // BL-11: nothing runs there: no start to come is the turn's the router still names, whatever it still names,
        // and no rows were read here, so nothing held is in the screen's rows: the pieces held before this answer belong
        // to a turn that ended before it, and its events go to the screen as they are
        if (about.result.running != true) {
            rowsNamedRunning = false
            runningSentAs = null
            overTurn = false
            heldInRows = -1
            return
        }
        // A turn runs. The screen has it from the transcript read just now when that answer said so and the rows hold
        // all the server streamed of it: what was held after their answer goes on from their end (the read's answer
        // arrived under the hold, and the held list is the same still), or none was (the server still holds the text
        // these rows show). Then they are the join's rows, and the count of what they hold is theirs: of the list as it
        // was then, or none once that list was emptied (a replay, a watcher's end). Otherwise the rows are read once here
        val read = transcriptRead?.takeIf { it.stored == stored && it.resumed.result.running == true }
        var mapped: ResumedRows? = null
        var resumed: Gateway.ResumeAnswer? = null
        if (read != null) {
            val rows = rowsOf(read.resumed, stored, JOINED_TURN_ID, calling = read.calling)
            val turns = rows.turns
            val shown = replyOfRunning(turns)
            val sameHeld = read.generation == heldGeneration
            if ((sameHeld && read.followed) || (shown != null && shown == about.result.inflight?.assistant.orEmpty())) {
                resumed = read.resumed
                mapped = rows
                // the count belongs to the ask whose rows are used
                heldInRows = if (sameHeld) read.heldBefore else -1
            }
        }
        if (resumed == null) {
            resumed = try {
                client.sessionResume(SessionResumeParams(sessionId = stored, source = "karga"), onAnswer = { beforeAnswer = held.size })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w(TAG, "watch: rows not read on join: ${failure.javaClass.simpleName}")
                return
            }
            heldInRows = beforeAnswer
        }
        val inflight = resumed.result.inflight
        // BL-03: what the server waits for is the newest answer's: the join's ask when the rows are the transcript read's
        // (answered before it), else these rows' own answer, read after it
        val listed = if (resumed === read?.resumed) about else resumed
        val started = resumed.ids.started?.inputId
        // a turn the router names as the phone's own with no flow to take it is followed: the join may then find it followed already
        followWhatRuns()
        // BL-11: the turn the rows name as running is the one the router follows already, by the id its prompt went out
        // under: there is nothing to join. The turn keeps its owner, and the screen what it holds; the rows go onto it
        // by identity ([rowsOntoScreen]), with what they hold that the phone has not seen (the card the bot waits on, the
        // reply as far as it goes), and the stream continues from their end. The events held meanwhile follow
        // ([replayHeld]); nothing of the ring is replayed, for the phone followed the turn from its start
        if (started != null && (started == runningSentAs || (ownRunning && started == submissionId))) {
            sendRows(resumed, askedAt, running = true, mapped = mapped, listed = listed.result)
            return
        }
        // BL-11: the id is this phone's, of the send under way, and the router does not follow it (its start went by
        // while the phone was away): the join rebuilds the turn as the phone's OWN, and its stream goes on to that send.
        // A turn the bot started on its own is never the phone's, whatever prompt its record names (karga #29)
        val own = started != null && started == submissionId && turnChannel != null && inflight?.let(::isNoticeTurn) != true
        resetTurn()
        runningTurnId = JOINED_TURN_ID
        rowsNamedRunning = true
        runningSentAs = started
        ownRunning = own
        if (own) {
            noticeRunning = false
            runningPrompt = lastSubmitted
        } else {
            noteRunning(inflight)
        }
        // BL-04: the turn's events, where the ring holds its start, say what it holds: the rows go to the screen
        // without their part of it, the turn is named, and the events follow; the stream is placed from the turn's start.
        // Not for the phone's own: its pieces are appended to what the screen holds, as at a turn's start ([beginTurn]),
        // so the rows bring the reply as far as it goes and the events held meanwhile follow
        val events = if (own) null else eventsOfTurn(client, resumed.result)
        if (events != null) heldInRows = -1
        sendRows(resumed, askedAt, running = true, mapped = mapped, fromStart = events != null, listed = listed.result)
        val start = TypedChatUpdate.TurnStarted(JOINED_TURN_ID, runningPromptOf(inflight), inflight?.assistant.orEmpty(), own = own, sentAs = started)
        if (own) turnChannel?.send(start) else watchChannel?.send(start)
        events?.forEach { dispatch(scope, client, it, listening = true) }
    }

    /**
     * BL-04: the events of the turn that runs, from its start, for a turn the phone did not see start; null when
     * nothing can come of it: the older wire (no session authority; its `inflight.assistant` says what the reply holds),
     * no stamp of where the ring ends, an answer that could not reach back to the turn's start (`truncated`), one that
     * holds no `message.start` with no `message.complete` after it, or a failed ask. Then the rows say what the turn
     * holds, as before.
     *
     * Asked once, under the session's epoch and from [CATCH_UP_EVENTS] behind the newest `seq` a resume's answer named
     * ([GatewayClient.replayStamp]). Its answer is passed on by number, and an event held meanwhile that it holds is in
     * the rebuilt turn already: it is not sent again with the rest ([caughtUp]).
     */
    private suspend fun eventsOfTurn(client: GatewayClient, resumed: SessionResumeResult): List<GatewayFrame.Event>? {
        if (!client.isSessionAuthority) return null
        val session = resumed.sessionId
        val stamp = client.replayStamp(session) ?: return null
        val last = stamp.lastSequence ?: return null
        val since = try {
            client.eventsSince(session, maxOf(0L, last - CATCH_UP_EVENTS), stamp.epoch)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "watch: the turn's events not read: ${failure.javaClass.simpleName}")
            return null
        }
        if (since.truncated) return null
        val params = since.events.mapNotNull { runCatching { GatewayJson.decodeFromJsonElement(GatewayEventParams.serializer(), it) }.getOrNull() }
        val start = params.indexOfLast { it.type == GatewayEvents.MESSAGE_START }
        if (start < 0 || params.drop(start + 1).any { it.type == GatewayEvents.MESSAGE_COMPLETE }) return null
        passedOnUpTo(session, since.latestSeq, since.epoch)
        caughtUp = Passed(since.latestSeq, since.epoch)
        return params.drop(start + 1).map { GatewayFrame.Event(RpcEvent(jsonrpc = "2.0", method = "event", params = it), replayEpoch = since.epoch) }
    }

    /**
     * BL-04: the session's events are passed on up to [seq] in [epoch], as a catch-up's answer holds them: a live frame
     * numbered up to it is a repeat. The mark never goes back.
     */
    private fun passedOnUpTo(session: String, seq: Long, epoch: String?) {
        val last = passedOn[session]
        val another = epoch != null && last != null && epoch != last.epoch
        if (last != null && !another && seq <= last.seq) return
        passedOn[session] = Passed(seq, epoch ?: last?.epoch)
    }

    /**
     * BL-04: the catch-up's answer ([eventsOfTurn]) held the session's events up to this one, in its epoch: an event
     * held meanwhile that it holds is in the rebuilt turn already, and is not sent again with the rest. Null without
     * such an answer, and once the held list is replayed.
     */
    @Volatile
    private var caughtUp: Passed? = null

    /** The reply the rows hold of the turn that runs, as [sendRows] marks it; null when none runs. */
    private fun replyOfRunning(turns: List<TypedChatTurn>): String? =
        turns.lastOrNull { it.turnId != null && it.status == TypedChatTurn.Status.Sending }?.reply

    /**
     * The events held while the server was asked, oldest first. A piece that arrived before the answer is in the rows,
     * so the screen holds it under the running turn already: it is not sent again.
     */
    private suspend fun replayHeld(scope: CoroutineScope, client: GatewayClient, until: Int = -1) {
        // BL-06: a read's replay stops at [until], where the items of a turn whose start went through its hold begin: those
        // are that turn's, and its own replay routes them after its rows
        val bound = if (until < 0) held.size else until
        // the pieces that arrived before the answer are in the rows the screen holds, unless the rows hold another text
        // (a turn the bot started on its own over the turn before): those stream onto it, like the ones after
        val inRows = if (rowsHoldStream) piecesHeld(rowsReply, heldInRows) else -1
        heldInRows = -1
        // BL-11: where a start out of the list began a turn whose rows are asked for: the replay ends there, and what
        // follows is that turn's, to go out after its rows by the turn's own replay, as for a start that went through
        // the hold. Routed at once it reached a turn the screen did not have, or one the rows were about to end (a
        // whole turn held behind a join that says nothing runs)
        var askedFrom = -1
        try {
            // the pieces the rows hold are counted first, from the turn's start: they say in which segment, and where in it, the rows end
            if (rowsFollowed && !ownRunning) {
                for (index in 0 until minOf(inRows, bound)) {
                    val event = (held[index] as? Held.Event)?.event ?: continue
                    if (!isOpenChat(event.frame.params.sessionId)) continue
                    try {
                        when (event.frame.params.type) {
                            GatewayEvents.MESSAGE_DELTA -> placeInStream(segmentOf(event), offsetOf(event), pieceOf(event).length, inRows = true)
                            GatewayEvents.MESSAGE_INTERIM -> sealStream()
                        }
                    } catch (malformed: SerializationException) {
                        android.util.Log.w(TAG, "watch: event not read: ${event.frame.params.type}: ${malformed.javaClass.simpleName}")
                    }
                }
                streamShown = rowsReply
                rowsFollowed = false
            }
            // then everything is routed in order; what arrives meanwhile waits in the list, behind it (holding is still on)
            // BL-11: the events held of a turn that is over go nowhere, up to its complete: its end names a turn other
            // than the one the rows name as running ([runningSentAs]), so what streamed before it is in its own row. The
            // end itself is routed, where [overTurn] ends and the rows say whether a turn is ended
            var over = -1
            val named = runningSentAs
            if (named != null) {
                for (place in 0 until bound) {
                    val event = (held[place] as? Held.Event)?.event ?: continue
                    if (event.frame.params.type == GatewayEvents.MESSAGE_COMPLETE && endedIdOf(event)?.let { it != named } == true) {
                        over = place
                        break
                    }
                }
            }
            var index = 0
            while (index < (if (until < 0) held.size else until) && askedFrom < 0) {
                val item = held[index]
                index += 1
                if (index <= over) continue
                when (item) {
                    is Held.Event -> {
                        val event = item.event
                        if (!isOpenChat(event.frame.params.sessionId)) continue
                        // in the catch-up's answer: in the rebuilt turn already
                        if (caughtUp?.holds(event) == true) continue
                        val type = event.frame.params.type
                        if (index <= inRows && (type == GatewayEvents.MESSAGE_DELTA || type == GatewayEvents.MESSAGE_INTERIM)) continue
                        // not route(): holding is still on, and a held event must not be held again (it would never come out)
                        dispatch(scope, client, event, listening = true)
                        if (type == GatewayEvents.MESSAGE_START && turnAsked != null) askedFrom = index
                    }
                    // asked while the server was asked: on the turn its events named meanwhile
                    is Held.Ask -> if (isOpenChat(promptSession(item.prompt))) routePrompt(item.prompt)
                    is Held.Withdrawal -> withdraw(item.id)
                }
            }
        } finally {
            holdLetsStarts = false
            // a turn whose start went through the hold, or began here, is asked about under its own hold: left on for its replay
            val end = if (askedFrom >= 0) askedFrom else until
            if (end >= 0) {
                held.subList(0, minOf(end, held.size)).clear()
                heldForTurn = -1
            } else {
                held.clear()
                heldForTurn = -1
            }
            heldGeneration++
            caughtUp = null
            if (turnAsked == null) holding = false
        }
    }

    /**
     * BL-11: of the events held before the answer came ([beforeAnswer] of them, from the turn's start), the place of
     * the last piece the rows hold. The screen holds [reply] characters of the turn's reply from the rows, so the pieces
     * held count against it from the first; the rows lag the stream or hold nothing of it (Hermes names what runs by its
     * admission, with no text), and a piece they do not hold is not skipped: it is replayed, or the reply lacks it.
     */
    private fun piecesHeld(reply: Int, beforeAnswer: Int): Int {
        val bound = minOf(beforeAnswer, held.size)
        fun eventAt(index: Int): GatewayFrame.Event? = (held[index] as? Held.Event)?.event?.takeIf { isOpenChat(it.frame.params.sessionId) }
        fun isPiece(index: Int) = eventAt(index)?.frame?.params?.type == GatewayEvents.MESSAGE_DELTA
        // the turn's items begin after the last start held (the turn the rows name now, behind an over one's end); what
        // an over turn streamed before that start is in its row, filed at its end, and goes to no turn
        var from = 0
        for (index in 0 until bound) if (eventAt(index)?.frame?.params?.type == GatewayEvents.MESSAGE_START) from = index + 1
        var last = 0
        for (index in 0 until from) if (isPiece(index)) last = index + 1
        var length = 0
        for (index in from until bound) {
            if (!isPiece(index)) continue
            val piece = try {
                pieceOf(eventAt(index)!!)
            } catch (_: SerializationException) {
                break
            }
            length += piece.length
            if (length > reply) break
            last = index + 1
        }
        return last
    }

    /**
     * BL-06: the open chat's rows are read with its events held, as a join holds them. The answer is decoded off this
     * thread, and a piece that streams meanwhile is not in its rows: routed to the screen and then replaced by them, it
     * is lost, and the stream, placed again from the rows' end, makes the rest of the reply not fit. So the chat's events
     * are held from before the ask; those that came before the answer are counted as the answer arrives, for their text is
     * in the rows; the rows go to the screen inside [read]; and what was held is replayed after them, in its order: the
     * stream is joined in its middle, as a join does. Where a turn is beginning, the hold is already on and its own
     * replay comes: it is neither taken over nor switched off. What was held comes out also when the ask fails or is
     * cancelled.
     *
     * A turn's start goes through the hold at once where [read] ends no turn ([startsGoThrough]: the rows after a turn
     * that ended). The phone's prompt queued behind another device's turn is shown from its start then, as the server
     * begins it, not after this read's answer. The start holds what follows after it under its own name: this read's
     * replay leaves that hold on, and routes no item of that turn's, which would otherwise reach the screen before the
     * turn's rows and be rolled back by them. Where [read] may end the running turn ([endTurn]) once its rows are in, a
     * start waits with the other events, as it does at a join: named after them, it is not ended by them.
     */
    private suspend fun withEventsHeld(
        scope: CoroutineScope,
        client: GatewayClient,
        startsGoThrough: Boolean,
        read: suspend (answered: () -> Unit) -> Unit,
    ) {
        if (holding) {
            read {}
            return
        }
        holding = true
        holdLetsStarts = startsGoThrough
        rowsFollowed = false
        try {
            read { heldInRows = held.size }
        } finally {
            replayHeld(scope, client, until = heldForTurn)
        }
    }

    /**
     * The screen holds [snapshot] of the running turn's reply, the server's rows at one moment: its stream continues
     * from their end. Of a turn seen from its start the reply began at 0, in the first segment, and the pieces the rows
     * hold are counted before anything streams; of one joined late the rows may end in any segment, and the first
     * piece after them says which.
     */
    private fun positionStream(snapshot: String?, fromStart: Boolean = false) {
        rowsReply = snapshot?.length ?: 0
        streamShown = if (fromStart) 0 else rowsReply
        streamEnd = streamShown
        streamSegment = if (fromStart) 0 else -1
        streamBase = 0
        streamSealed = false
    }

    /** An interim closed the reply's segment: what streams next starts at the reply's end, from offset 0. */
    private fun sealStream() {
        if (streamSegment < 0) {
            streamSealed = true
        } else {
            streamSegment += 1
            streamBase = streamEnd
        }
    }

    /**
     * Whether a piece of another device's reply comes next on the screen, and the reply length it continues from; null
     * when the rows will say it instead. A piece the screen holds already (the rows of a join end where the stream
     * was then) is dropped, and so is one that leaves a hole: nothing after a hole is placed right again, and the rows
     * are read when the turn ends. A piece the server re-streams from the start of its segment lands inside what the
     * screen holds, and is dropped the same way. A piece already in the rows ([inRows]) only moves the stream's end.
     */
    private fun placeInStream(segment: Int, offset: Int?, length: Int, inRows: Boolean = false): Int? {
        // with no stamp the piece comes next, and moves the stream's end with the screen: a seal starts from it
        if (offset == null) {
            if (inRows) return null
            val at = streamShown
            streamShown += length
            streamEnd = maxOf(streamEnd, streamShown)
            return at
        }
        if (streamSegment < 0) {
            // the rows end inside this piece's segment, at its offset; or, after a seal, where the segment began
            streamSegment = segment
            streamBase = if (streamSealed) streamEnd else streamEnd - offset
        } else if (segment > streamSegment) {
            streamSegment = segment
            streamBase = streamEnd
        }
        val at = streamBase + offset
        val end = at + length
        if (end > streamEnd) streamEnd = end
        if (inRows || at != streamShown) return null
        streamShown = end
        return at
    }

    private fun pieceOf(event: GatewayFrame.Event): String = Gateway.decodeMessageDelta(event).text

    /**
     * Whether the rows [sendRows] read last hold the running turn's text as the server counts it, so a piece that arrived
     * before the answer is in them. False for a turn the bot started on its own over the turn before (karga #29): the rows
     * hold that turn's reply, another text, and the new part's pieces stream onto it from the rows' end.
     */
    private var rowsHoldStream = true

    /**
     * The server's rows of the open chat, the running turn among them, as the screen's truth for a turn it did not start.
     * Returns the reply the screen holds of the running turn once it takes them, null when none runs: the stream is placed
     * from that reply's end, and continues with the server's next piece. [mapped] is the rows as turns already, read by
     * another ask of the same chat ([joinOpenChat]).
     *
     * [fromStart] (BL-04): the running turn is rebuilt from its events next ([eventsOfTurn]), so the rows go to the screen
     * without what they hold of its own — its reply, its tools and their marks, its reasoning — and the stream is placed
     * from the turn's start, as a turn seen from there; the events bring each again, in its place. Over the turn before
     * (a turn the bot started on its own, karga #29) the running turn is that turn: its reply and its tools stay, and
     * the new part streams onto them from the rows' end, as at a turn's start ([beginTurn], `rowsHoldStream` false).
     * [listed] (BL-03): the answer whose `open_requests` says what the server waits for: the newest one heard for the
     * chat, which is not always the one that carried these rows.
     */
    private suspend fun sendRows(
        answer: Gateway.ResumeAnswer,
        askedAt: Long,
        running: Boolean,
        mapped: ResumedRows? = null,
        fromStart: Boolean = false,
        listed: SessionResumeResult? = null,
    ): String? {
        val resumed = answer.result
        val rows = mapped ?: rowsOf(answer, resumed.storedSessionId ?: ownStored.value ?: return null, runningTurnId ?: JOINED_TURN_ID)
        val own = fromStart && !rows.overTurnBefore
        val turns =
            if (own) {
                rows.turns.map { if (it.turnId != null && it.status == TypedChatTurn.Status.Sending) it.copy(reply = "", reasoning = null, tools = emptyList(), timeline = emptyList()) else it }
            } else {
                rows.turns
            }
        val shown = if (running) replyOfRunning(turns) else null
        // the screen's running turn takes its text so far from these rows: the stream is placed from their end
        if (shown != null) positionStream(shown, fromStart = own)
        // BL-11: the rows name the turn that runs by its admission's id, so their reply is its text as far as it goes.
        // Where they name nothing (the older wire) that is so only when it is the answer's own word on it
        rowsHoldStream = shown == null || answer.ids?.listed == true || shown == resumed.inflight?.assistant.orEmpty()
        resyncWith(resumed, answer.ids.takeIf { it.listed }, turns, askedAt, listed = listed ?: resumed)
        rowsDelivered = true
        return shown
    }

    /** The server's word on the open chat goes to the screen: the rows when they were read, what runs there, and whose its messages are. */
    private fun resyncWith(resumed: SessionResumeResult, ids: Gateway.ResumeIds?, turns: List<TypedChatTurn>?, askedAt: Long, listed: SessionResumeResult = resumed) {
        // BL-24: a read that answered after the screen left its chat says nothing on the new one's screen
        if (leftForNew.value) return
        val running = resumed.running == true
        chatResyncs.tryEmit(
            ChatResync(
                turns = turns,
                running = running,
                askedAt = askedAt,
                ids = ids,
                turnIds = ids.turnIds(turns),
                runningPrompt = resumed.inflight?.user?.let(::promptOf).takeIf { running },
                queuedPrompt = resumed.queued?.user?.let(::promptOf),
                // the card the bot waits on is not in the transcript: it goes with the rows, or the turn comes back without it
                waiting = waitingCards(listed)?.takeIf { running },
            ),
        )
    }

    /** The prompt of a running turn as the screen shows its turn: a turn the bot started on its own has none of its own. */
    private fun runningPromptOf(inflight: InflightTurn?): String =
        if (inflight == null || isNoticeTurn(inflight)) "" else promptOf(inflight.user)

    /** What the server's answer says the running turn is: the bot's own, or another device's, with the prompt it names. */
    private fun noteRunning(inflight: InflightTurn?) {
        noticeRunning = inflight?.let(::isNoticeTurn) == true
        runningPrompt = if (noticeRunning) null else inflight?.user?.let(::promptOf)
    }

    /** The server's runtime id of the open chat is remembered where a reconnect or a send looks for it. */
    private suspend fun rememberRuntime(resumed: Gateway.ResumeAnswer?) {
        resumed ?: return
        return rememberRuntime(resumed.result)
    }

    private suspend fun rememberRuntime(resumed: SessionResumeResult?) {
        resumed ?: return
        // BL-24: an answer that lands after the screen left its chat for a new one (the chat was deleted) names no chat on
        // screen: none is current until one is opened again ([leftForNew])
        if (leftForNew.value) return
        openRuntime = resumed.sessionId
        val own = sessions.own() ?: return
        if (own.runtimeSessionId != resumed.sessionId) remember(own.copy(runtimeSessionId = resumed.sessionId))
        if (runningSession == own.runtimeSessionId) runningSession = resumed.sessionId
    }

    private fun isOpenChat(id: String?): Boolean = id != null && (id == openRuntime || id == runningSession)

    /**
     * The record of the chat on screen, once the chat being settled is: an open or a re-attach in flight is waited for.
     * Null when no chat is current: a new chat before its first send, or the screen has left its chat for a new one
     * and the last chat's record is still being forgotten ([leaveChat]).
     */
    private suspend fun settledSession(): SessionStore.OwnSession? = settling.withLock { sessions.own()?.takeUnless { leftForNew.value } }

    /** Waits for the chat being opened or re-attached, so that what is set for the chat on screen lands on it, not on the chat before. */
    private suspend fun awaitSettled() {
        settling.withLock { }
    }

    private fun resetTurn() {
        reasoningStarted = null
        reasoningEnded = false
        // BL-11: nothing of this turn's reply is held from rows yet; a read of them sets it ([positionStream])
        rowsReply = 0
    }

    /**
     * BL-11: the id of the start, among the events held before an answer, of the first turn of the open chat to begin
     * after a turn of it ended there; null when there is none.
     */
    private fun nextStartId(heldBeforeAnswer: Int): String? {
        var ended = false
        for (index in 0 until minOf(heldBeforeAnswer, held.size)) {
            val event = (held[index] as? Held.Event)?.event ?: continue
            if (!isOpenChat(event.frame.params.sessionId)) continue
            when (event.frame.params.type) {
                GatewayEvents.MESSAGE_COMPLETE -> ended = true
                GatewayEvents.MESSAGE_START -> if (ended) return turnIdOf(event)
            }
        }
        return null
    }

    /**
     * Whose prompt runs now, and the rows another device's turn is shown from; the turn's events wait for it.
     *
     * BL-11: whose the turn is, the server says by identity, never by text: a `message.start` names nothing, so when the
     * port cannot tell it asks as before, and the answer's `started` admission decides. The turn is the phone's own
     * when the phone sent that id and waits for it still ([awaits]); the rows then find the turn by it too
     * ([rowsOntoScreen]).
     */
    private suspend fun beginTurn(scope: CoroutineScope, client: GatewayClient, turnId: String?) {
        // BL-11: the start of the turn the rows named, with no end seen since (held behind a read or a join, or live):
        // it begins no turn. The turn keeps its id, its place in the stream and what the rows gave it; nothing is reset
        // and nothing is asked. Whose it is, the rows said by the id of its admission; only where they named none is
        // the answer's word taken (the message was acknowledged as the one whose turn starts next). Then it is the
        // phone's own from here, and the screen is told so, one bubble
        val named = runningTurnId
        if (rowsNamedRunning && named != null) {
            rowsNamedRunning = false
            val sentAs = runningSentAs
            // the phone's own only while a send's flow is there to take it: a message of the outbox's that left without an
            // answer makes the turn the phone's own only while its send is under way again
            val own = turnChannel != null && (if (sentAs != null) awaits(sentAs) else ownStartsNext)
            if (own) {
                ownStartsNext = false
                ownRunning = true
                noticeRunning = false
                runningPrompt = lastSubmitted
                turnChannel?.send(TypedChatUpdate.TurnStarted(named, "", "", own = true, sentAs = runningSentAs ?: submissionId))
            }
            return
        }
        resetTurn()
        // Hermes sends a start without a turn id: the port names the turn itself, never twice alike (the screen finds a turn by it)
        val id = turnId?.takeIf { it.isNotBlank() } ?: unnamedTurnId()
        runningTurnId = id
        // taken here, at every start, and nowhere else: the flag never outlives the turn it names
        val acknowledgedOwn = ownStartsNext
        ownStartsNext = false
        if (acknowledgedOwn) {
            ownRunning = true
            noticeRunning = false
            runningPrompt = lastSubmitted
            runningSentAs = submissionId
            turnChannel?.send(TypedChatUpdate.TurnStarted(id, "", "", own = true, sentAs = submissionId))
            return
        }
        holding = true
        rowsHoldStream = true
        val candidate = ownQueuedPrompt ?: submitting
        turnAsked = scope.launchQuietly {
            // BL-06: set again as the ask begins. A read's replay that dispatched this start (withEventsHeld) ends by
            // switching its own hold off, and from here to this turn's own replay the hold is this turn's
            holding = true
            val askedAt = System.nanoTime()
            val stored = ownStored.value
            // the server appends a piece to its rows before it emits it: what arrived before this answer is in the rows.
            // Counted as the answer arrives, before its rows are decoded off this thread: a piece that streams meanwhile
            // is in no row. Less what a read's replay still holds before this turn's items (withEventsHeld)
            var beforeAnswer = -1
            val answer = askAboutChat(client, stored) { beforeAnswer = held.size - heldForTurn.coerceAtLeast(0) }
            val resumed = answer?.result
            heldInRows = if (resumed != null) beforeAnswer else -1
            rowsFollowed = true
            rememberRuntime(resumed)
            // BL-11: the turn this start began is over by the time its rows are read: they say nothing runs, or its
            // complete is among the events held before the answer (what runs then is a later turn, whose start is held
            // too). It begins no turn: the rows are the truth about it, and its events still held go nowhere, up to its
            // complete
            val heldBeforeAnswer = heldInRows.coerceAtLeast(0)
            val endedBeforeAnswer = (0 until heldBeforeAnswer).any { index ->
                (held.getOrNull(index) as? Held.Event)?.event?.let { isOpenChat(it.frame.params.sessionId) && it.frame.params.type == GatewayEvents.MESSAGE_COMPLETE } == true
            }
            if (answer != null && (answer.result.running != true || endedBeforeAnswer)) {
                turnAsked = null
                runningTurnId = null
                overTurn = true
                rowsFollowed = false
                heldInRows = -1
                // nothing runs: the rows are the truth about the turn, and go to the screen. A later turn runs: its start
                // is held behind this ask too (the hold began at the first and is on still), and its own rows name it, once,
                // with its own id. With no start held it is named as a join names one, and the start that comes is its own
                if (answer.result.running != true) sendRows(answer, askedAt, running = false)
                if (answer.result.running == true) {
                    runningTurnId = nextStartId(heldBeforeAnswer) ?: JOINED_TURN_ID
                    runningSentAs = answer.ids.started?.inputId
                    if (runningTurnId == JOINED_TURN_ID) rowsNamedRunning = true
                    sendRows(answer, askedAt, running = true)
                    // BL-11: the later turn's pieces held before the answer are in the rows just read, as far as those
                    // hold them ([piecesHeld]); what the over turn held before its start is not counted
                    heldInRows = heldBeforeAnswer
                }
                replayHeld(scope, client)
                return@launchQuietly
            }
            val inflight = resumed?.inflight
            // BL-11: the admission the answer says runs
            val startedId = answer?.ids?.started?.inputId
            // the rows name whose turn it is. Without an answer (the timeout, a socket that dropped) the prompt this
            // phone is submitting is the only one that could have started the run before its ack, so the turn is its own;
            // a queued prompt's turn is not guessed: another device's text in the phone's own row is the worse error.
            // A turn the bot started on its own is never the phone's, whatever prompt its record names (karga #29).
            // The phone's own only while a send's flow is there to take it: one that left without an answer is in the outbox
            // as Sent until its admission comes, and makes a turn the phone's own only while its send is under way again
            ownRunning = turnChannel != null && when {
                candidate == null -> false
                resumed == null -> submitting != null
                inflight != null && isNoticeTurn(inflight) -> false
                // BL-11: by identity where the answer names the turn that runs, and never by text
                startedId != null -> awaits(startedId)
                answer?.ids?.pending != null -> false
                else -> isSamePrompt(inflight?.user, candidate)
            }
            if (ownRunning) {
                noticeRunning = false
                runningPrompt = candidate ?: submitting
                runningSentAs = startedId ?: submissionId
            } else {
                noteRunning(inflight)
                runningSentAs = startedId
            }
            val replySoFar = inflight?.assistant.orEmpty()
            if (ownRunning) {
                // the screen holds the answer's word on the reply so far, and any rows read for this turn meanwhile
                // (a join's): the pieces held before the answer are in them up to their length
                rowsReply = maxOf(rowsReply, replySoFar.length)
                // the id the turn goes by now: the rows named it meanwhile (a join), else the one this start gave it
                turnChannel?.send(TypedChatUpdate.TurnStarted(runningTurnId ?: id, candidate.orEmpty(), replySoFar, own = true, sentAs = runningSentAs))
            } else {
                val shown = if (answer != null) sendRows(answer, askedAt, running = true) else null
                // seen from its start: the pieces the rows hold are counted from 0 before anything streams. Over the turn
                // before (a turn the bot started on its own) the rows hold another text: the pieces stream onto it from
                // the rows' end
                positionStream(shown ?: replySoFar, fromStart = shown == null || rowsHoldStream)
                watchChannel?.send(TypedChatUpdate.TurnStarted(id, runningPromptOf(inflight), replySoFar, own = false, sentAs = startedId))
            }
            // this turn's own replay ends its hold
            turnAsked = null
            replayHeld(scope, client)
            // another device's turn, and the server has not said whose it is: the row has no prompt yet
            if (!ownRunning && resumed == null) nameTheTurn(client, stored, id)
        }.also { ask -> ask.invokeOnCompletion { if (turnAsked === ask) turnAsked = null } }
    }

    /**
     * BL-11: whether this phone sent the message under [id] and waits for it still: the one whose send is under way, or
     * one that left without a known answer. By it a turn is the phone's own, whatever its text.
     */
    private suspend fun awaits(id: String): Boolean =
        id == submissionId || outbox?.of(chatKey())?.any { it.id == id && it.state == OutboundMessage.State.Sent } == true

    /**
     * BL-11: the rows or an answer name the turn that runs: [runningTurnId] where none was named yet (so a start that
     * comes is swallowed as its own), and whose it is, by the id its admission went out under ([runningSentAs]).
     */
    private fun nameRunning(ids: Gateway.ResumeIds?) {
        if (runningTurnId == null) rowsNamedRunning = true
        runningTurnId = runningTurnId ?: JOINED_TURN_ID
        runningSentAs = ids?.started?.inputId
    }

    /** BL-11: the id the running turn's prompt went out under, when the server said it; null where it named none. */
    @Volatile
    private var runningSentAs: String? = null

    /** BL-11: the id the send under way goes out under; null for a command's turn and when nothing is sent. */
    @Volatile
    private var submissionId: String? = null

    /** BL-11: whose turn a `message.complete` says ended (`persisted_turn.submission_id`); null when it says nothing. */
    private fun endedIdOf(event: GatewayFrame.Event): String? =
        (event.frame.params.payload as? JsonObject)?.get("persisted_turn")?.takeIf { it is JsonObject }?.jsonObject?.get("submission_id")?.jsonPrimitive?.contentOrNull

    /**
     * Asks the server about the open chat; null when it did not answer in [JOIN_RESUME_MS] or the request failed. Asked
     * of the client the runtime serves now (karga #23): work started on a client that was replaced meanwhile goes on.
     * [answered] runs where the answer arrives, before its rows are decoded elsewhere (BL-06). Without the rows
     * ([deferHistory]), they are left out on Hermes 1.0 too (`omit_messages`, BL-09): that wire ignores `defer_history`.
     */
    private suspend fun askAboutChat(
        client: GatewayClient,
        stored: String?,
        deferHistory: Boolean = false,
        answered: () -> Unit = {},
    ): Gateway.ResumeAnswer? {
        val live = clients.value ?: client
        val resumed = try {
            stored?.let {
                withTimeoutOrNull(JOIN_RESUME_MS) {
                    live.sessionResume(
                        SessionResumeParams(sessionId = it, source = "karga", deferHistory = deferHistory, omitMessages = deferHistory),
                        onAnswer = answered,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "watch: chat not resumed at turn start: ${failure.javaClass.simpleName}")
            null
        }
        return resumed
    }

    /**
     * Another device's turn runs and the server has not said whose it is: its transcript can be locked while a tool
     * runs, longer than the phone waits. Asked again until it answers or the turn ends; the answer names the turn, and
     * the screen fills the prompt in. A request that failed at once is not made again at once. The running turn is all
     * these asks need, so none of them reads the transcript (karga #23).
     */
    private suspend fun nameTheTurn(client: GatewayClient, stored: String?, id: String) {
        while (runningTurnId == id && watchChannel != null) {
            val began = System.nanoTime()
            val answer = askAboutChat(client, stored, deferHistory = true)
            val inflight = answer?.result?.inflight
            if (answer != null) {
                if (inflight != null && runningTurnId == id) {
                    rememberRuntime(answer)
                    noteRunning(inflight)
                    watchChannel?.send(TypedChatUpdate.TurnStarted(id, runningPromptOf(inflight), inflight.assistant.orEmpty(), own = false, sentAs = answer.ids?.started?.inputId))
                }
                // answered: the turn is named, or the server says nothing runs (the rows read at its end say the rest)
                return
            }
            if (System.nanoTime() - began < JOIN_RESUME_MS * 1_000_000L) delay(JOIN_RESUME_RETRY_MS)
        }
    }

    /** The turns Hermes started without an id, counted: each gets a name of its own. */
    private var unnamedTurns = 0

    private fun unnamedTurnId(): String = "$JOINED_TURN_ID:${++unnamedTurns}"

    /** Two prompts are the same message when they match, with or without the plumbing the server keeps pictures in. */
    private fun isSamePrompt(a: String?, b: String): Boolean =
        a != null && (a == b || promptOf(a) == promptOf(b))

    private fun turnIdOf(event: GatewayFrame.Event): String? =
        (event.frame.params.payload as? JsonObject)?.get("turn_id")?.jsonPrimitive?.contentOrNull

    private fun offsetOf(event: GatewayFrame.Event): Int? =
        (event.frame.params.payload as? JsonObject)?.get("offset")?.jsonPrimitive?.intOrNull

    /** The piece's segment, as the server stamps it; 0 from a server that stamps none. */
    private fun segmentOf(event: GatewayFrame.Event): Int =
        (event.frame.params.payload as? JsonObject)?.get("segment")?.jsonPrimitive?.intOrNull ?: 0

    private fun promptSession(prompt: AgentPrompt): String? = when (prompt) {
        is AgentPrompt.Approval -> prompt.params.sessionId
        is AgentPrompt.Clarify -> prompt.params.sessionId
        is AgentPrompt.Secret -> prompt.params.sessionId
        is AgentPrompt.Sudo -> prompt.params.sessionId
        else -> null
    }

    private fun target(): SendChannel<TypedChatUpdate>? = if (ownRunning) turnChannel else watchChannel

    /**
     * A turn is the phone's own only as long as a send's flow is there to take it ([turnChannel]). Called whenever a chat
     * comes on screen (an open that settled, a restore, a re-attach, a return to the app, a join): a turn the router still
     * names as the phone's own with no flow under way is followed from there, as one the phone did not start — its pieces
     * and its cards go to the watcher, and its rows are read at its end. The screen left the chat by New chat while
     * the turn of its own message ran: the send's flow was cancelled, and its end cleared the channel and left the flag;
     * on the way back the join found the router "following already" and joined nothing, and from then on every piece and
     * the end went to the channel that was gone, with no rows read at the end. Not in the flow's own end: a stopped
     * turn's late pieces must not come back to life on screen through the watcher.
     */
    private fun followWhatRuns() {
        if (ownRunning && turnChannel == null) ownRunning = false
    }

    /**
     * One event of the open chat, to the screen of the turn it belongs to. Nothing is asked of the server on this
     * path itself: a slow answer must not hold the stream back, so the rows are read aside and the turn's events wait
     * for them only while a turn begins.
     */
    private suspend fun route(scope: CoroutineScope, client: GatewayClient, event: GatewayFrame.Event, listening: Boolean = false) {
        // BL-06: the router runs where its flow is collected, the controller's thread; a write from another is a defect
        check(onOwnThread()) { OWN_THREAD_RULE }
        if (holding) {
            // a turn's start goes through a read's hold (withEventsHeld). What follows it is that turn's, held for its own
            // replay after its rows ([heldForTurn]); a start the phone's turn was acknowledged as holds nothing, and what
            // follows stays the read's
            if (holdLetsStarts && event.frame.params.type == GatewayEvents.MESSAGE_START) {
                heldForTurn = held.size
                dispatch(scope, client, event, listening)
                if (turnAsked == null) heldForTurn = -1
            } else {
                held += Held.Event(event)
            }
            return
        }
        dispatch(scope, client, event, listening)
    }

    /**
     * One event to the screen of its turn, readable or not: a frame the phone cannot read must not end the
     * listening. Of the router's ([listening]) nothing an event makes it throw ends it either: the failure is logged
     * by its class, and the rows read at the turn's end are the truth about what was missed.
     */
    private suspend fun dispatch(scope: CoroutineScope, client: GatewayClient, event: GatewayFrame.Event, listening: Boolean) {
        try {
            routeEvent(scope, client, event)
        } catch (malformed: SerializationException) {
            // one frame the phone cannot read must not end the listening for the chat (M2.0)
            android.util.Log.w(TAG, "watch: event not read: ${event.frame.params.type}: ${malformed.javaClass.simpleName}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!listening) throw failure
            android.util.Log.w(TAG, "watch: event not routed: ${event.frame.params.type}: ${failure.javaClass.simpleName}")
        }
    }

    private suspend fun routeEvent(scope: CoroutineScope, client: GatewayClient, event: GatewayFrame.Event) {
        if (overTurn) {
            // BL-11: the events of a turn that is over by the rows read at its start go nowhere, up to its complete. The
            // turn's own state was reset where it was found over; a later turn the rows named meanwhile stays named
            if (event.frame.params.type == GatewayEvents.MESSAGE_COMPLETE) {
                overTurn = false
                if (!rowsNamedRunning) endTurn()
            }
            return
        }
        val out = target()
        when (event.frame.params.type) {
            GatewayEvents.MESSAGE_START -> {
                beginTurn(scope, client, turnIdOf(event))
            }
            GatewayEvents.REASONING_DELTA -> {
                markEvent(token = false)
                if (reasoningStarted == null) reasoningStarted = System.currentTimeMillis()
                out?.send(TypedChatUpdate.ReasoningDelta(event.payloadAs(ReasoningTextPayload.serializer()).text))
            }
            // thinking.delta is Hermes' live wait line (karga-dev #13): the quiet spinner text ("(｡•́︿•̀｡) pondering..."),
            // a rate-limit retry ("⏳ Rate limited — retrying in 30s (attempt 2/5)"), a silent provider it reconnects to,
            // a process lease it waits on. Not the model's reasoning, so it never joins the reasoning row (before this
            // it was dropped whole, and a rate-limited turn spun on "Thinking" in silence). It rewrites one line;
            // empty clears it.
            GatewayEvents.THINKING_DELTA ->
                event.payloadAs(ReasoningTextPayload.serializer()).text.let { text ->
                    if (text.isNotEmpty()) markEvent(token = false)
                    if (ownRunning) turnChannel?.send(TypedChatUpdate.Waiting(text)) else out?.send(TypedChatUpdate.Waiting(text))
                }
            GatewayEvents.MESSAGE_DELTA -> {
                markEvent(token = true)
                val started = reasoningStarted
                if (started != null && !reasoningEnded) {
                    reasoningEnded = true
                    out?.send(TypedChatUpdate.ReasoningFinished(maxOf(1L, (System.currentTimeMillis() - started) / 1000)))
                }
                val text = Gateway.decodeMessageDelta(event).text
                if (ownRunning) {
                    out?.send(TypedChatUpdate.Delta(text))
                } else {
                    // the server's stamp says where this piece belongs: another device's turn, joined from the server's
                    // rows, takes only the piece that comes after what the screen has (placeInStream)
                    val from = placeInStream(segmentOf(event), offsetOf(event), text.length)
                    if (from != null) out?.send(TypedChatUpdate.Delta(text, from))
                }
            }
            // a commentary beside tool calls closes the reply's segment: the answer streams as the next one, from offset 0
            GatewayEvents.MESSAGE_INTERIM -> if (!ownRunning) sealStream()
            GatewayEvents.TOOL_START -> markEvent(token = false).let {
                out?.send(TypedChatUpdate.ToolStarted(toolCallFromStart(event.payloadAs(ToolStartPayload.serializer()))))
            }
            GatewayEvents.TOOL_COMPLETE -> {
                // BL-22: the row opens with what the complete says came back (`result`, which every Hermes version
                // sends); `result_text` alone, which only /verbose adds, is read after it
                val done = event.payloadAs(ToolCompletePayload.serializer())
                out?.send(TypedChatUpdate.ToolFinished(done.toolId, toolDetailFromComplete(done)))
            }
            GatewayEvents.MESSAGE_COMPLETE -> {
                // BL-11: the end names the turn it ends. One that is not the turn named here is not this screen's to end: an
                // end a replay brings again, or a turn it never showed
                val ended = endedIdOf(event)
                if (ended != null && runningSentAs != null && ended != runningSentAs) return
                logTurn()
                val done = event.payloadAs(MessageCompletePayload.serializer())
                val failed = done.status == TurnStatus.ERROR || done.error != null
                // what went wrong, in Hermes' words: its error copy (a title, a Details line, a next step), else the
                // warning it sent with a reply it did finish (karga-dev #13)
                val reason = done.error?.trim()?.takeIf { it.isNotEmpty() } ?: done.failureReason?.trim()?.takeIf { it.isNotEmpty() }
                // the reply as the server finished it (karga #29): a turn that streamed none of it (one the bot sent as one
                // final message) shows it from here. The screen takes it only where nothing streamed onto the turn
                val final = if (failed) null else (done.text as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                // BL-21: the row the server gave the reply's last part, which Branch from here names; it goes before the end,
                // which takes the running turn's, and names nothing where the server named none
                val replyRow = done.persistedTurn?.finalAssistantRowId?.let { TypedChatUpdate.ReplyRow(it) }
                when {
                    // the phone's own turn that failed: said as Failed on the send's flow, with a prompt of its own steered
                    // into it; the channel then closes, so nothing goes to it after this. Before #13 it was closed with
                    // the failure as an exception, which the screen read as the user's Stop ("Reply interrupted").
                    failed && ownRunning -> {
                        turnChannel?.send(TypedChatUpdate.Failed(reason))
                        turnChannel?.close()
                    }
                    // the phone's own turn, a steered prompt or not: the channel is out's, and one end is for both
                    ownRunning -> {
                        if (final != null) turnChannel?.send(TypedChatUpdate.Reply(final))
                        if (replyRow != null) turnChannel?.send(replyRow)
                        turnChannel?.send(TypedChatUpdate.Complete)
                    }
                    failed -> {
                        // another device's turn that failed ends here too: its rows, read next, say what went wrong
                        out?.send(TypedChatUpdate.Failed(reason))
                        if (ownFollowsRunning) turnChannel?.send(TypedChatUpdate.Complete)
                    }
                    else -> {
                        if (final != null) out?.send(TypedChatUpdate.Reply(final))
                        if (replyRow != null) out?.send(replyRow)
                        out?.send(TypedChatUpdate.Complete)
                        if (ownFollowsRunning) turnChannel?.send(TypedChatUpdate.Complete)
                    }
                }
                endTurn()
                // another device's turn ended: its rows are the truth about what it said
                if (!lastTurnOwn && watchChannel != null) scope.launchQuietly { refreshRows(scope, client) }
            }
            // Hermes' background review summary: it follows the reply, so the listening goes on after Complete
            GatewayEvents.REVIEW_SUMMARY ->
                (if (lastTurnOwn) turnChannel else watchChannel)?.send(TypedChatUpdate.ReviewNotice(event.payloadAs(ReviewSummaryPayload.serializer()).text))
            // the goal's state lines ("↻ Continuing toward goal …", "✓ Goal achieved …") go to the goal banner (F20.04).
            // A fallback switch ("⚠ Fallback active: …", Hermes' own `fallback` kind) is a wait line on the turn: the
            // user must see which model answers while it runs (karga-dev #13); it replaces the quiet "Thinking" line.
            GatewayEvents.STATUS_UPDATE -> event.payloadAs(StatusUpdatePayload.serializer()).let { status ->
                when (status.kind) {
                    GOAL_STATUS_KIND -> goalStatusLines.tryEmit(status.text)
                    FALLBACK_STATUS_KIND -> if (ownRunning) turnChannel?.send(TypedChatUpdate.Waiting(status.text)) else out?.send(TypedChatUpdate.Waiting(status.text))
                }
            }
            else -> Unit
        }
    }

    /**
     * Reads the open chat's rows once more, off the event path, after a turn the screen did not stream from its start.
     * BL-06: read with the events held ([withEventsHeld]), for the turn that starts meanwhile streams pieces that are in
     * no row yet.
     */
    private suspend fun refreshRows(scope: CoroutineScope, client: GatewayClient): Boolean? {
        val stored = ownStored.value ?: return null
        val askedAt = System.nanoTime()
        var running: Boolean? = null
        try {
            withEventsHeld(scope, client, startsGoThrough = true) { answered ->
                // of the client the runtime serves now, as at a turn's start (karga #23)
                val resumed =
                    (clients.value ?: client).sessionResume(SessionResumeParams(sessionId = stored, source = "karga"), onAnswer = answered)
                rememberRuntime(resumed)
                sendRows(resumed, askedAt, running = resumed.result.running == true)
                running = resumed.result.running == true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "watch: rows not read: ${failure.javaClass.simpleName}")
        }
        return running
    }

    /**
     * The running turn ended, or the server says none runs: nothing is routed to it from here, and the next start names a
     * turn again. The flags a turn's life holds go with it: one still set afterwards would name a turn that ran unseen.
     */
    private fun endTurn() {
        if (ownRunning) ownQueuedPrompt = null
        // a start always comes before its complete: a flag still set here names a turn that ran unseen
        ownStartsNext = false
        rowsNamedRunning = false
        runningSentAs = null
        overTurn = false
        lastTurnOwn = ownRunning
        ownRunning = false
        ownFollowsRunning = false
        runningTurnId = null
        runningPrompt = null
        noticeRunning = false
        positionStream(null)
    }

    /** What Hermes asks for during the open chat's running turn (F11–F13), on the screen of that turn. */
    private suspend fun routePrompt(prompt: AgentPrompt) {
        // said once while it is open, by whatever lists it (the event, the replay, the rows): twice would
        // show a card that is answered already. A set of questions stays open across its answers: said again, it
        // would start over at the first
        val saidAlready = when (prompt) {
            is AgentPrompt.Approval -> approvals.putIfAbsent(prompt.srqId, prompt) != null
            is AgentPrompt.Clarify -> questions.putIfAbsent(prompt.srqId, prompt) != null
            is AgentPrompt.Secret, is AgentPrompt.Sudo -> secrets.putIfAbsent(prompt.srqId, prompt) != null
            else -> false
        }
        if (saidAlready) return
        cardOf(prompt)?.let { target()?.send(it) }
    }

    /**
     * The card of what Hermes asks for (F11–F13), as the screen of the running turn takes it; null for a request
     * that is none of these. A set of questions (Hermes asks 1-5) keeps its place: the first question opens the card,
     * each answer locks it and the next takes its place, so the card is of the question the set is at. (Before the
     * set was answered with nothing, which Hermes reads as decline-all.)
     */
    private fun cardOf(prompt: AgentPrompt): TypedChatUpdate? = when (prompt) {
        is AgentPrompt.Approval ->
            TypedChatUpdate.ApprovalAsked(
                TurnApproval(
                    requestId = prompt.srqId,
                    command = prompt.params.command,
                    reason = prompt.params.description,
                    allowSession = prompt.params.allowSession == true,
                    allowAlways = prompt.params.allowPermanent == true,
                ),
            )
        is AgentPrompt.Clarify -> {
            val only = prompt.params.questions.singleOrNull()
            if (only == null) {
                // a set said again (a reconnect) lists the answers locked so far: it goes on at the first question without one
                val set = clarifySets.getOrPut(prompt.srqId) { ClarifySequence(prompt.srqId, prompt.params.questions, prompt.params.answers) }
                set.locked(prompt.params.answers)
                TypedChatUpdate.QuestionAsked(turnQuestion(set.requestId, set.current, set.position, set.questions.size))
            } else {
                TypedChatUpdate.QuestionAsked(TurnQuestion(requestId = prompt.srqId, question = only.question, options = only.choices.orEmpty()))
            }
        }
        is AgentPrompt.Secret -> TypedChatUpdate.SecretAsked(TurnSecret(prompt.srqId, TurnSecretKind.Secret, prompt.params.prompt))
        is AgentPrompt.Sudo -> TypedChatUpdate.SecretAsked(TurnSecret(prompt.srqId, TurnSecretKind.Sudo, prompt.params.command))
        else -> null
    }

    /**
     * What the server still waits for in the running turn, as the answer about the chat lists it (`open_requests`:
     * karga #22). A question is in no transcript, so rows alone showed the turn without the card to answer (V,
     * 2026-12-14: back on the chat, "only Thinking, nothing to answer"). The client learns the listed requests from
     * the answer, so each is known here by its id; one it cannot read is skipped, as the replay skips it. Sent with
     * the rows, so the card is on the turn the moment the screen takes them, whatever order they arrive in.
     *
     * BL-54: a request of the chat asked after this answer was made is not in its list, and is open all the same: the
     * client knows it, for it takes down only what was open when the ask went out ([GatewayClient.sessionResume]).
     */
    private fun waitingCards(resumed: SessionResumeResult): List<TypedChatUpdate>? {
        val open = resumed.openRequests ?: return emptyList()
        val client = clients.value ?: return null
        val known = client.openPrompts().associateBy { it.srqId }
        val listed = open.mapNotNull { known[it.id] }
        val askedSince = known.values.filter { prompt -> promptSession(prompt) == resumed.sessionId && listed.none { it.srqId == prompt.srqId } }
        return (listed + askedSince).mapNotNull(::cardOf)
    }

    /** BL-70: what the open chat waits for as the client knows it now, for a screen that was still loading the chat when it was said. */
    override fun openCards(): List<TypedChatUpdate> =
        clients.value?.openPrompts().orEmpty().filter { isOpenChat(promptSession(it)) }.mapNotNull(::cardOf)

    /**
     * The request behind a card on screen. The card can be up before the request was routed here: it came with the rows
     * while the chat was being joined, and the request itself waits behind the join (BL-68: a tap in that moment was
     * lost without a word).
     */
    private inline fun <reified T : AgentPrompt.Active> openPrompt(requestId: String): T? =
        clients.value?.openPrompts()?.firstOrNull { it.srqId == requestId } as? T

    /** A request Hermes withdrew leaves the turn it was asked in; both screens drop it, and a card that is not there is nothing. */
    private suspend fun withdraw(id: String) {
        clients.value?.settled(id)
        val removed = listOf(approvals.remove(id), questions.remove(id), clarifySets.remove(id), secrets.remove(id))
        if (removed.any { it != null }) {
            turnChannel?.send(TypedChatUpdate.Withdrawn(id))
            watchChannel?.send(TypedChatUpdate.Withdrawn(id))
        }
    }

    override suspend fun interrupt(): Boolean {
        // the open chat's turn runs under its runtime id whether this phone started it or another device did (M2.0)
        val sessionId = runningSession ?: openRuntime ?: return false
        val client = clients.value ?: return false
        return try {
            client.sessionInterrupt(sessionId)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            false
        }
    }

    /**
     * Karga chats for the drawer (F17), newest first, or that they could not be read (BL-25). The bot's store on Hermes
     * 1.0.0, the live rows on an older gateway. No connection, a failure and a client replaced meanwhile answer
     * [ChatListRead.Failed], never an empty list, which reads as a cleared history; a list a page or a feed is missing
     * from is not whole.
     *
     * BL-25: the listing is the bot's on screen as it begins. Every request of it is asked for the bot on screen at that
     * moment, and it is up to a dozen: a switch of bots meanwhile would file one bot's pages under another's name. So
     * the bot is noted here, and an answer that lands for another fails the read.
     */
    override suspend fun chats(): ChatListRead {
        val client = awaitOnline() ?: return ChatListRead.Failed
        val bot = profile()
        return try {
            val listed = try {
                pins?.takeIf { onDefaultBot() }?.list()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Never silent: a pin-aware list that fails looks identical to "server doesn't support pins".
                android.util.Log.w(TAG, "chats: pin-aware list failed: ${failure.javaClass.simpleName}: ${failure.message}")
                null
            }
            if (!stillFor(client, bot)) return ChatListRead.Failed
            if (listed != null) return ChatListRead.Rows(listed)
            if (client.isSessionAuthority) return storedAndOpenChats(client, bot)
            return listedFor(client, bot, liveChats(client))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "chats: failed: ${failure.javaClass.simpleName}")
            ChatListRead.Failed
        }
    }

    /** BL-25: a listing begun for [bot] on [client] goes on only while that is still the bot on screen and the client served. */
    private fun stillFor(client: GatewayClient, bot: String): Boolean = profile() == bot && clients.value === client

    /** BL-25: the older wire's [rows] as a whole list, when the listing is still for the bot it began for; else a failure. */
    private fun listedFor(client: GatewayClient, bot: String, rows: List<ChatSummary>): ChatListRead =
        if (stillFor(client, bot)) ChatListRead.Rows(rows) else ChatListRead.Failed

    /**
     * Hermes up to 0.23.4's answer (karga-dev #26): its listing is the store's, and Hermes itself marks a chat Karga
     * opened. Kept as it was, for a server that still runs one.
     */
    private suspend fun liveChats(client: GatewayClient): List<ChatSummary> =
        client.sessionList(SessionListParams(limit = 50L)).sessions
            .filter { it.source == "karga" }
            .map { ChatSummary(id = it.id, title = it.title.ifBlank { it.preview ?: "" }, startedAt = it.startedAt ?: 0.0) }
            .filter { it.title.isNotBlank() }

    /**
     * karga-dev #30: what the drawer lists on Hermes 1.0.0, from the two feeds that together are the bot's store. The
     * stored pages ([storedChats]) list a chat of the phone's only once its last viewer has closed it, or when it is a
     * row from before 1.0.0: a chat this phone has just had is not among them until Hermes closes it, hours later by
     * its idle timeout or at its next start. Such a chat is open, and the open sessions the phone may read are the
     * live feed ([openChats]). So both are read: the open chats first, then the stored pages, each chat once. A feed
     * that fails leaves the other's chats, and the list is not whole ([joined]; BL-25). Each feed is asked for the bot
     * the listing began for ([bot], [stillFor]).
     */
    private suspend fun storedAndOpenChats(client: GatewayClient, bot: String): ChatListRead {
        val stored = storedChats(client, bot)
        if (!stillFor(client, bot)) return ChatListRead.Failed
        val open = openChats(client, bot)
        if (!stillFor(client, bot)) return ChatListRead.Failed
        return joined(open, stored)
    }

    /**
     * Both feeds as one list, the open chats first and each chat once (BL-25). A feed that failed leaves the other's
     * chats and the list is not whole; when neither read a chat and one failed, nothing was read: a failure, never an
     * empty store.
     */
    private fun joined(open: ChatListRead, stored: ChatListRead): ChatListRead {
        val read = listOf(open, stored).mapNotNull { it as? ChatListRead.Rows }
        val seen = HashSet<String>()
        val rows = read.flatMap { it.rows }.filter { seen.add(it.id) }
        val whole = read.size == 2 && read.all { it.whole }
        return if (rows.isEmpty() && !whole) ChatListRead.Failed else ChatListRead.Rows(rows, whole)
    }

    /**
     * The live feed's chats, one page of 200 (karga-dev #30): asked without the picker fields when those are refused.
     * A page that fails, is refused both ways or carries no result is [ChatListRead.Failed]: the stored pages are kept.
     */
    private suspend fun openChats(client: GatewayClient, bot: String): ChatListRead {
        for (picker in listOf(true, false)) {
            val response = try {
                client.request("session.list", StoredChats.liveParams(picker))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w(TAG, "chats: live page failed: ${failure.javaClass.simpleName}")
                return ChatListRead.Failed
            }
            if (!stillFor(client, bot)) return ChatListRead.Failed
            val refusal = response.frame.error
            if (refusal == null) {
                val result = response.frame.result ?: return ChatListRead.Failed
                val page = withContext(compute) { StoredChats.rows(result) }
                return ChatListRead.Rows(StoredChats.listed(listOf(page)))
            }
            android.util.Log.w(TAG, "chats: live page refused: ${refusal.code}")
        }
        return ChatListRead.Failed
    }

    /**
     * The bot's store, page by page behind `next_cursor` (karga-dev #26): the stored half of the drawer's list
     * (karga-dev #30), and a search's pages (BL-26) when [query] is given. Each page is asked for with its picker
     * fields, which carry a chat's last activity and its first prompt; a gateway that refuses them is asked again
     * without, and one that refuses the stored scope altogether gets the older call. A page that fails after the first
     * ends the listing with the pages read so far, not whole (BL-25); the first page's failure is the feed's. A page
     * that lands for another bot than [bot] fails the read.
     *
     * BL-26: with [query], the gateway searches title and id over the store (`session.list {query}`), and the cursor
     * is bound to it; a search has no older way to be asked, so its first page refused is the search's failure, and it
     * ends once [StoredChats.SEARCH_MATCHES] chats are found, whatever pages that took.
     */
    private suspend fun storedChats(client: GatewayClient, bot: String, query: String? = null): ChatListRead {
        var picker = true
        var pages = 0
        var cursor: String? = null
        val rows = ArrayList<List<StoredChats.Row>>(StoredChats.MAX_PAGES)
        while (pages < StoredChats.MAX_PAGES) {
            val response = try {
                client.request("session.list", StoredChats.params(cursor, picker, query))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w(TAG, "chats: stored page ${pages + 1} failed: ${failure.javaClass.simpleName}")
                if (pages == 0) throw failure
                return ChatListRead.Rows(StoredChats.listed(rows), whole = false)
            }
            if (!stillFor(client, bot)) return ChatListRead.Failed
            response.frame.error?.let { refusal ->
                android.util.Log.w(TAG, "chats: stored page ${pages + 1} refused: ${refusal.code}")
                // Only a first page can be asked another way: an older gateway, before the picker fields or the stored scope.
                if (pages == 0 && cursor == null) {
                    if (query != null) return ChatListRead.Failed
                    if (picker) {
                        picker = false
                        continue
                    }
                    return listedFor(client, bot, liveChats(client))
                }
                return ChatListRead.Rows(StoredChats.listed(rows), whole = false)
            }
            // no result on a page is a page that failed: the first leaves the feed nothing, a later one the pages so far
            val result = response.frame.result ?: return if (pages == 0) ChatListRead.Failed else ChatListRead.Rows(StoredChats.listed(rows), whole = false)
            rows += withContext(compute) { StoredChats.rows(result) }
            pages += 1
            if (query != null && StoredChats.listed(rows).size >= StoredChats.SEARCH_MATCHES) break
            cursor = StoredChats.nextCursor(result) ?: break
            if (!stillFor(client, bot)) return ChatListRead.Failed
        }
        return ChatListRead.Rows(StoredChats.listed(rows))
    }

    /**
     * BL-26: the bot's stored chats whose title or id holds [query], as the gateway searches them on Hermes 1.0's wire
     * (`session.list {scope: "stored", query}`: a substring, whatever the case, and one without punctuation finds a
     * title with it; never the preview, which names a chat Hermes left untitled). [StoredChats.searchQuery] is what goes
     * on the wire: trimmed, and cut to the gateway's 200 characters. An open chat is not among them (the listing's live
     * feed is). A wire without the session authority, a refusal, no connection and a bot switched meanwhile answer
     * [ChatListRead.Failed]; no match is [ChatListRead.Rows] with none. A page after the first that fails leaves the
     * matches read so far, not whole.
     */
    override suspend fun searchChats(query: String): ChatListRead {
        val needle = StoredChats.searchQuery(query) ?: return ChatListRead.Failed
        val client = awaitOnline() ?: return ChatListRead.Failed
        if (!client.isSessionAuthority) return ChatListRead.Failed
        val bot = profile()
        return try {
            storedChats(client, bot, needle)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "chats: search failed: ${failure.javaClass.simpleName}")
            ChatListRead.Failed
        }
    }

    override suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): com.karga.android.ui.chat.ChatPinResult = try {
        pins?.takeIf { onDefaultBot() }?.set(chat, pinned, requestKey) ?: com.karga.android.ui.chat.ChatPinResult.Unavailable
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        com.karga.android.ui.chat.ChatPinResult.Unconfirmed
    }

    override suspend fun exportChat(chat: ChatSummary): com.karga.android.ui.chat.ChatExportResult = try {
        pins?.takeIf { onDefaultBot() }?.export(chat) ?: com.karga.android.ui.chat.ChatExportResult.Unavailable
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        com.karga.android.ui.chat.ChatExportResult.Unconfirmed
    }

    private val renameRpc = StoredChatRenameRpc()
    private val deleteRpc = StoredChatDeleteRpc()

    /** BL-21: Branch from here's writes, each kept under the key the screen gives its attempt. */
    private val branchRpc = ReplyBranchRpc()

    /** BL-21: Hermes 1.0's session authority, which names each row: the only wire that branches a chat at a reply. */
    override fun branchesAtRows(): Boolean = clients.value?.isSessionAuthority == true

    /**
     * BL-21: copies the chat on screen up to its row [row] into a new chat ([ReplyBranchRpc]), on the socket as it is
     * now. The chat is the record's, by its runtime id: a new chat nothing was sent into has no rows to branch at, and
     * a chat whose record is gone is not opened anew for it. A wire without the session authority is Unsupported at
     * once. A lost answer, a socket that went and a chat that will not settle are Unconfirmed: the write stays under
     * its key, for the next tap.
     */
    override suspend fun branchAt(row: Long, requestKey: String): ChatBranchResult {
        // K37: a wire without the session authority has no such write, and none other is tried; it is not read for a fence either
        if (clients.value?.isSessionAuthority != true) return ChatBranchResult.Unsupported
        val client = awaitOnline() ?: return ChatBranchResult.Unconfirmed
        val own = settledSession() ?: return ChatBranchResult.Unsupported
        val bound = client.boundRequests() ?: return ChatBranchResult.Unconfirmed
        val fences = object : ReplyBranchRpc.Fences {
            override fun fence(sessionId: String): GatewayClient.SessionFence? = client.sessionFence(sessionId)

            override fun learn(sessionId: String, revision: Long, generation: Long) =
                client.updateSessionFence(sessionId, revision, generation, authoritative = false)

            override suspend fun reread(sessionId: String): String {
                val snapshot = resumeSnapshot(client, sessions.own()?.storedSessionId ?: sessionId)
                return snapshot?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: sessionId
            }

            override suspend fun recover(): String = recoverStaleSession(client)
        }
        return try {
            branchRpc.branch(
                GatewayClient.BoundRequests(bound.connection) { method, params ->
                    check(clients.value === client)
                    bound.request(method, params)
                },
                own.runtimeSessionId,
                row,
                requestKey,
                fences,
            )
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ChatBranchResult.Unconfirmed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "branchAt: unconfirmed: ${failure.javaClass.simpleName}")
            ChatBranchResult.Unconfirmed
        }
    }

    override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult {
        val client = awaitOnline() ?: return ChatRenameResult.Unconfirmed
        val bound = client.boundRequests() ?: return ChatRenameResult.Unconfirmed
        return try {
            renameRpc.rename(GatewayClient.BoundRequests(bound.connection) { method, params ->
                check(clients.value === client)
                bound.request(method, params)
            }, id, title, requestKey)
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ChatRenameResult.Unconfirmed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "renameChat: failed: ${failure.javaClass.simpleName}")
            ChatRenameResult.Unconfirmed
        }
    }

    override fun madeWhole(letters: Int) {
        // the count alone, never the text
        android.util.Log.w(TAG, "reply: $letters letters had not reached the screen at its end; taken from the server's text")
    }

    /**
     * K37: authority Branch replaces the legacy whole-session branch; there is no fallback to it.
     * It rides the owner leg over the signed HTTP route, so it needs no live dashboard session (a
     * cold chat can be branched). The phone sends only the stored id and the request key it retains
     * per attempt; the bridge holds the fence and makes an exact retry replay the same child.
     */
    override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = try {
        pins?.takeIf { onDefaultBot() }?.branch(parentId, requestKey) ?: ChatBranchResult.Unsupported
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ChatBranchResult.Unconfirmed
    }

    /**
     * Opens a stored chat (F17): resumes it on the server, makes it the current chat, and says what came of it
     * ([ChatOpen]). The chat becomes the current one only if this open is still the wanted one when its answer arrives
     * ([wanted]): an answer that lost to another open, a new chat or a forget writes nothing, so the port and the screen
     * always name the same chat. Without a connection it answers [ChatOpen.NotConnected] at once and asks nothing:
     * the caller asks again once the socket is up.
     */
    override suspend fun openChat(id: String): ChatOpen {
        val mine = ++wanted
        // BL-11: from here a message sent while the chat loads is kept for that chat
        openingKey.value = id
        val client = onlineNow() ?: return notConnected(mine)
        val opened = try {
            settleChat(client, SessionStore.OwnSession(storedSessionId = id, runtimeSessionId = id), mine)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "openChat: failed: ${failure.javaClass.simpleName}")
            notOpened(failure)
        }
        // the chat is the port's own now (the settle cleared the key), or this open is over: nothing is kept for it any more
        if (opened !is ChatOpen.Opened && opened != ChatOpen.NotConnected && wanted == mine) openingKey.value = null
        return opened
    }

    /**
     * The resume that settles a stored chat as the current one: the one read of [openChat] and [history] (BL-10), and
     * the chat's rows as turns. [settling] is held for one ask at a time, and for the rows made of its answer, so that
     * a read for the chat on screen that fires meanwhile waits for it and then asks for this chat's session, not for
     * the chat that was on screen before; and that the follower's join ([awaitSettled]) and the screen's open both
     * have the rows before any of the join's updates can reach the screen (BL-10). Between two asks the lock is let go:
     * the waits are outside it, and before each new ask [wanted] is compared, so an open that was overtaken meanwhile
     * (another open, a new chat, a forget) gives up and holds nothing ([ChatOpen.Failed] with no reason); one that lost
     * as its answer arrived writes nothing, so the port and the screen always name the same chat, and a later join finds
     * no transcript of the chat that lost. BL-09: the answer is kept for the join that follows, which asks without the
     * rows. [base] is the chat's record as it is kept: asked by its stored id, kept with its title and the runtime id
     * the server gives the chat now.
     *
     * @throws RpcException a refusal that stands
     */
    private suspend fun settleChat(client: GatewayClient, base: SessionStore.OwnSession, mine: Long): ChatOpen {
        // this open attaches the chat now: no re-attach has to, and no open that waited for the connection is left (BL-10 r2)
        awaitingOpen = -1L
        openingChat = mine
        try {
            return askedUntilSettled(client, SessionResumeParams(sessionId = base.storedSessionId, source = "karga"), base, mine)
        } finally {
            // an open that was overtaken ends after the next one began, and takes nothing from it
            if (openingChat == mine) openingChat = -1L
        }
    }

    /** [settleChat]'s asks, one lock at a time. */
    private suspend fun askedUntilSettled(client: GatewayClient, params: SessionResumeParams, base: SessionStore.OwnSession, mine: Long): ChatOpen {
        var again = 0
        while (true) {
            val settled: Any? = settling.withLock {
                if (wanted != mine) return@withLock LOST
                val read = TranscriptRead(base.storedSessionId)
                val resumed = try {
                    readTranscript(client, params, read.answered)
                } catch (refused: RpcException) {
                    // a resume the server could not answer now (`runtime_draining`, the store unavailable) is asked again
                    // after 2, 4 and 8 s, as a prompt is ([submitUntilTaken]), and the fourth refusal stands: a resume is a
                    // read, so asking again costs nothing
                    if (refused.refusal() != Refusal.TryLater || again == RETRY_WAITS_MS.size) throw refused
                    android.util.Log.w(TAG, "resume refused for now, asking again in ${RETRY_WAITS_MS[again]} ms")
                    again++
                    return@withLock AGAIN
                }
                if (wanted != mine) return@withLock LOST
                read.resumed = resumed
                // the chat is the current one from here: a turn its rows show running is followed, unless a send's flow takes it still
                followWhatRuns()
                read.calling = client.replayStamp(resumed.result.sessionId)?.calling
                read.stored = resumed.result.storedSessionId ?: base.storedSessionId
                transcriptRead = read
                remember(base.copy(storedSessionId = read.stored, runtimeSessionId = resumed.result.sessionId, mintedShell = false))
                openChat.value = read.stored
                ownStored.value = openChat.value
                openingKey.value = null
                openRuntime = resumed.result.sessionId
                // BL-24: a send of the chat before, opened over as its reply runs, keeps running in its own chat: its session
                // is the chat on screen's no more, whatever runs in the chat opened, so nothing of it is routed or marked
                // as on screen from here
                if (runningSession != null && runningSession != resumed.result.sessionId) runningSession = null
                // the chat's turn that runs is shown from these rows: a piece that streams next continues from their end
                if (resumed.result.running == true) positionStream(resumed.result.inflight?.assistant)
                rowsDelivered = true
                android.util.Log.i(TAG, "chat settled messages=${resumed.result.messages.size}")
                // the pictures this phone kept for the chat's rows go back on their messages (F19.05, issue #4)
                val rows = rowsOf(resumed, read.stored, JOINED_TURN_ID).turns
                ChatOpen.Opened(rows, ids = resumed.ids.takeIf { it.listed })
            }
            when (settled) {
                LOST -> return ChatOpen.Failed(null)
                AGAIN -> delay(RETRY_WAITS_MS[again - 1])
                else -> return settled as ChatOpen
            }
        }
    }

    /**
     * One ask for a chat's transcript (BL-10). One the server did not answer in time is asked once more before it
     * stands (Hermes builds the chat's agent inside `session.resume`: a long chat on a slow provider can take more than
     * the request's 30 s). [answered] runs where the answer arrives, before its rows are made elsewhere (BL-06).
     *
     * @throws RpcException the server's refusal
     */
    private suspend fun readTranscript(client: GatewayClient, params: SessionResumeParams, answered: () -> Unit): Gateway.ResumeAnswer = try {
        client.sessionResume(params, onAnswer = answered)
    } catch (slow: RpcTimeoutException) {
        android.util.Log.w(TAG, "resume not answered in time, asking again")
        client.sessionResume(params, onAnswer = answered)
    }

    /** No connection for the open [mine]: the controller asks again once the socket is up, and that resume attaches the chat, so no re-attach has to (BL-10 r2). */
    private fun notConnected(mine: Long): ChatOpen {
        awaitingOpen = mine
        return ChatOpen.NotConnected
    }

    /** What a failure to resume a chat leaves for the screen: no connection is [ChatOpen.NotConnected] (the caller asks again once the socket is up); a refusal stands, in Hermes' words. */
    private fun notOpened(failure: Exception): ChatOpen = when (failure) {
        is NotConnectedException, is ConnectionLostException, is ClientStoppedException -> ChatOpen.NotConnected
        is RpcException -> ChatOpen.Failed(failure.refusalText())
        else -> ChatOpen.Failed(null)
    }

    /** The client once its connection is up, or null after [HISTORY_WAIT_MS]. A client object exists before its socket does. */
    private suspend fun awaitOnline(): GatewayClient? = withTimeoutOrNull(HISTORY_WAIT_MS) {
        val live = clients.filterNotNull().first()
        live.status.first { it is TransportStatus.Online }
        live
    }

    /**
     * The client the runtime serves once its connection is up, for as long as the caller runs: [awaitOnline] without
     * its limit, for a chat's follower (BL-08). The client published when the socket comes up, the one served then.
     */
    private suspend fun awaitOnlineUnchecked(): GatewayClient? {
        val live = clients.filterNotNull().first()
        live.status.first { it is TransportStatus.Online }
        return clients.value ?: live
    }

    /**
     * The resumed transcript as turns ([ResumedRows]), with the pictures this phone kept for the chat's rows back on
     * their messages (F19.05, issue #4) and the turn that runs marked as such (M2.0): every path that reads a transcript
     * goes through here, so none shows the server's plumbing, and a turn in flight is never a finished, empty reply.
     * [calling] is what the raw answer's last row said of the turn (BL-04): the newest answer's unless the caller names
     * the one whose rows these are.
     */
    private suspend fun rowsOf(answer: Gateway.ResumeAnswer, storedSessionId: String, turnId: String, calling: Boolean? = clients.value?.replayStamp(answer.result.sessionId)?.calling): ResumedRows {
        filePictures(answer, storedSessionId)
        val kept = sentPictures?.kept(storedSessionId).orEmpty()
        // the rows are mapped on compute: the lambda reads the kept pictures alone, and nothing of the router
        return withContext(compute) {
            resumedRows(answer.result, turnId, calling, ids = answer.ids) { rowId, refs -> sentAttachments(kept[rowId].orEmpty(), refs) }
        }
    }

    /**
     * Keeps the pictures of a sent message with the row the server filed it under (F19.05, issue #4): the transcript
     * names that row when the chat is reopened, and the pill is drawn again from what was kept here. Nothing is kept
     * when the server named no row or this phone has no stored session for the chat.
     */
    private suspend fun keepPictures(rowId: Long?, pictures: List<SentPicture>) {
        val store = sentPictures ?: return
        if (rowId == null || pictures.isEmpty()) return
        store.keep(sessions.own()?.storedSessionId ?: return, rowId, pictures)
    }

    /**
     * BL-12: the pictures of the phone's own messages whose admission named no row, by the id each went out under. Bounded
     * ([UNFILED_PICTURES]): a message whose row never comes (a chat left before it was filed) must not keep its thumbnails
     * for the port's life.
     */
    private val unfiledPictures = LinkedHashMap<String, List<SentPicture>>()

    /**
     * BL-12: files those pictures under the rows that hold their messages. Hermes 1.0's answer to a submit names no row
     * (`user_row_id` is in no `AdmissionReceipt`), so [keepPictures] could keep nothing there and a reopened chat drew
     * the user's picture rows as name-only tiles; its rows do say which message each is (`display_metadata.submission_id`,
     * [Gateway.ResumeIds.rowIds]), and the first rows read that hold a message are its.
     */
    private suspend fun filePictures(answer: Gateway.ResumeAnswer, storedSessionId: String) {
        val store = sentPictures ?: return
        if (unfiledPictures.isEmpty()) return
        val rowIds = answer.ids.rowIds ?: return
        answer.result.messages.forEachIndexed { index, row ->
            val rowId = row.rowId ?: return@forEachIndexed
            rowIds.getOrNull(index)?.forEach { id -> unfiledPictures.remove(id)?.let { store.keep(storedSessionId, rowId, it) } }
        }
    }

    /** The client when its socket is up right now, or null at once — where [awaitOnline] would wait [HISTORY_WAIT_MS]. */
    private fun onlineNow(): GatewayClient? = clients.value?.takeIf { it.status.value is TransportStatus.Online }

    /**
     * One setting change (the reasoning switch, the effort pick), answered as what the server did with it. Hermes'
     * refusal is a refusal. No socket, a lost reply, a dropped connection: unconfirmed — the frame may have landed, so
     * nothing is claimed, the switch stays where it was put, and the chat sends it again when the connection is back.
     * A socket that is not up is unconfirmed at once: a toggle held for [HISTORY_WAIT_MS] to learn that reads as frozen.
     */
    private suspend fun settingChange(what: String, send: suspend (GatewayClient) -> GatewayFrame.Response): SettingResult {
        val client = onlineNow() ?: return SettingResult.Unconfirmed
        return try {
            send(client).resultAs(kotlinx.serialization.json.JsonElement.serializer())
            SettingResult.Taken
        } catch (refused: RpcException) {
            android.util.Log.w(TAG, "$what: Hermes refused: ${refused.code} ${refused.message}")
            SettingResult.Refused
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "$what: unconfirmed: ${failure.javaClass.simpleName}")
            SettingResult.Unconfirmed
        }
    }

    /** A Hermes setting, read only (Settings, F24). Null when it cannot be read. */
    /**
     * karga-dev #21: pictures staged on another session are attached to this one before the prompt goes. The server
     * restarted since they were staged, or the chat was opened again: what the old session held is gone. The older wire
     * alone (BL-12): there the server queues what was staged per session, and a prompt takes whatever its session holds.
     */
    private suspend fun restage(client: GatewayClient, sessionId: String) {
        val stale = stagedPictures.filterValues { it.session != sessionId }
        for ((old, picture) in stale) {
            val again = client.imageAttachBytes(sessionId, picture.bytes, picture.name)
            stagedPictures.remove(old)
            again.path?.let { stagedPictures[it] = picture.copy(session = sessionId) }
        }
    }

    /**
     * BL-12: the message's pictures go up once more, each by its bytes as [attach] takes them, for a submit Hermes
     * refused because it no longer had their paths, or for a new chat. Null when one has no bytes left (a message that
     * came back from the outbox) or the server took none: nothing can go up for the message, and the refusal stands.
     */
    private suspend fun uploadAgain(client: GatewayClient, sessionId: String, up: List<StagedAttachment>): List<StagedAttachment>? = up.map { item ->
        val held = item.held ?: return null
        // BL-12: bytes the outbox kept are read here, when they go up, on io
        val bytes = held.bytes() ?: return null
        val again = client.imageAttachBytes(sessionId, bytes, item.attachment.name)
        if (!again.attached || again.path == null || again.mime == null) return null
        item.copy(path = again.path, mime = again.mime)
    }

    /**
     * Stages a file or photo for the next prompt in this chat (F19). An image has no text reference; a file has one.
     * BL-12: with no socket up nothing is asked, and the answer is [AttachOutcome.Lost] at once, as it is for an upload the
     * connection cut: the caller keeps the picture for its message, which puts it up inside its send. What the server
     * would not take is [AttachOutcome.Refused].
     */
    override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome {
        val client = onlineNow() ?: return AttachOutcome.Lost
        return try {
            withSessionRetry(client) { sessionId ->
                if (mime.startsWith("image/")) {
                    val result = client.imageAttachBytes(sessionId, bytes, name)
                    if (result.attached) {
                        // karga-dev #21, the older wire: the server's place for the picture is kept, so the chip's cross can take it
                        // off again and the prompt can stage it on another session. BL-12: on the wire of ids the message
                        // holds its own pictures, with their bytes; the port keeps no list of its own there
                        if (!client.isSessionAuthority) result.path?.let { stagedPictures[it] = StagedPicture(sessionId, name, bytes) }
                        AttachOutcome.Up(null, result.path, result.mime)
                    } else AttachOutcome.Refused
                } else {
                    val result = client.fileAttach(sessionId, bytes, name, mime)
                    if (result.attached) AttachOutcome.Up(result.refText) else AttachOutcome.Refused
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // BL-12: an upload lost with the connection is no refusal: nothing went up whole, and the bytes are still the phone's
            if (failure.lostAnswer()) return AttachOutcome.Lost
            android.util.Log.w(TAG, "attach: refused: ${failure.javaClass.simpleName}")
            AttachOutcome.Refused
        }
    }

    /**
     * karga-dev #21: takes an attached picture off the server's session (`image.detach`), so the chip's cross removes it
     * there too. True only on an answer that says so: Hermes answers `ok` with `detached` true or false, and `4001
     * session not found` for a chat it no longer holds in memory (a quiet one: a session that is not mid-turn is
     * dropped shortly after its socket goes or its last call). An error is thrown here, so [withSessionRetry] resumes
     * the chat and asks again; a refusal that stays is false, and the picture is still staged: it goes with the next
     * message, as the notice then says.
     */
    override suspend fun detach(path: String): Boolean {
        val client = awaitOnline() ?: return false
        return try {
            val gone = withSessionRetry(client) { sessionId ->
                val response = client.request("image.detach", buildJsonObject {
                    put("session_id", sessionId)
                    put("path", path)
                })
                response.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
                val detached = (response.frame.result as? JsonObject)?.get("detached")?.jsonPrimitive?.booleanOrNull
                if (detached != true) android.util.Log.w(TAG, "detach: the server did not confirm it: detached=$detached")
                detached == true
            }
            if (gone) stagedPictures.remove(path)
            gone
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "detach: failed: ${failure.javaClass.simpleName}")
            false
        }
    }

    /**
     * The model Hermes is set to use for new chats. Reads `profiles.describe` first so a write through
     * `profiles.configure` is seen at once, then falls back to `config.get provider` on servers without it.
     * Null when it cannot be read; nothing is guessed.
     */
    override suspend fun defaultModel(): String? {
        val client = awaitOnline() ?: return null
        val name = profile().trim().ifEmpty { "default" }
        try {
            val described = client.request("profiles.describe", buildJsonObject { put("name", name) }).frame
            if (described.error == null) {
                described.result?.jsonObject?.get("model")?.jsonObject?.get("default")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // fall back to config.get provider below
        }
        return try {
            val result = client.request("config.get", buildJsonObject { put("key", "provider") }).frame.result?.jsonObject
            result?.get("model")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "defaultModel: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /**
     * Steers the running turn (session.steer). The server answers "queued" when the text joins the turn, and "rejected"
     * when no turn is running; a refusal or a failure leaves the draft to the user.
     */
    override suspend fun steer(text: String): SteerResult {
        val client = awaitOnline() ?: return SteerResult.Failed
        val sessionId = runningSession ?: return SteerResult.NotRunning
        return try {
            val result = client.request("session.steer", buildJsonObject {
                put("session_id", sessionId)
                put("text", text)
            }).frame.result?.jsonObject
            when (result?.get("status")?.jsonPrimitive?.contentOrNull) {
                "queued" -> SteerResult.Queued
                "rejected" -> SteerResult.NotRunning
                else -> SteerResult.Failed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "steer: failed: ${failure.javaClass.simpleName}")
            SteerResult.Failed
        }
    }

    /** The models the server can use (F18.02, model.options), with the model this chat uses now. Null when they cannot be read. */
    override suspend fun modelChoices(): ModelChoices? {
        val client = awaitOnline() ?: return null
        val sessionId = settledSession()?.runtimeSessionId
        return try {
            // the same listing Telegram's picker is built from: the providers the user logged in to or set up in Hermes.
            // The answer is read and its rows made on compute; nothing of the router is touched there
            val answer = client.request("model.options", KargaModelMenu.optionsParams(sessionId))
            withContext(compute) {
                val options = answer.resultAs(com.karga.android.domain.ModelOptions.serializer())
                ModelChoices(
                    current = options.model,
                    provider = options.provider,
                    rows = modelChoiceRows(options),
                    providers = modelProviders(options),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "modelChoices: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    private data class ModelConfirmKey(val sessionId: String, val model: String, val providerSlug: String, val effort: String?)
    private data class PendingModelConfirm(val token: String, var sent: Boolean)
    private data class ModelMutationKey(
        val sessionId: String,
        val model: String,
        val providerSlug: String,
        val effort: String?,
        val confirmToken: String?,
    )
    private data class RetainedModelMutation(val requestId: String, val expectedRevision: Long, val expectedGeneration: Long)

    private val pendingModelConfirms = ConcurrentHashMap<ModelConfirmKey, PendingModelConfirm>()
    private val retainedModelMutations = ConcurrentHashMap<ModelMutationKey, RetainedModelMutation>()

    /**
     * Switches this chat's model (F18.03). On Hermes 1.0.0's canonical session authority this is `session.mutate`
     * (`operation: "model"`, revision- and generation-fenced, retry-idempotent via a retained `request_id`). Older
     * gateways without session authority still receive `config.set key=model`. [effort] is carried over so the chat
     * keeps its reasoning level across the switch (K74).
     */
    override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? {
        val client = awaitOnline() ?: return ModelSwitch.Unconfirmed
        val cleanModel = model.trim()
        val cleanProvider = providerSlug.trim()
        return try {
            val sessionId = sessionFor(client)
            if (client.isSessionAuthority || client.sessionFence(sessionId) != null) {
                mutateModel(client, sessionId, cleanModel, cleanProvider, effort, confirm)
            } else {
                val legacyValue = com.karga.android.domain.ModelPicker.switchValue(cleanModel, cleanProvider, effort)
                val legacy = legacyModelSwitch(client, cleanModel, legacyValue, confirm)
                if (legacy is ModelSwitch.Refused && legacy.reason == "use_session_mutation_model") {
                    mutateModel(client, sessionFor(client), cleanModel, cleanProvider, effort, confirm)
                } else {
                    legacy
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "switchModel: unconfirmed: ${failure.javaClass.simpleName}")
            ModelSwitch.Unconfirmed
        }
    }

    /**
     * Makes the model and optional effort the default for new chats (F18.05–F18.07, K54): writes the profile default
     * through `profiles.configure` (which enforces Hermes' selection guards) and, when an effort is given, writes the
     * profile default reasoning level through `config.set {key: "reasoning", scope: "global"}`. Falls back to legacy
     * `config.set key=model --global` only when the server has no `profiles.configure` (`-32601`).
     */
    override suspend fun setDefaultModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? {
        val client = awaitOnline() ?: return ModelSwitch.Unconfirmed
        val cleanModel = model.trim()
        val cleanProvider = providerSlug.trim()
        if (cleanModel.isEmpty() || cleanProvider.isEmpty()) {
            return ModelSwitch.Refused(reason = "model_resolution_failed")
        }
        return try {
            val response = client.request("profiles.configure", buildJsonObject {
                put("name", profile().trim().ifEmpty { "default" })
                put("model", cleanModel)
                put("provider", cleanProvider)
                put("confirm_expensive_model", confirm)
            })
            val error = response.frame.error
            if (error != null) {
                if (error.code == METHOD_NOT_FOUND) {
                    return legacyModelSwitch(
                        client,
                        cleanModel,
                        com.karga.android.domain.ModelPicker.defaultSwitchValue(cleanModel, cleanProvider, effort),
                        confirm,
                    )
                }
                android.util.Log.w(TAG, "setDefaultModel: profiles.configure refused: ${error.code} ${error.message}")
                return ModelSwitch.Refused(errorReason(error), errorDetail(error) ?: error.message)
            }
            val result = response.frame.result?.jsonObject ?: return ModelSwitch.Unconfirmed
            if (result["confirm_required"]?.jsonPrimitive?.booleanOrNull == true) {
                return ModelSwitch.NeedsConfirmation(result["confirm_message"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
            val appliedModel = result["applied"]?.jsonObject?.get("model")?.jsonPrimitive?.booleanOrNull
            if (appliedModel != true) {
                return ModelSwitch.Refused(reason = "model_resolution_failed")
            }
            val carried = com.karga.android.domain.ModelPicker.carriedEffort(effort)
            if (carried != null) {
                withSessionRetry(client) { sessionId ->
                    val effortReply = client.request("config.set", buildJsonObject {
                        put("key", "reasoning")
                        put("session_id", sessionId)
                        put("value", carried)
                        put("scope", "global")
                    })
                    effortReply.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
                    effortReply
                }
            }
            ModelSwitch.Switched(model = cleanModel, deferred = false)
        } catch (refused: RpcException) {
            android.util.Log.w(TAG, "setDefaultModel: Hermes refused: ${refused.code} ${refused.rpcMessage}")
            ModelSwitch.Refused(errorReason(refused), errorDetail(refused))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "setDefaultModel: unconfirmed: ${failure.javaClass.simpleName}")
            ModelSwitch.Unconfirmed
        }
    }

    /** Canonical `session.mutate` (`operation: "model"`) with retained `request_id`, confirm token, and one fence/stale retry. */
    private suspend fun mutateModel(
        client: GatewayClient,
        initialSessionId: String,
        model: String,
        providerSlug: String,
        effort: String?,
        confirm: Boolean,
    ): ModelSwitch {
        var sessionId = initialSessionId
        var fence = client.sessionFence(sessionId)
        if (fence == null) {
            val snap = try {
                resumeSnapshot(client, sessions.own()?.storedSessionId ?: sessionId)
            } catch (refused: RpcException) {
                // BL-07: the server does not hold the chat under the phone's id, or this socket is not attached to it:
                // resumed once more from the stored id, under the classifier; a chat that is gone for good is a refusal
                // of the switch, never a new chat
                if (refused.refusal() == Refusal.Gone || refused.refusal() == Refusal.AttachFirst) {
                    sessionId = try {
                        recoverStaleSession(client)
                    } catch (gone: RpcException) {
                        return ModelSwitch.Refused(errorReason(gone), errorDetail(gone))
                    }
                    fence = client.sessionFence(sessionId)
                    if (fence == null) resumeSnapshot(client, sessionId) else null
                } else {
                    android.util.Log.w(TAG, "mutateModel: resume refused: ${refused.code} ${refused.rpcMessage}")
                    return ModelSwitch.Refused(errorReason(refused), errorDetail(refused))
                }
            }
            snap?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { sessionId = it }
            fence = client.sessionFence(sessionId)
                ?: return legacyModelSwitch(
                    client,
                    model,
                    com.karga.android.domain.ModelPicker.switchValue(model, providerSlug, effort),
                    confirm,
                )
        }
        val carried = com.karga.android.domain.ModelPicker.carriedEffort(effort)
        for (attempt in 0..1) {
            val currentFence = fence ?: return ModelSwitch.Unconfirmed
            val confirmKey = ModelConfirmKey(sessionId, model, providerSlug, carried)
            val pendingConfirm = pendingModelConfirms[confirmKey]
            val confirmToken = if (pendingConfirm != null && (confirm || pendingConfirm.sent)) {
                pendingConfirm.sent = true
                pendingConfirm.token
            } else {
                null
            }
            val mutationKey = ModelMutationKey(sessionId, model, providerSlug, carried, confirmToken)
            val retained = retainedModelMutations.getOrPut(mutationKey) {
                RetainedModelMutation(
                    requestId = UUID.randomUUID().toString(),
                    expectedRevision = currentFence.revision,
                    expectedGeneration = currentFence.executionGeneration,
                )
            }
            val payload = com.karga.android.domain.ModelPicker.mutationPayload(model, providerSlug, carried, confirmToken)
            val response = try {
                client.request("session.mutate", buildJsonObject {
                    put("session_id", sessionId)
                    put("request_id", retained.requestId)
                    put("expected_revision", retained.expectedRevision)
                    put("expected_generation", retained.expectedGeneration)
                    put("operation", "model")
                    put("payload", payload)
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Ambiguous transport failure: keep the retained request_id (and sent confirm token) so a retry replays verbatim.
                android.util.Log.w(TAG, "mutateModel: unconfirmed: ${failure.javaClass.simpleName}")
                return ModelSwitch.Unconfirmed
            }

            val error = response.frame.error
            if (error != null) {
                retainedModelMutations.remove(mutationKey)
                settleModelConfirm(confirmKey, confirmToken)
                if (error.code == METHOD_NOT_FOUND) {
                    return legacyModelSwitch(
                        client,
                        model,
                        com.karga.android.domain.ModelPicker.switchValue(model, providerSlug, effort),
                        confirm,
                    )
                }
                val reason = errorReason(error)
                val detail = errorDetail(error)
                android.util.Log.w(TAG, "mutateModel: Hermes refused: ${error.code} $reason")
                if (attempt == 0 && isFenceRefusal(reason)) {
                    val data = error.data as? JsonObject
                    val freshRev = data?.get("revision")?.jsonPrimitive?.longOrNull
                    val freshGen = data?.get("execution_generation")?.jsonPrimitive?.longOrNull
                    if (freshRev != null && freshGen != null) {
                        client.updateSessionFence(sessionId, freshRev, freshGen, authoritative = true)
                    } else {
                        val snap = try {
                            resumeSnapshot(client, sessions.own()?.storedSessionId ?: sessionId)
                        } catch (refused: RpcException) {
                            return ModelSwitch.Refused(errorReason(refused), errorDetail(refused))
                        }
                        snap?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { sessionId = it }
                    }
                    fence = client.sessionFence(sessionId)
                    continue
                }
                // the server does not hold the chat under the phone's id, or this socket is not attached to it (BL-07):
                // resumed once, and the mutation asked again; one that is gone for good refuses the switch
                if (attempt == 0 && (error.refusal() == Refusal.Gone || error.refusal() == Refusal.AttachFirst)) {
                    sessionId = try {
                        recoverStaleSession(client)
                    } catch (refused: RpcException) {
                        return ModelSwitch.Refused(errorReason(refused), errorDetail(refused))
                    }
                    fence = client.sessionFence(sessionId)
                    if (fence == null) {
                        val snap = try {
                            resumeSnapshot(client, sessionId)
                        } catch (refused: RpcException) {
                            return ModelSwitch.Refused(errorReason(refused), errorDetail(refused))
                        }
                        snap?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { sessionId = it }
                        fence = client.sessionFence(sessionId)
                    }
                    continue
                }
                return ModelSwitch.Refused(reason, detail)
            }

            retainedModelMutations.remove(mutationKey)
            settleModelConfirm(confirmKey, confirmToken)
            val result = response.frame.result?.jsonObject ?: return ModelSwitch.Unconfirmed
            val status = result["status"]?.jsonPrimitive?.contentOrNull
            val needsConfirm = status == "confirmation_required" || result["confirm_required"]?.jsonPrimitive?.booleanOrNull == true
            if (needsConfirm) {
                val token = result["confirm"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val message = result["confirm_message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (token != null) pendingModelConfirms[confirmKey] = PendingModelConfirm(token, sent = false)
                return ModelSwitch.NeedsConfirmation(message)
            }
            val newRev = result["revision"]?.jsonPrimitive?.longOrNull
            val newGen = result["execution_generation"]?.jsonPrimitive?.longOrNull
            if (newRev != null) {
                retireModelMutations(sessionId, newRev)
                if (newGen != null) client.updateSessionFence(sessionId, newRev, newGen, authoritative = false)
            }
            val applied = result["model"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: model
            return ModelSwitch.Switched(model = applied, deferred = status == "deferred")
        }
        return ModelSwitch.Refused(reason = "revision_conflict")
    }

    private fun settleModelConfirm(key: ModelConfirmKey, usedToken: String?) {
        if (usedToken == null) return
        if (pendingModelConfirms[key]?.token == usedToken) pendingModelConfirms.remove(key)
    }

    private fun retireModelMutations(sessionId: String, revision: Long) {
        retainedModelMutations.entries.removeIf { (key, value) ->
            key.sessionId == sessionId && value.expectedRevision < revision
        }
    }

    /** Legacy `config.set model` for gateways without `session.mutate`, with one stale-session resume+retry. */
    private suspend fun legacyModelSwitch(client: GatewayClient, model: String, value: String, confirm: Boolean): ModelSwitch {
        return try {
            val result = withSessionRetry(client) { sessionId ->
                client.request("config.set", buildJsonObject {
                    put("key", "model")
                    put("session_id", sessionId)
                    put("value", value)
                    put("confirm_expensive_model", confirm)
                }).resultAs(com.karga.android.domain.ModelSetResult.serializer())
            }
            if (result.confirmRequired == true) {
                ModelSwitch.NeedsConfirmation(result.confirmMessage.orEmpty())
            } else {
                ModelSwitch.Switched(
                    model = switchedModelName(result.value, requested = model),
                    deferred = result.deferred == true,
                )
            }
        } catch (refused: RpcException) {
            android.util.Log.w(TAG, "legacyModelSwitch: Hermes refused: ${refused.code} ${refused.rpcMessage}")
            ModelSwitch.Refused(errorReason(refused), errorDetail(refused))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // no socket or a lost reply: the switch may have landed, so it is not reported as a refusal
            android.util.Log.w(TAG, "legacyModelSwitch: unconfirmed: ${failure.javaClass.simpleName}")
            ModelSwitch.Unconfirmed
        }
    }

    /** The reasoning effort this chat uses (config.get reasoning), read only. Null when unknown. */
    override suspend fun reasoningEffort(): String? {
        val client = awaitOnline() ?: return null
        val sessionId = settledSession()?.runtimeSessionId
        return try {
            val result = client.request("config.get", buildJsonObject {
                put("key", "reasoning")
                sessionId?.let { put("session_id", it) }
            }).frame.result
            reasoningValue(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "reasoningEffort: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** The reasoning effort Hermes is set to use for new chats (config.get reasoning, read without a chat). Null when unknown. */
    override suspend fun defaultReasoningEffort(): String? {
        val client = awaitOnline() ?: return null
        return try {
            reasoningValue(client.request("config.get", buildJsonObject { put("key", "reasoning") }).frame.result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "defaultReasoningEffort: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** The effort in a `config.get reasoning` answer (`{"value": …}`), or null when the answer carries none. */
    private fun reasoningValue(result: kotlinx.serialization.json.JsonElement?): String? =
        result?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    /**
     * Sets this chat's reasoning effort: Hermes' own `/reasoning <level>` (`config.set key=reasoning`), scoped to the chat
     * through its session id. Never a model switch, and never the profile default: a frame without a live session id would
     * write Hermes' config for every chat, so [withSessionRetry] names (or opens) the chat's session first and resumes
     * once if the runtime id went stale after a server restart.
     */
    override suspend fun setReasoningEffort(effort: String): SettingResult = settingChange("setReasoningEffort") { client ->
        // a pick made as the chat opens is this chat's, not the chat before's
        awaitSettled()
        withSessionRetry(client) { sessionId ->
            val response = client.request("config.set", buildJsonObject {
                put("key", "reasoning")
                put("session_id", sessionId)
                put("value", effort)
            })
            response.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
            response
        }
    }

    override suspend fun mediaSessionId(): String? = settledSession()?.let { it.storedSessionId ?: it.runtimeSessionId }

    /**
     * Hermes only streams reasoning to clients when `display.show_reasoning` is on (agent_callbacks
     * `_emit_reasoning_delta`); a phone-only switch could not show what never arrives. Read from the full config, with
     * Hermes' own fallback when the key is absent (agent_factory `_load_show_reasoning`: on, not off).
     * Null when it cannot be read; an answer without a config is not a setting.
     */
    override suspend fun showReasoning(): Boolean? {
        val client = awaitOnline() ?: return null
        return try {
            val config = client.request("config.get", buildJsonObject { put("key", "full") }).frame.result?.jsonObject
                ?.get("config")?.jsonObject ?: return null
            config["display"]?.jsonObject?.get("show_reasoning")
                ?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "showReasoning: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** `config.set reasoning show|hide`, as Hermes Desktop's /reasoning does; this chat follows at once. */
    override suspend fun setShowReasoning(show: Boolean): SettingResult = settingChange("setShowReasoning") { client ->
        val value = if (show) "show" else "hide"
        val currentSession = settledSession()?.runtimeSessionId
        if (currentSession == null) {
            client.request("config.set", buildJsonObject {
                put("key", "reasoning")
                put("value", value)
            })
        } else {
            withSessionRetry(client) { sessionId ->
                val response = client.request("config.set", buildJsonObject {
                    put("key", "reasoning")
                    put("value", value)
                    put("session_id", sessionId)
                })
                response.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
                response
            }
        }
    }

    /**
     * The context counters for this chat (F21). Null when they cannot be read; nothing is guessed. On Hermes 1.0's
     * session authority they are `session.stats {session_id}` (BL-65: `session.usage` is an event there, and a call the
     * authority answers -32601), the frozen dict of `gateway/session_usage.py` `usage_stats`, read as its `tui_usage`
     * reads it: the figures are known only when the last prompt and the context length are both above zero, and are clamped
     * to the limit; zeros before a first turn built an agent are unknown, not 0 %. The older wire keeps `session.usage`.
     */
    override suspend fun contextUsage(): ContextUsage? {
        val client = awaitOnline() ?: return null
        val sessionId = settledSession()?.runtimeSessionId ?: return null
        return try {
            val result = client.request(if (client.isSessionAuthority) "session.stats" else "session.usage", buildJsonObject { put("session_id", sessionId) })
                .frame.result?.jsonObject ?: return null
            if (client.isSessionAuthority) statsUsage(result) else legacyUsage(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "contextUsage: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** `session.usage`'s answer on the older wire: the figures as the gateway computed them. */
    private fun legacyUsage(result: JsonObject): ContextUsage = ContextUsage(
        model = result.text("model"),
        used = result["context_used"]?.jsonPrimitive?.longOrNull,
        max = result["context_max"]?.jsonPrimitive?.longOrNull,
        percent = result["context_percent"]?.jsonPrimitive?.longOrNull?.toInt(),
        compressions = result["compressions"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0,
    )

    /**
     * `session.stats`' answer on the authority's wire, as `tui_usage` projects it: `last_prompt_tokens` over
     * `context_length`, clamped (`context_used`, `context_max` and `context_percent` are not in the dict; they are
     * derived), and the compactions only where a compressor sized the chat (`context_source`).
     */
    private fun statsUsage(stats: JsonObject): ContextUsage {
        val last = stats["last_prompt_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
        val length = stats["context_length"]?.jsonPrimitive?.longOrNull ?: 0L
        val used = if (last > 0 && length > 0) minOf(last, length) else null
        val sized = stats["context_source"]?.let { it !is JsonNull } == true
        return ContextUsage(
            model = stats.text("model"),
            used = used,
            max = length.takeIf { used != null },
            percent = used?.let { Math.round(it * 100.0 / length).toInt().coerceIn(0, 100) },
            compressions = if (sized) stats["compression_count"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0 else 0,
        )
    }

    /** The string [field] names, when it is one; empty when it is not there. */
    private fun JsonObject.text(field: String): String =
        (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()

    /** BL-65: the compression of the chat on screen, one fenced write on the session authority ([ContextCompressRpc]). */
    private val compressRpc = ContextCompressRpc()

    /** BL-65: the compression whose answer was lost, and the generation its write was fenced by; a read since that moved it says it was done. */
    @Volatile private var compressionLost: Pair<String, Long>? = null

    /**
     * BL-65: Compress conversation (F21.03) on the chat on screen, and how it ended ([ContextCompression]). On Hermes 1.0's
     * session authority it is one fenced write, `session.mutate` with `operation: "compress"`, under a request limit of
     * its own; the counters are read before and after for the row (F21.04), where both are known, and after Done the
     * transcript is read again as a reconnect reads it: it is another one now, with other row ids. On the older wire it
     * is `session.compress`, read as that gateway answers it. A write whose answer was lost is never sent again by
     * itself: the next tap is told by the chat's generation as a read taught the client since (another one than the
     * fenced means it was done, and the transcript is read again), else a new write goes.
     */
    override suspend fun compressContext(): ContextCompression {
        val client = awaitOnline() ?: return ContextCompression.Unconfirmed
        val sessionId = settledSession()?.runtimeSessionId ?: return ContextCompression.Failed(null)
        compressionLost?.takeIf { it.first == sessionId }?.let { lost ->
            compressionLost = null
            val now = client.sessionFence(sessionId)
            if (now != null && now.executionGeneration != lost.second) {
                rereadAfterCompression(client)
                return ContextCompression.Done(before = null, after = contextUsage()?.used, removed = null)
            }
        }
        if (!client.isSessionAuthority) return compressLegacy(client, sessionId)
        // a tap that came while one is under way is answered by that one: no counters of its own are read
        if (compressRpc.underWay(sessionId)) return compressRpc.compress(compressWire(client), sessionId, compressFences(client))
        val before = contextUsage()?.used
        val result = try {
            compressRpc.compress(compressWire(client), sessionId, compressFences(client))
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ContextCompression.Unconfirmed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "compressContext: unconfirmed: ${failure.javaClass.simpleName}")
            ContextCompression.Unconfirmed
        }
        if (result is ContextCompression.Done) {
            rereadAfterCompression(client)
            return ContextCompression.Done(before = before, after = contextUsage()?.used, removed = result.removed)
        }
        return result
    }

    /** BL-65: the socket as it is now, for the client [client]: one call, waited for in the write's own time; a client replaced meanwhile fails it. */
    private fun compressWire(client: GatewayClient) = object : ContextCompressRpc.Wire {
        override suspend fun request(method: String, params: JsonObject, timeoutMs: Long): GatewayFrame.Response {
            check(clients.value === client)
            return client.requestWithin(method, params, timeoutMs)
        }
    }

    /** BL-65: what the write needs of the port for the client [client]: the fence it holds, the chat's id after a read, and a lost answer kept for the next tap. */
    private fun compressFences(client: GatewayClient) = object : ContextCompressRpc.Fences {
        override fun fence(sessionId: String): GatewayClient.SessionFence? = client.sessionFence(sessionId)

        override fun learn(sessionId: String, revision: Long, generation: Long) =
            client.updateSessionFence(sessionId, revision, generation, authoritative = false)

        override suspend fun reread(sessionId: String): String {
            val snapshot = resumeSnapshot(client, sessions.own()?.storedSessionId ?: sessionId)
            return snapshot?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: sessionId
        }

        override fun lost(sessionId: String, generation: Long) {
            compressionLost = sessionId to generation
        }
    }

    /**
     * BL-65: the chat read again as a reconnect reads it, after a compression committed: the transcript is another one
     * now, and the rows' ids with it, so the screen's rows come from this read. A read that fails leaves the rows as
     * they are; the next reconnect reads them.
     */
    private suspend fun rereadAfterCompression(client: GatewayClient) {
        try {
            val own = sessions.own()?.takeUnless { leftForNew.value } ?: return
            val stored = own.storedSessionId ?: return
            withEventsHeld(scope, client, startsGoThrough = false) { answered ->
                settling.withLock {
                    val askedAt = System.nanoTime()
                    val resumed = client.sessionResume(SessionResumeParams(sessionId = stored, source = "karga"), onAnswer = answered)
                    rememberRuntime(resumed)
                    if (resumed.result.running == true) nameRunning(resumed.ids) else endTurn()
                    sendRows(resumed, askedAt, running = resumed.result.running == true)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "compressContext: the chat was not read again: ${failure.javaClass.simpleName}")
        }
    }

    /**
     * BL-65: the older wire's `session.compress`, as that gateway answers it (`methods_session.py`, `_compress_live`): the
     * replacement transcript with its counts, a summary that wrote nothing (`aborted`), a lock held elsewhere, or
     * `session_busy` as 4009. Its own client limit stands: a lost answer is Unconfirmed.
     */
    private suspend fun compressLegacy(client: GatewayClient, sessionId: String): ContextCompression = try {
        val response = client.request("session.compress", buildJsonObject { put("session_id", sessionId) })
        val error = response.frame.error
        if (error != null) {
            return if (error.code == 4009) ContextCompression.Busy else ContextCompression.Failed(null)
        }
        val result = response.frame.result as? JsonObject ?: return ContextCompression.Failed(null)
        val summary = result["summary"] as? JsonObject
        val headline = summary?.get("headline")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val flagged = listOf("aborted", "blocked_by_data_policy", "refused_would_grow").any { summary?.get(it)?.jsonPrimitive?.booleanOrNull == true }
        when {
            result["lock_held"]?.jsonPrimitive?.booleanOrNull == true -> return ContextCompression.Busy
            summary?.get("noop")?.jsonPrimitive?.booleanOrNull == true -> return ContextCompression.Noop
            flagged || result["status"]?.jsonPrimitive?.contentOrNull == "aborted" -> return ContextCompression.Failed(headline)
        }
        rereadAfterCompression(client)
        ContextCompression.Done(
            before = result["before_tokens"]?.jsonPrimitive?.longOrNull,
            after = result["after_tokens"]?.jsonPrimitive?.longOrNull,
            removed = result["removed"]?.jsonPrimitive?.longOrNull?.toInt(),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w(TAG, "compressContext: unconfirmed: ${failure.javaClass.simpleName}")
        ContextCompression.Unconfirmed
    }

    /** The goal lines Hermes streams for the session being listened to (F20.04). */
    private val goalStatusLines = MutableSharedFlow<String>(extraBufferCapacity = 16)

    override val goalLines: Flow<String> get() = goalStatusLines

    /** Slash commands that match a draft starting with a slash (F20, complete.slash). Empty when there is nothing to offer. */
    override suspend fun commandsFor(text: String): List<KargaCommand> {
        val client = awaitOnline() ?: return emptyList()
        return try {
            val result = client.request("complete.slash", buildJsonObject {
                put("text", text)
                settledSession()?.runtimeSessionId?.let { put("session_id", it) }
            }).frame.result?.jsonObject ?: return emptyList()
            val items = result["items"]?.jsonArray ?: return emptyList()
            items.mapNotNull { element ->
                val item = element.jsonObject
                val name = item["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                // the server's text can leave out the slash; a command always shows and fills with one
                KargaCommand(
                    name = "/" + name.trimStart('/'),
                    description = item["meta"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    // "skill" or "command" when the server says
                    kind = item["kind"]?.jsonPrimitive?.contentOrNull,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "commandsFor: failed: ${failure.javaClass.simpleName}")
            emptyList()
        }
    }

    /** Hermes' catalog of commands for this chat (F20, commands.catalog): which a chat client may run. Null when it cannot be read. */
    override suspend fun commandCatalog(): KargaSlashCatalog? {
        val client = awaitOnline() ?: return null
        return try {
            client.request("commands.catalog", buildJsonObject {
                sessions.own()?.runtimeSessionId?.let { put("session_id", it) }
            }).resultAs(CommandsCatalogResult.serializer()).let(::slashCatalogOf)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "commandCatalog: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /**
     * Runs a slash command the way Hermes Desktop does (F20): `slash.exec` first; what its worker does not serve
     * (skills, bundles, a pending input: code 4018) is asked of `command.dispatch`. [commandAnswer] reads the two.
     * Null only when Hermes could not be asked at all.
     */
    override suspend fun runCommand(typed: String): SlashCommands.Outcome? {
        val client = awaitOnline() ?: return null
        val sessionId = sessionFor(client)
        val trimmed = typed.trim()
        val exec = ask {
            client.request("slash.exec", buildJsonObject {
                put("session_id", sessionId)
                put("command", trimmed.trimStart('/'))
            }).resultAs(SlashExecResult.serializer())
        }
        if (exec.result != null || (exec.failure as? RpcException)?.code != SLASH_NEEDS_DISPATCH) return commandAnswer(exec, null, trimmed)
        val parsed = SlashCommands.parse(trimmed)
        val dispatch = ask {
            client.request("command.dispatch", buildJsonObject {
                put("session_id", sessionId)
                put("name", parsed.name)
                put("arg", parsed.arg)
            }).resultAs(SlashExecResult.serializer())
        }
        return commandAnswer(exec, dispatch, trimmed)
    }

    /** One ask of Hermes: its answer, or what it ended in. The caller's own cancellation is passed on. */
    private suspend fun ask(request: suspend () -> SlashExecResult): SlashAsk = try {
        SlashAsk(request())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w(TAG, "slash: not answered: ${failure.javaClass.simpleName} code=${(failure as? RpcException)?.code}")
        SlashAsk(null, failure)
    }

    /** The chat's goal as Hermes prints it for `goal status` (F20.04). Null when it cannot be read, or the chat has no session yet. */
    override suspend fun goalStatus(): String? {
        val client = awaitOnline() ?: return null
        // a chat without a session has no goal, and none is created just to ask
        val sessionId = settledSession()?.runtimeSessionId ?: return null
        return try {
            client.request("slash.exec", buildJsonObject {
                put("session_id", sessionId)
                put("command", "goal status")
            }).resultAs(SlashExecResult.serializer()).output
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "goalStatus: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** The scheduled jobs for the automations list (F22, cron.manage list, read only). Null when they cannot be read. */
    override suspend fun automations(): List<AutomationJob>? {
        val client = awaitOnline() ?: return null
        return try {
            val result = client.request("cron.manage", buildJsonObject {
                put("action", "list")
                put("include_disabled", true)
            }).frame.result?.jsonObject ?: return null
            if (result["success"]?.jsonPrimitive?.booleanOrNull == false) return null
            val jobs = result["jobs"]?.jsonArray ?: return emptyList()
            jobs.mapNotNull { element ->
                val job = element.jsonObject
                val id = job["job_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                fun text(key: String): String? = job[key]?.jsonPrimitive?.contentOrNull
                AutomationJob(
                    id = id,
                    name = text("name").orEmpty().ifBlank { id },
                    schedule = text("schedule").orEmpty(),
                    prompt = text("prompt_preview").orEmpty(),
                    enabled = job["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    paused = text("paused_at") != null,
                    nextRun = text("next_run_at"),
                    lastRun = text("last_run_at"),
                    lastStatus = text("last_status"),
                    deliver = text("deliver"),
                    lastError = text("last_error"),
                    deliveryError = text("last_delivery_error"),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "automations: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** The skills by category (F23, skills.manage list, read only). Null when they cannot be read. */
    override suspend fun skills(): List<SkillGroup>? {
        val client = awaitOnline() ?: return null
        // karga-core's own list says what each skill is for and whether it is on; an older one has none
        asked("skills") { http -> http.skills(profile()).takeIf { it.code == 200 }?.let { knownSkillGroups(it.body) } }?.let { return it }
        return try {
            val result = client.request("skills.manage", buildJsonObject { put("action", "list") })
                .frame.result?.jsonObject ?: return null
            val skills = result["skills"]?.jsonObject ?: return emptyList()
            skillGroupsOf(skills.mapValues { (_, value) -> (value as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList() })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "skills: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** Remembers whether this run's connection was ever online: before that it reads as connecting, after a loss as reconnecting. */
    private val connectionTracker = ConnectionTracker()

    /**
     * The connection as the chat shows it (todo #134). A client that is not up yet reads as connecting before the first
     * connection of this run, and as reconnecting after a loss.
     */
    override fun connection(): Flow<ConnectionNote> = clients.flatMapLatest { client ->
        if (client == null) {
            flowOf(if (connectionTracker.everOnline) ConnectionNote.Reconnecting else ConnectionNote.Connecting)
        } else {
            client.status.map { connectionTracker.note(it) }
        }
    }.distinctUntilChanged()

    /** Pauses or resumes one scheduled job by its name (F22, cron.manage pause or resume). False when not confirmed. */
    /** Hermes's `cron.manage` takes the job in its `name` parameter, which accepts a job id or a name; an id is unambiguous. */
    override suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean {
        val client = awaitOnline() ?: return false
        return try {
            val result = client.request("cron.manage", buildJsonObject {
                put("action", cronActionFor(targetPaused = paused))
                put("name", jobId)
            }).frame.result?.jsonObject ?: return false
            (result["success"]?.jsonPrimitive?.booleanOrNull == true).also { ok ->
                if (!ok) android.util.Log.w(TAG, "setAutomationPaused: Hermes refused: $result")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "setAutomationPaused: failed: ${failure.javaClass.simpleName}")
            false
        }
    }

    override suspend fun deleteAutomation(jobId: String): Boolean? {
        val client = awaitOnline() ?: return null
        return try {
            val result = client.request("cron.manage", buildJsonObject {
                put("action", "remove")
                put("name", jobId)
            }).frame.result?.jsonObject ?: return false
            result["success"]?.jsonPrimitive?.booleanOrNull == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "deleteAutomation: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    override suspend fun deliveryTargets(): List<DeliveryTarget>? = asked("deliveryTargets") { http ->
        val answer = http.deliveryTargets(profile())
        if (answer.code == 404) return@asked emptyList() // a karga-core without the route
        if (answer.code != 200) return@asked null
        kotlinx.serialization.json.Json.parseToJsonElement(answer.body).jsonObject["targets"]?.jsonArray?.mapNotNull { row ->
            val id = row.jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            DeliveryTarget(id, row.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: id, row.jsonObject["ready"]?.jsonPrimitive?.booleanOrNull == true)
        }
    }

    override suspend fun setAutomationDelivery(jobId: String, deliver: String): DeliveryChange = asked("setAutomationDelivery") { http ->
        val answer = http.setDelivery(profile(), jobId, deliver)
        when (answer.code) {
            200 -> DeliveryChange.Saved(kotlinx.serialization.json.Json.parseToJsonElement(answer.body).jsonObject["deliver"]?.jsonPrimitive?.contentOrNull ?: deliver)
            in 400..499 -> DeliveryChange.Refused
            else -> DeliveryChange.Unconfirmed
        }
    } ?: DeliveryChange.Unconfirmed

    override suspend fun setSkillEnabled(name: String, enabled: Boolean): Boolean? =
        asked("setSkillEnabled") { http -> switched(http.switchSkill(profile(), name, enabled), enabled) }

    override suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Boolean? =
        asked("setMcpServerEnabled") { http -> switched(http.switchMcpServer(profile(), name, enabled), enabled) }

    /** Whether Hermes now has the switch where it was asked to be; null when that is not known. */
    private fun switched(answer: com.karga.android.net.HermesHttp.Answer, enabled: Boolean): Boolean? = when (answer.code) {
        200 -> kotlinx.serialization.json.Json.parseToJsonElement(answer.body).jsonObject["enabled"]?.jsonPrimitive?.booleanOrNull == enabled
        in 400..499 -> false
        else -> null
    }

    override suspend fun restartHermes(): HermesRestart = asked("restartHermes") { http ->
        when (http.restartGateway().code) {
            200 -> HermesRestart.Started
            404, 405 -> HermesRestart.OldServer
            502, 504 -> HermesRestart.Unconfirmed
            else -> HermesRestart.Refused
        }
    } ?: HermesRestart.Unconfirmed

    override suspend fun hermesRestartStatus(): HermesRestartStatus? = asked("hermesRestartStatus") { http ->
        val answer = http.restartStatus()
        if (answer.code != 200) return@asked null
        val status = kotlinx.serialization.json.Json.parseToJsonElement(answer.body).jsonObject
        HermesRestartStatus(
            running = status["running"]?.jsonPrimitive?.booleanOrNull == true,
            exitCode = status["exit_code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
        )
    }

    /** One request to Hermes over REST; null when no answer came or it could not be read. */
    private suspend fun <T> asked(what: String, ask: suspend (com.karga.android.net.HermesHttp) -> T?): T? {
        val http = hermes ?: return null
        return try {
            ask(http)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "$what: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** K35: Hermes's own verdict on a schedule string, for the review screen. */
    override suspend fun parseSchedule(text: String): ScheduleVerdict = try {
        val http = pins ?: return ScheduleVerdict.Unavailable
        val (code, payload) = http.schedule(text) ?: return ScheduleVerdict.Unavailable
        when {
            code != 200 || payload.optString("status") != "ok" -> ScheduleVerdict.Unavailable
            !payload.optBoolean("parsed", false) ->
                ScheduleVerdict.Unparsable(payload.optString("reason").ifBlank { "Hermes couldn’t read this schedule." })
            else -> {
                val kind = payload.optString("kind")
                val schedule = payload.optJSONObject("schedule") ?: org.json.JSONObject()
                val summary = http.summarizeSchedule(schedule, kind)
                // the raw schedule exactly as Hermes parsed it: the cron expression, or the ISO timestamp
                val expr = when (kind) { "cron" -> schedule.optString("expr"); "once" -> schedule.optString("run_at"); else -> "" }
                ScheduleVerdict.Parsed(kind, summary, expr)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ScheduleVerdict.Unavailable
    }

    /**
     * Nullable on purpose (K35): null = reply lost (never replay; `add` has no receipt), false = refused.
     *
     * The job reports into the server's Bot Chat ([BOT_CHAT_DELIVER]): that session is the app's cron channel
     * (`net/CronChannel.kt`), and F22.02 shows "Delivers to: This app". The target must be named: Hermes fixes it at
     * creation and, for a request with no origin, defaults it to `local` (`cron/jobs.py` `create_job`: "origin" if
     * origin else "local"). A dashboard request carries no platform origin, so a job added without `deliver` ran,
     * saved its output and was delivered nowhere (found 2026-12-07, tracing why Telegram-created jobs never reached
     * the app: none created here did either).
     */
    override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? {
        val client = awaitOnline() ?: return false
        return try {
            val result = client.request("cron.manage", buildJsonObject {
                put("action", "add")
                put("name", name)
                put("schedule", schedule)
                put("prompt", prompt)
                put("deliver", BOT_CHAT_DELIVER)
            }).frame.result?.jsonObject ?: return null
            result["success"]?.jsonPrimitive?.booleanOrNull
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** Hermes memory for the Memory tab, through the bridge (GET /api/memory, read only). Null when it cannot be read. */
    override suspend fun memory(): MemoryStatus? {
        val http = hermes ?: return null
        return try {
            memoryStatusOf(http.readMemory())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "memory: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /**
     * The toolsets as `hermes tools` presents them (Hermes' `profiles.describe`, the checklist Desktop shows): only the
     * ones a person configures, with Hermes' labels, on or off for chats from this app and the terminal. Not
     * `tools.list`: that is the raw registry, which also lists platform bundles such as `hermes-telegram` and
     * `hermes-gateway` and reads them "off" here although Telegram runs on its own list (V, 2026-11-26).
     */
    override suspend fun toolsets(profile: String?): List<ToolsetSummary>? {
        val client = awaitOnline() ?: return null
        val name = profile?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            val result = client.request("profiles.describe", buildJsonObject { put("name", name) }).frame.result?.jsonObject ?: return null
            val rows = result["toolsets"]?.jsonArray ?: return emptyList()
            rows.mapNotNull { element ->
                val row = element.jsonObject
                val key = row["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                // Speech-to-Text is switched in its own config section (Hermes' _CONFIG_ONLY_TOOLSETS), which
                // tools.configure does not write and this list does not read: a switch here would not be true
                if (key in CONFIG_ONLY_TOOLSETS) return@mapNotNull null
                ToolsetSummary(
                    name = key,
                    // Hermes' labels lead with an emoji ("🔍 Web Search"); the row has its own icon, as Desktop's does
                    label = row["label"]?.jsonPrimitive?.contentOrNull?.let(::toolsetLabel)?.takeIf { it.isNotBlank() } ?: key,
                    description = row["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    toolCount = row["tool_count"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0,
                    enabled = row["enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "toolsets: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /**
     * A toolset on or off (Hermes' `tools.configure`, the method `/tools enable|disable` uses). No session is named, so the
     * profile's config is written and new chats get it, as Desktop's toolset switch does; the chat on screen is not reset
     * mid-conversation. True when Hermes reports the toolset in the state asked for.
     */
    override suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? {
        val client = awaitOnline() ?: return null
        return try {
            val result = client.request("tools.configure", buildJsonObject {
                put("action", if (enabled) "enable" else "disable")
                put("names", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(name)) })
            }).frame.result?.jsonObject ?: return null
            val on = result["enabled_toolsets"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            (name in on == enabled).also { ok -> if (!ok) android.util.Log.w(TAG, "setToolsetEnabled: Hermes answered: $result") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "setToolsetEnabled: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /** The MCP servers and their runtime state (F23, mcp.servers.status, read only). Null when they cannot be read. */
    override suspend fun mcpServers(): List<McpServerRow>? {
        val client = awaitOnline() ?: return null
        return try {
            val result = client.request("mcp.servers.status", buildJsonObject {}).frame.result?.jsonObject ?: return null
            val rows = result["servers"]?.jsonArray ?: return emptyList()
            rows.mapNotNull { element ->
                val row = element.jsonObject
                val name = row["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                McpServerRow(
                    name = name,
                    transport = row["transport"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    tools = row["tools"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0,
                    connected = row["connected"]?.jsonPrimitive?.booleanOrNull ?: false,
                    needsAuth = row["needs_auth"]?.jsonPrimitive?.booleanOrNull ?: false,
                    disabled = row["disabled"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "mcpServers: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    override suspend fun setApprovalMode(mode: String): Boolean? {
        val client = awaitOnline() ?: return null
        return try {
            // the gateway's `_set_word`: manual | smart | off, written to the profile's config and announced to its sessions
            val result = client.request("config.set", buildJsonObject {
                put("key", "approvals.mode")
                put("value", mode)
            }).frame.result?.jsonObject ?: return null
            (result["value"]?.jsonPrimitive?.contentOrNull == mode).also { ok ->
                if (!ok) android.util.Log.w(TAG, "setApprovalMode: Hermes answered: $result")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "setApprovalMode: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    override suspend fun setting(key: String): String? {
        val client = awaitOnline() ?: return null
        return try {
            // Hermes 1.1's contract lets the value be a bool too (`daybreak`): a setting here is a string, as before
            (client.configGet(key).value as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "setting: failed: ${failure.javaClass.simpleName}")
            null
        }
    }

    /**
     * Deletes a Karga chat on the server (F17.05) and answers how it ended ([ChatDeleteResult]; BL-24): on the session
     * authority's wire a fenced `session.mutate operation=delete`, on an older one `session.delete` by the key
     * ([StoredChatDeleteRpc]); the attempt's key makes a lost answer repeat the same write. Once the chat is gone, the
     * saved session is cleared when it was the one deleted, and nothing of it is asked for again: the fences' resume
     * attached this socket to the chat, so its replay is forgotten after it, and a reconnect replays none of its events.
     * What waited for it in the outbox goes with it.
     */
    override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult {
        val client = awaitOnline() ?: return ChatDeleteResult.Unconfirmed
        val bound = client.boundRequests() ?: return ChatDeleteResult.Unconfirmed
        val result = try {
            deleteRpc.delete(GatewayClient.BoundRequests(bound.connection) { method, params ->
                check(clients.value === client)
                bound.request(method, params)
            }, id, requestKey)
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ChatDeleteResult.Unconfirmed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "deleteChat: failed: ${failure.javaClass.simpleName}")
            ChatDeleteResult.Unconfirmed
        }
        if (result != ChatDeleteResult.Deleted) return result
        outbox?.removeChat(id)
        val own = sessions.own()?.takeIf { it.storedSessionId == id || it.runtimeSessionId == id }
        // the chat on screen, or one opened earlier: the client may know either
        client.forgetReplay(id)
        own?.let { client.forgetReplay(it.runtimeSessionId) }
        if (own != null) sessions.clear()
        return result
    }

    override fun leaveChat() {
        wanted++
        leftForNew.value = true
        // no chat is followed from here until one is opened again: the follower of the chat before ends with its asks and holds.
        // BL-24: a reply of the chat before that goes on there names no session on screen from here, so it is no mark's to leave out
        openChat.value = null
        ownStored.value = null
        openingKey.value = null
        openRuntime = null
        runningSession = null
        rowsDelivered = false
    }

    override suspend fun forgetSession() {
        wanted++
        ownStored.value = null
        openingKey.value = null
        rowsDelivered = false
        settling.withLock { sessions.clear() }
    }

    /** Makes [session] the current chat's record: a chat is current again after the screen left the one before. */
    private suspend fun remember(session: SessionStore.OwnSession) {
        sessions.save(session)
        leftForNew.value = false
    }

    /** The chat on screen is no chat: its record is gone, and nothing is current until a chat is opened or sent to. */
    private suspend fun forgetChat() {
        wanted++
        rowsDelivered = false
        sessions.clear()
        openChat.value = null
        ownStored.value = openChat.value
        openingKey.value = null
        openRuntime = null
    }

    /**
     * The stored chat, resumed on the server, as turns: what came of reading it ([ChatOpen]). A stored session the server
     * no longer has is forgotten, so the next send opens a new chat. No connection answers [ChatOpen.NotConnected] at
     * once, however long the socket takes: the caller asks again once it is up (BL-08; the read used to wait
     * [HISTORY_WAIT_MS] and then answer "no turns", and a socket that came up later left the chat blank for good).
     */
    override suspend fun history(): ChatOpen {
        val mine = ++wanted
        // BL-11: what is sent while the chat is read is kept for the chat being restored, the record's; with no record
        // it is the new chat's, the key the screen's chat has anyway
        val stored = sessions.own() ?: return ChatOpen.None
        openingKey.value = stored.storedSessionId
        val client = onlineNow() ?: return notConnected(mine)
        val opened = try {
            // under [settling] from the resume on, as an open is: a read that fires meanwhile asks for the chat as the
            // server holds it now
            settleChat(client, stored, mine)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: RpcException) {
            // diagnostics carry the exception class and message only, never chat content
            android.util.Log.w(TAG, "history: resume rejected: ${rejected.javaClass.simpleName}: ${rejected.message}")
            // only a chat the server no longer has is forgotten (BL-07): one it cannot answer for now, or refuses to
            // resume for another reason, is still the phone's, and is resumed again next time
            if (rejected.refusal() == Refusal.Gone) settling.withLock { forgetChat() }
            notOpened(rejected)
        } catch (failure: Exception) {
            android.util.Log.w(TAG, "history: failed: ${failure.javaClass.simpleName}: ${failure.message}")
            notOpened(failure)
        }
        if (opened !is ChatOpen.Opened && opened != ChatOpen.NotConnected && wanted == mine) openingKey.value = null
        return opened
    }

    override fun answerQuestion(requestId: String, answer: String): Boolean {
        val prompt = questions[requestId] ?: openPrompt<AgentPrompt.Clarify>(requestId) ?: return false
        val client = clients.value ?: return false
        clarifySets[requestId]?.let { set ->
            lockAnswer(client, prompt, set, answer)
            return true
        }
        val delivered = client.respondClarify(prompt, answer)
        if (delivered) questions.remove(requestId)
        return delivered
    }

    private fun turnQuestion(requestId: String, question: ClarifyQuestion, position: Int = 1, total: Int = 1): TurnQuestion =
        TurnQuestion(
            requestId = requestId,
            question = question.question,
            options = question.choices.orEmpty(),
            position = position,
            total = total,
        )

    /**
     * One answer of a clarify set. The gateway's `clarify.lock` records it (update-in-place until every question is
     * locked; the last lock resolves the request). What becomes of the card goes to the screen of the running turn, as
     * every card does ([target()]): the next question takes its place there, whoever started the turn. "expired": the
     * wait ended while the card was up, nothing is owed, and the card comes down. A refusal answers with what we have
     * rather than leave the agent waiting, and the card comes down with it: that answer resolves the whole request.
     */
    private fun lockAnswer(client: GatewayClient, prompt: AgentPrompt.Clarify, set: ClarifySequence, answer: String) {
        // launched quietly: the next question waits for room on the screen's channel, and a channel that closed is logged, not thrown
        scope.launchQuietly {
            val status = try {
                client.request("clarify.lock", buildJsonObject {
                    put("request_id", set.requestId)
                    put("question_id", set.current.qid)
                    put("answer", answer)
                }).frame.result?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w(TAG, "clarify.lock: failed: ${failure.javaClass.simpleName}")
                null
            }
            when (status) {
                "ok" -> {
                    val next = set.advance()
                    if (next == null) {
                        clarifySets.remove(set.requestId)
                        questions.remove(set.requestId)
                    } else {
                        target()?.send(TypedChatUpdate.QuestionAsked(turnQuestion(set.requestId, next, set.position, set.questions.size)))
                    }
                }
                "expired" -> withdraw(set.requestId)
                else -> {
                    client.respondClarifyBatch(prompt, mapOf(set.current.qid to answer))
                    withdraw(set.requestId)
                }
            }
        }
    }

    override fun answerSecret(requestId: String, value: String): Boolean {
        val prompt = secrets[requestId] ?: openPrompt<AgentPrompt.Active>(requestId) ?: return false
        val client = clients.value ?: return false
        val delivered = client.respondValue(prompt, value)
        if (delivered) secrets.remove(requestId)
        return delivered
    }

    override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean {
        val prompt = approvals[requestId] ?: openPrompt<AgentPrompt.Approval>(requestId) ?: return false
        // not connected: the answer could not leave the phone. It is not taken, and the card stays as it was (to
        // take it and hear it unsent would show the answer and take it back with no word to the user).
        val client = onlineNow() ?: return false
        val choice = when (answer) {
            TurnApprovalAnswer.Once -> ApprovalChoice.ONCE
            TurnApprovalAnswer.Session -> ApprovalChoice.SESSION
            TurnApprovalAnswer.Always -> ApprovalChoice.ALWAYS
            TurnApprovalAnswer.Deny -> ApprovalChoice.DENY
        }
        // Through Hermes' own `approval.respond` (M2.0, A2), so the card closes on every attached device; the answer
        // goes out in the background and the card hears what the server made of it. One answer a tap.
        if (!answering.add(requestId)) return false
        scope.launch {
            try {
                when (client.answerApproval(prompt, choice)) {
                    GatewayClient.ApprovalOutcome.Delivered -> {
                        // as the answer frame did: the card keeps the answer until the turn ends or Hermes withdraws it
                        approvals.remove(requestId)
                    }
                    // answered or timed out elsewhere: the card goes, as any withdrawn request does
                    GatewayClient.ApprovalOutcome.Settled -> withdraw(requestId)
                    // Hermes still waits for an answer: the card asks again
                    GatewayClient.ApprovalOutcome.Refused, GatewayClient.ApprovalOutcome.Unsent -> refused(requestId)
                }
            } finally {
                answering.remove(requestId)
            }
        }
        return true
    }

    /** The approvals whose answer is on its way to the server (M2.0): a second tap of the same card sends nothing. */
    private val answering = ConcurrentHashMap.newKeySet<String>()

    /** An answer that did not reach the agent: the card is open again on the screen that sent it. */
    private suspend fun refused(id: String) {
        turnChannel?.send(TypedChatUpdate.AnswerRefused(id))
        watchChannel?.send(TypedChatUpdate.AnswerRefused(id))
    }

    private fun errorReason(error: com.karga.android.contract.generated.RpcError): String? =
        (error.data as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: error.message.takeIf { it.isNotBlank() }

    private fun errorReason(error: RpcException): String? =
        (error.data as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: error.rpcMessage.takeIf { it.isNotBlank() }

    private fun errorDetail(error: com.karga.android.contract.generated.RpcError): String? =
        (error.data as? JsonObject)?.get("detail")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun errorDetail(error: RpcException): String? =
        (error.data as? JsonObject)?.get("detail")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun isFenceRefusal(reason: String?): Boolean =
        reason in setOf("revision_conflict", "stale_revision", "stale_generation")

    /** Lightweight `session.resume` without transcript rows: refreshes the runtime session id and canonical fence. */
    private suspend fun resumeSnapshot(client: GatewayClient, sessionId: String): JsonObject? {
        val response = client.request(
            "session.resume",
            buildJsonObject {
                put("session_id", sessionId)
                put("defer_history", true)
                put("omit_messages", true)
            },
        )
        response.frame.error?.let { throw RpcException(it.code, it.message, it.data) }
        val obj = response.frame.result as? JsonObject ?: return null
        val runtime = obj["session_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: sessionId
        val stored = obj["stored_session_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val own = sessions.own()
        if (own != null) {
            val nextStored = stored ?: own.storedSessionId
            if (own.runtimeSessionId != runtime || own.storedSessionId != nextStored) {
                remember(own.copy(storedSessionId = nextStored, runtimeSessionId = runtime))
            }
            if (runningSession == own.runtimeSessionId) runningSession = runtime
        }
        openRuntime = runtime
        if (stored != null) openChat.value = stored
        ownStored.value = openChat.value
        return obj
    }

    /**
     * The stored chat, resumed once without its rows, for a call the server refused because it does not hold the chat
     * under the id the phone has, or because this socket is not attached to it (BL-07: [Refusal.Gone],
     * [Refusal.AttachFirst]): the runtime id the server gives it now. The resume's own refusal is thrown as it came, so
     * each caller says what it means for its call: a chat the server no longer has is forgotten here, and a send opens
     * a new one for the message ([send]) where a setting fails ([withSessionRetry]). Without a record there is nothing
     * to resume, and a chat is opened as [sessionFor] opens one.
     */
    private suspend fun recoverStaleSession(client: GatewayClient): String {
        val stored = sessions.own()?.storedSessionId
        if (stored != null) {
            try {
                val resumed = resumeSnapshot(client, stored)
                val id = resumed?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (id != null) return id
            } catch (refused: RpcException) {
                if (refused.refusal() == Refusal.Gone) forgetChat()
                throw refused
            }
        }
        return sessionFor(client)
    }

    /**
     * Runs a session-bound call on the chat's runtime id. Refused because the server does not hold the chat under that
     * id, or because this socket is not attached to it (BL-07), the stored chat is resumed once and the call is made again
     * under the id the server gives it now. A chat that is gone for good fails the call: a setting never opens a new
     * chat. Any other refusal is thrown as it came.
     */
    private suspend fun <T> withSessionRetry(client: GatewayClient, block: suspend (String) -> T): T {
        val first = sessionFor(client)
        return try {
            block(first)
        } catch (refused: RpcException) {
            when (refused.refusal()) {
                Refusal.Gone, Refusal.AttachFirst -> block(recoverStaleSession(client))
                Refusal.TryLater, Refusal.Refused -> throw refused
            }
        }
    }

    /**
     * With a record, the chat's runtime id as the phone has it. A chat is created only when there is no record (BL-07):
     * a record whose chat the server no longer holds is forgotten by [recoverStaleSession] first, and never beside one.
     */
    private suspend fun sessionFor(client: GatewayClient): String {
        settledSession()?.let {
            openChat.value = it.storedSessionId
            ownStored.value = openChat.value
            openRuntime = it.runtimeSessionId
            return it.runtimeSessionId
        }
        val created = client.sessionCreate(SessionCreateParams(source = "karga"))
        remember(
            SessionStore.OwnSession(
                storedSessionId = created.storedSessionId,
                runtimeSessionId = created.sessionId,
                mintedShell = created.messageCount == 0L,
            ),
        )
        ownStored.value = created.storedSessionId
        openingKey.value = null
        // BL-11: what was typed into the new chat before it existed is its now
        outbox?.rekey(newChatKey(), created.storedSessionId)
        // a chat the phone started is on screen whole, as an opened one is after its rows (BL-08)
        rowsDelivered = true
        return created.sessionId
    }

    private companion object {
        /** JSON-RPC method not found (legacy gateways that predate `session.mutate` / `profiles.configure`). */
        const val METHOD_NOT_FOUND = -32601

        /** `status.update` payloads about the chat's goal carry this kind (F20.04). */
        const val GOAL_STATUS_KIND = "goal"

        /** Hermes' `agent.fallback_notice.FALLBACK_STATUS_KIND`: the switch to a fallback model, shown while it answers. */
        const val FALLBACK_STATUS_KIND = "fallback"

        /** How long a call waits for the connection before it answers that it could not be made; a chat's open and its follower wait as long as it takes. */
        const val HISTORY_WAIT_MS = 15_000L

        const val TAG = "KargaChat"

        /** BL-12: how many messages' pictures wait for their row at most, by the id they went out under. */
        const val UNFILED_PICTURES = 16

        /** BL-12: the turn's reason when its pictures could not go up again for a new chat: the message is not sent without them. */
        const val PICTURES_NOT_ATTACHED = "The picture could not be attached again."

        /** A return to the app within this window after the re-attach of a connection asks nothing more: it just asked what the server holds (BL-10 r2: the re-attach itself comes once per connection, so it needs no window). */
        const val REATTACH_ONCE_MS = 5_000L

        /** The id the port gives a running turn it joined (M2.0): its real id came before the phone listened. One Hermes started without an id gets `JOINED_TURN_ID:n`. */
        const val JOINED_TURN_ID = "joined"

        /** How long a turn's first events wait for the server to say whose turn it is; a prompt still on its way is then the phone's own. */
        const val JOIN_RESUME_MS = 8_000L

        /** BL-11: a repeat of a submit whose answer was lost waits this long once the socket is back, so a socket that says Online while it closes is not asked in a spin. */
        const val REASK_MS = 300L

        /** How long before the server is asked again about a turn it did not say whose it is, when that request failed at once. */
        const val JOIN_RESUME_RETRY_MS = 2_000L

        /** BL-04: how far behind the ring's end a join asks for a running turn's events: a turn's start lies within this many events of its end, tool calls and commentary included. */
        const val CATCH_UP_EVENTS = 1_500L

        /** What [settleChat] finds in its lock when the open was overtaken ([LOST]) or the server could not answer now ([AGAIN]); any other value is the chat's [ChatOpen]. */
        private val LOST = Any()
        private val AGAIN = Any()

        /** The waits before a prompt the server could not take now is sent again, the same send (BL-07), and before a resume it could not answer now is asked again (BL-10); a fourth refusal stands. */
        val RETRY_WAITS_MS = longArrayOf(2_000L, 4_000L, 8_000L)
    }
}

/**
 * Where an automation created in the app reports: Hermes' delivery token for the server's own profile's Bot Chat
 * (`CronManageParams.deliver`, documented `bot-chat[:name]`; `cron/scheduler_delivery.py` `parse_bot_chat_deliver_token`).
 * Bare, it is the profile every phone reaches (K68): karga-core refuses only another profile's (`bot-chat:<other>`),
 * and the app's cron channel reads exactly this one session.
 */
internal const val BOT_CHAT_DELIVER = "bot-chat"

/** Hermes keeps skills, bundles and a pending input from the slash worker: the live session runs them (`command.dispatch`). */
internal const val SLASH_NEEDS_DISPATCH = 4018

/** One ask of Hermes with a slash command: its answer, or what it ended in. */
internal data class SlashAsk(val result: SlashExecResult?, val failure: Exception? = null)

/**
 * What the asks mean for a command, in Hermes Desktop's order
 * (`apps/desktop/src/app/session/hooks/use-prompt-actions/slash.ts`): an answer is followed; when the slash worker
 * will not serve the command (4018) the live session is asked, and its answer counts; a refusal is Hermes' answer,
 * in its words (Desktop's `error: /name failed: …`); when Hermes was not reached at all, there is no answer.
 */
internal fun commandAnswer(exec: SlashAsk, dispatch: SlashAsk?, typed: String): SlashCommands.Outcome? {
    exec.result?.let { return SlashCommands.interpret(it, typed) }
    val refused = exec.failure as? RpcException ?: return null
    if (refused.code == SLASH_NEEDS_DISPATCH) {
        dispatch?.result?.let { return SlashCommands.interpret(it, typed) }
        // only a refusal Hermes answered counts: when the live session could not be asked, the command was not run at all
        return (dispatch?.failure as? RpcException)?.let { refusedText(typed, it) }
    }
    return refusedText(typed, refused)
}

/** Desktop's line for a command Hermes refused: its message follows the command, without the wire's `rpc <code>:` prefix. */
private fun refusedText(typed: String, refusal: RpcException): SlashCommands.Outcome =
    SlashCommands.Outcome.Output("error: ${typed.substringBefore(' ')} failed: ${refusal.message.orEmpty().removePrefix("rpc ${refusal.code}: ")}")

/** "🔍 Web Search & Scraping" → "Web Search & Scraping": the leading emoji and its spacing dropped. */
internal fun toolsetLabel(raw: String): String = raw.trim().dropWhile { !it.isLetterOrDigit() }.trim()

/** Hermes' config-only toolsets (`hermes_cli.tools_config._CONFIG_ONLY_TOOLSETS`): not switched through tools.configure. */
internal val CONFIG_ONLY_TOOLSETS = setOf("stt")
