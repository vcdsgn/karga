package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Voice state machine (A6a), pure over interfaces — capture and engine are
 * injected, so the whole lifecycle is JVM-testable:
 *
 *   idle ──begin──▶ recording ──end──▶ transcribing ──final──▶ done ──▶ idle
 *     │                │                  │
 *     │                └────cancel────────┴──▶ idle (partial discarded, no Final)
 *     │
 *     └──begin w/o permission──▶ needsPermission ──Android's yes──▶ recording
 *                                     │
 *                                     ├──our "Don't allow" / Back──▶ idle, nothing else shown
 *                                     └──Android's own no──▶ failed(Mic): the microphone-off notice (F09.03)
 *
 * Errors (engine/capture/timeout) land in [VoiceState.Failed] and clear on
 * the next begin. Partials are cumulative; the Final text is emitted once
 * as [Event.FinalText] for the composer to drop into the draft.
 *
 * ST4-1 (contract: `docs/contracts/stt-voice-ui.md`) adds what the bar needs
 * on top of that machine: the meter window ([VoiceLevelMeter]), the take's
 * elapsed clock, the failure reason/canRetry behind [VoiceState.Failed] and
 * the audio-cap warning. ST4-2/3/4 add the no-loss rules, the lifecycle and
 * the kept audio — see the contract.
 */
class SttController(
    private val capture: VoiceCapture,
    private val engine: SttEngine,
    private val scope: CoroutineScope,
    private val hasMicrophonePermission: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val finalTimeoutMs: Long = DEFAULT_FINAL_TIMEOUT_MS,
    /** B0: live engine readiness (STT configured?); state re-emits so mic availability updates. */
    private val engineReadiness: Flow<Boolean>? = null,
    /**
     * R5a: capture-side failures surfaced by [com.karga.android.audio.AudioRecordCapture]
     * (read errors, handler catches). Mid-utterance they land in
     * [VoiceState.Failed] — a visible state, never an uncaught crash.
     */
    private val captureErrors: Flow<String> = emptyFlow(),
    /** ST4-1/ST4-6 §4: the audio cap assumed until the server's `limit` line arrives (900 s). */
    private val takeCapMs: Long = DEFAULT_TAKE_CAP_MS,
    /** ST4-6 §4: how far before the cap the warning fires, until the server's `limit` line says otherwise. */
    private val limitWarnMs: Long = LIMIT_WARN_MS,
    /** ST4-5: where the machine's own lines go; production logs to logcat under `KargaStt`. */
    private val logLine: (String) -> Unit = DictationRecorder.defaultLogcat,
) {

    sealed interface VoiceState {
        data object Idle : VoiceState
        data object NeedsPermission : VoiceState
        data class Recording(
            val level: Float = 0f,
            val elapsedMs: Long = 0,
            val partial: String = "",
            /** ST4-1: the meter window (contract §2) — always [VoiceLevelMeter.WINDOW] entries. */
            val levels: List<Float> = EMPTY_LEVELS,
            /** ST4-1: this take is within [LIMIT_WARN_MS] of [takeCapMs]. */
            val limitWarning: Boolean = false,
            /**
             * ST4-6 (long-take contract §1): how much of [partial] the server has
             * already committed — the stable prefix of the live text. 0 when the
             * client cannot prove it (an unsegmented server, or a partial that did
             * not arrive as the joined segments).
             */
            val committedChars: Int = 0,
            /** ST4-6: committed segments so far; the open segment is the rest. */
            val segments: Int = 0,
            /** ST4-6 §4: the cap in force — the server's own `at_s` once it has spoken. */
            val audioCapMs: Long = 0L,
            /** F32.02: the live stream is gone and the mic records on into the phone's copy of the take. */
            val offline: Boolean = false,
        ) : VoiceState
        data class Transcribing(
            val partial: String,
            /** ST4-6: as [Recording.committedChars] — the tail is still being finalised. */
            val committedChars: Int = 0,
            val segments: Int = 0,
            val audioCapMs: Long = 0L,
            /** F32.03: the take is transcribed from the whole recording kept on the phone, not the live stream. */
            val savedTake: Boolean = false,
        ) : VoiceState
        data object Done : VoiceState

        /**
         * ST4-1: a failure carries WHY (contract §3) so the composer can say it and
         * offer Retry — the message alone used to be dropped on the floor (ST1-04).
         */
        data class Failed(
            val message: String,
            val reason: SttFailureReason = SttFailureReason.Server,
            val canRetry: Boolean = true,
            /** ST4-2: the last live words at the moment it died — the draft keeps them. */
            val partial: String = "",
        ) : VoiceState
    }

    sealed interface Event {
        /** Settled transcription — merge into the composer draft. */
        data class FinalText(val text: String) : Event

        /** The UI should fire the system permission request. */
        data object RequestMicrophonePermission : Event
    }

    private val _state = MutableStateFlow<VoiceState>(VoiceState.Idle)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 16)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private var session: SttSession? = null
    private var pumpJob: Job? = null
    private var startedAt = 0L
    private var lastPartial = ""

    /** ST4-1: the meter window — a value, pushed forward per frame, reset per take. */
    private var meter = VoiceLevelMeter.empty()

    /**
     * ST4-4 (S2): the take's own audio. The mic owns the app-private directory
     * ([VoiceCapture.storage]), so the vault follows it — a fake capture with no
     * storage keeps nothing and simply cannot be retried.
     */
    private val vault = TakeAudioVault(capture.storage?.audioDir)
    private var takeId: String = ""
    private var takeWriter: TakeAudioVault.TakeWriter? = null
    private var takeBytes: Long = 0L

    /** ST4-4 (V answer 5): the ONE silent retry is spent, and never silently twice. */
    private var silentRetrySpent = false

    /** ST4-5: the whole-file replays this take spent — silent in the UI, never in the log. */
    private var retryCount = 0

    /**
     * The live stream died while V was still speaking. The mic keeps going into the kept audio, and the take is
     * transcribed from that file when V stops (V, 2026-11-26: "it constantly gets disconnects and loses the entire
     * voice, so you have to record from zero").
     */
    private var streamLost = false

    /**
     * ST4-5: the machine's own record — logcat under `KargaStt` always, the
     * persisted ring when the mic gave it a file ([VoiceCapture.storage]).
     */
    private val dictation = DictationRecorder(
        store = capture.storage?.logFile?.let(::FileDictationStore),
        now = now,
        logcat = logLine,
    )
    private var stopLogged = false

    /**
     * ST4-6: what the server has committed (joined `segment` lines) and how many.
     * The live `partial` already contains this text — this is the client knowing
     * which part of it is safe to render as steady text.
     */
    private var committedText: String = ""
    private var segmentCount = 0

    /** ST4-6 §4: the cap and its warning lead, taken from the server's `limit` line. */
    private var capMs: Long = takeCapMs
    private var warnLeadMs: Long = limitWarnMs

    /** False while a take holds the mic; [stopCapture] releases it once. */
    private var captureStopped = true

    /** The take's public id — the same id the service logs (`X-Karga-Take`). */
    val take: String get() = takeId

    /** Bytes of the take heard so far (the dictation log reports it; it is never text). */
    val audioBytes: Long get() = takeBytes

    /** ST4-6: committed segments heard so far (the open segment is not counted). */
    val segments: Int get() = segmentCount

    /**
     * ST4-6 §1: the length of the live text the server has committed — the stable
     * prefix a bar can render steady while the rest still moves. 0 when it cannot
     * be proved (no segments, or a partial that is not the joined segments).
     */
    val committedChars: Int
        get() = if (committedText.isNotEmpty() && lastPartial.startsWith(committedText)) {
            committedText.length
        } else {
            0
        }

    /** ST4-6 §4: the cap in force, in ms — the server's own number once it has spoken. */
    val audioCapMs: Long get() = capMs

    /** Utterance settled (finished/failed/cancelled) — guards double settlement. */
    private var settled = true

    /**
     * ST4-fix-1: every async job belongs to its take. [begin] bumps the
     * generation; a job that captured a stale one does nothing — no state
     * change, no replay POST, no log line — even if the NEXT take is live
     * by the time it wakes.
     */
    private var generation = 0L

    /** The take's stop-wait: tracked, and cancelled wherever the take settles or a new one begins. */
    private var stopWaitJob: Job? = null

    /**
     * Completed when this take settles — or as soon as its resolution (a
     * retry) is under way. The pump is the ONLY consumer of `results`
     * (a non-replaying flow: every re-subscribe drops what arrived between
     * them); the stop path waits here instead of reading lines itself.
     */
    private var settleSignal: CompletableDeferred<Unit>? = null

    /**
     * A yes from Android's own dialog, kept for the take it starts. A no is never kept: the microphone is Android's
     * to give later, in its settings.
     */
    private var permissionOverride: Boolean? = null

    /** B0: whether the engine can transcribe — drives mic availability downstream. */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /**
     * R5a: any throwable escaping a voice coroutine lands here, becomes a
     * Failed state and clears on the next begin — the phone crashes were a
     * read-loop NPE reaching the default uncaught handler.
     */
    private val pipelineFailureHandler = CoroutineExceptionHandler { _, t ->
        fail("voice pipeline failed: ${t.message ?: t.javaClass.simpleName}", SttFailureReason.Stream)
    }

    private fun launchSafely(block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch(pipelineFailureHandler, block = block)

    init {
        _ready.value = engine.isReady()
        engineReadiness?.let { flow ->
            scope.launch { flow.collect { _ready.value = it } }
        }
        scope.launch { captureErrors.collect { fail("microphone failed: $it", SttFailureReason.Mic) } }
        // ST4-3 (V answer 7): leaving the app or the screen going off ends the take
        // cleanly — the words heard so far are finalised, nothing records in the
        // background (there is deliberately no `microphone` foreground-service type).
        scope.launch {
            capture.backgrounded.collect {
                if (_state.value is VoiceState.Recording || _state.value is VoiceState.Transcribing) end()
            }
        }
    }

    /** ST4-1: the take's elapsed clock, so a frozen state can still report it. */
    val elapsedMs: Long get() = if (startedAt == 0L) 0L else now() - startedAt

    /** ST4-1: the last meter window (frozen after the take stops). */
    val levels: List<Float> get() = meter.bars

    private fun permitted(): Boolean = permissionOverride ?: hasMicrophonePermission()

    // ── actions (idempotent per state) ──────────────────────────────────

    fun begin() {
        when (_state.value) {
            VoiceState.Idle, VoiceState.Done, is VoiceState.Failed, VoiceState.NeedsPermission -> Unit
            else -> return
        }
        if (!engine.isReady()) {
            // B0: no silent stub — an unconfigured engine is a plain error.
            _state.value = VoiceState.Failed(
                STT_NOT_CONFIGURED_MESSAGE,
                SttFailureReason.Connect,
                canRetry = false,
            )
            return
        }
        if (!permitted()) {
            _state.value = VoiceState.NeedsPermission
            _events.tryEmit(Event.RequestMicrophonePermission)
            return
        }
        try {
            capture.start()
        } catch (e: SecurityException) {
            permissionOverride = null
            _state.value = VoiceState.NeedsPermission
            _events.tryEmit(Event.RequestMicrophonePermission)
            return
        } catch (e: Exception) {
            _state.value = VoiceState.Failed(
                "microphone unavailable: ${e.message}",
                SttFailureReason.Mic,
                canRetry = false,
            )
            return
        }
        // ST4-fix-1: a new take ends the old take's async business
        stopWaitJob?.cancel()
        stopWaitJob = null
        generation += 1L
        settleSignal = CompletableDeferred()
        takeId = newTakeId()
        committedText = ""
        segmentCount = 0
        val s = engine.startTake(takeId)
        session = s
        startedAt = now()
        lastPartial = ""
        settled = false
        meter = VoiceLevelMeter.empty()
        takeBytes = 0L
        silentRetrySpent = false
        streamLost = false
        takeWriter = vault.open(takeId)
        captureStopped = false
        retryCount = 0
        stopLogged = false
        dictation.begin(takeId)
        _state.value = VoiceState.Recording(levels = meter.bars, audioCapMs = capMs)
        pumpJob = launchSafely {
            // R5a: catch at the failing coroutine itself — a child failure
            // cancels this scope as plain cancellation and a parent-context
            // handler never sees the cause. Visible Failed, never uncaught.
            fun recover(e: Exception) {
                if (e is CancellationException) throw e
                fail("voice pipeline failed: ${e.message ?: e.javaClass.simpleName}", SttFailureReason.Stream)
            }
            launch {
                try {
                    s.results.collect { onEngineResult(it) }
                } catch (e: Exception) {
                    recover(e)
                }
            }
            launch {
                try {
                    capture.frames.collect { frame ->
                        // ST4-4: the audio is kept from the first frame, not from the
                        // failure — that is what makes a silent retry possible at all.
                        // The file is written first: the upload is never what decides
                        // whether a frame is kept.
                        takeWriter?.write(frame.pcm)
                        takeBytes = takeWriter?.bytes ?: takeBytes
                        if (!streamLost) s.feed(frame.pcm)
                        val current = _state.value
                        if (current is VoiceState.Recording) {
                            meter = meter.push(frame.level)
                            val levels = meter.bars
                            val elapsed = now() - startedAt
                            _state.value = current.copy(
                                // level keeps A4's meaning (the raw per-frame RMS); the meter
                                // is the window beside it — the smoothing never touches it.
                                level = frame.level,
                                elapsedMs = elapsed,
                                partial = lastPartial,
                                levels = levels,
                                limitWarning = elapsed in (capMs - warnLeadMs)..<capMs,
                                committedChars = committedChars,
                                segments = segmentCount,
                                audioCapMs = capMs,
                            )
                        }
                    }
                } catch (e: Exception) {
                    recover(e)
                }
            }
        }
    }

    fun end() {
        if (_state.value !is VoiceState.Recording) return
        _state.value = VoiceState.Transcribing(lastPartial, committedChars, segmentCount, capMs)
        stopCapture()
        closeTakeWriter()
        logTakeStop()
        if (streamLost) {
            val gen = generation
            stopWaitJob = launchSafely {
                retryQuietlyThenFail("the live stream was lost mid-take", SttFailureReason.Stream, gen)
            }
            return
        }
        val s = session ?: return
        // ST4-fix-1: the pump owns `results`; the stop path waits for the
        // take to settle (or be resolved by a retry) and acts only on the
        // timeout — and only if this is still its take.
        val gen = generation
        val signal = settleSignal ?: return
        stopWaitJob = launchSafely {
            try {
                s.stop()
                val inTime = withTimeoutOrNull(finalBudgetMs()) { signal.await() }
                if (gen != generation) return@launchSafely
                if (inTime == null) {
                    retryQuietlyThenFail(
                        "transcription timed out", SttFailureReason.Timeout, gen)
                }
                // else: the pump settled the take — final, or an engine
                // error already on its own resolution path
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == generation) {
                    fail("transcription failed: ${e.message}", SttFailureReason.Stream)
                }
            }
        }
    }

    /**
     * ST4-4 (V answer 5, S3): the stream died or the final never came — before
     * anything is shown, the take is retried ONCE from the audio kept on disk, a
     * whole-file POST to the same endpoint with a timeout scaled to the audio.
     * The card stays `Finishing`: V sees nothing unless the retry fails too.
     */
    private suspend fun retryQuietlyThenFail(
        message: String,
        reason: SttFailureReason,
        gen: Long = generation,
    ) {
        // ST4-fix-1: a stale job does nothing at all — not even a log line.
        if (gen != generation) return
        // todo #83 diagnostics: the reason (never the message or the audio) for every silent retry
        logLine("take id=$takeId retry requested: reason=$reason settled=$settled cause=${message.take(120)}")
        // the take is being resolved: the stop-wait must not ALSO time out
        // into a second resolution while this replay is in flight
        settleSignal?.complete(Unit)
        if (!reason.canRetry || silentRetrySpent) {
            fail(message, reason)
            return
        }
        // A death heard mid-take arrives while the card still says Recording: the
        // retry runs under Finishing, so what V sees is a take that keeps working.
        if (_state.value is VoiceState.Recording) {
            _state.value = VoiceState.Transcribing(lastPartial, committedChars, segmentCount, capMs)
            closeTakeWriter()
            logTakeStop()
        }
        when (val replay = replayWholeFile()) {
            is Replay.Final -> if (gen == generation) finish(replay.text)
            is Replay.Failed -> if (gen == generation) fail(
                "${replay.message} (kept the words after a silent retry)",
                replay.reason,
            )

            Replay.Nothing -> if (gen == generation) fail(message, reason)
        }
    }

    private sealed interface Replay {
        data class Final(val text: String) : Replay
        data class Failed(val message: String, val reason: SttFailureReason) : Replay

        /** Nothing to replay: no audio kept, or an engine that cannot replay. */
        data object Nothing : Replay
    }

    private suspend fun replayWholeFile(): Replay {
        // ST4-fix-1: the take that owns this replay — its id, not whatever
        // the controller is on when the POST returns.
        val id = takeId
        val wholeFile = engine.wholeFile() ?: return Replay.Nothing
        val pcm = vault.readAll(id)?.takeIf { it.isNotEmpty() } ?: return Replay.Nothing
        (_state.value as? VoiceState.Transcribing)?.let { _state.value = it.copy(savedTake = true) }
        silentRetrySpent = true
        retryCount++
        dictation.retry(id, retryCount, pcm.size.toLong())
        val budget = finalBudgetMs()
        return when (val result = withTimeoutOrNull(budget) { wholeFile.transcribe(pcm, id, budget) }) {
            is SttResult.Final -> Replay.Final(result.text)
            is SttResult.Error -> Replay.Failed(result.message, result.reason)
            is SttResult.Partial -> Replay.Failed(result.text, SttFailureReason.Stream)
            // A one-shot answers with its final; anything else it streamed is not an answer.
            is SttResult.Segment, is SttResult.Heartbeat, is SttResult.Limit ->
                Replay.Failed("the retry answered with no final", SttFailureReason.Stream)

            null -> Replay.Failed("transcription timed out twice", SttFailureReason.Timeout)
        }
    }

    /**
     * ST4-1 — ✓ (contract §5): stop the take and finalise it into the draft.
     * Today that is exactly [end]; it is its own entry point because ✓ is a
     * user-facing commitment (finish, never send) and `end()` is the gesture seam.
     */
    fun confirm() = end()

    /**
     * ST4-1/ST4-4 — the failure line's Retry (contract §5): re-POST the SAME kept
     * audio and try again. With nothing on disk, or an engine that cannot replay,
     * there is nothing to replay: the failure clears and the next mic tap starts a
     * fresh take.
     */
    fun retry() {
        if (_state.value !is VoiceState.Failed) {
            dismissFailure()
            return
        }
        val wholeFile = engine.wholeFile()
        val pcm = vault.readAll(takeId)?.takeIf { it.isNotEmpty() }
        if (wholeFile == null || pcm == null) {
            dismissFailure()
            return
        }
        settled = false
        _state.value = VoiceState.Transcribing(lastPartial, committedChars, segmentCount, capMs, savedTake = true)
        // ST4-fix-1: the manual retry belongs to this take too — its result
        // may not settle a take that began while the POST was in flight
        val gen = generation
        val id = takeId
        launchSafely {
            val budget = finalBudgetMs()
            val result = withTimeoutOrNull(budget) { wholeFile.transcribe(pcm, id, budget) }
            if (gen != generation) return@launchSafely
            when (result) {
                is SttResult.Final -> finish(result.text)
                is SttResult.Error ->
                    fail("${result.message} (retry from the kept audio)", result.reason)

                is SttResult.Partial -> fail("the retry answered with no final", SttFailureReason.Stream)
                is SttResult.Segment, is SttResult.Heartbeat, is SttResult.Limit ->
                    fail("the retry answered with no final", SttFailureReason.Stream)

                null -> fail("the retry timed out", SttFailureReason.Timeout)
            }
        }
    }

    /**
     * ST4-3: stop the take and be DONE — the capture is released, the utterance is
     * settled, and the caller keeps whatever words it already has. This is the
     * chat-switch stop: the polished final is owed to the chat V left, so waiting
     * for it would only hold the card up in the chat he opened instead.
     */
    fun stopAndKeep() {
        when (_state.value) {
            is VoiceState.Recording, is VoiceState.Transcribing -> Unit
            else -> return
        }
        settled = true
        settleSignal?.complete(Unit)
        stopWaitJob?.cancel()
        stopWaitJob = null
        pumpJob?.cancel()
        pumpJob = null
        session?.cancel()
        session = null
        stopCapture()
        closeTakeWriter()
        vault.prune(keepTakeId = takeId)
        startedAt = 0L
        logTakeStop()
        dictation.cancel(takeId, TakeAudioVault.msOf(takeBytes), takeBytes, retryCount)
        _state.value = VoiceState.Idle
    }

    fun cancel() {
        when (_state.value) {
            is VoiceState.Recording, is VoiceState.Transcribing -> Unit
            else -> return
        }
        settled = true
        settleSignal?.complete(Unit)
        stopWaitJob?.cancel()
        stopWaitJob = null
        pumpJob?.cancel()
        pumpJob = null
        session?.cancel()
        session = null
        stopCapture()
        // ✕ is a discard, not a failure: its audio goes with it (ST4-4 keeps only
        // the takes that failed on their own, and only the newest few).
        closeTakeWriter()
        vault.delete(takeId)
        vault.prune()
        logTakeStop()
        dictation.cancel(takeId, TakeAudioVault.msOf(takeBytes), takeBytes, retryCount)
        lastPartial = ""
        startedAt = 0L
        _state.value = VoiceState.Idle // discard — no FinalText event
    }

    /**
     * Android's answer to its own dialog (F07.02 "While using the app"). A yes starts the take. A no is the
     * microphone-off notice (F09.03): [VoiceState.Failed] for the microphone, with nothing to retry. A no is never
     * remembered, so the next tap on the mic asks Android's own state again, and a microphone allowed meanwhile in
     * Android's settings is seen then.
     */
    fun onPermissionResult(granted: Boolean) {
        permissionOverride = if (granted) true else null
        if (_state.value != VoiceState.NeedsPermission) return
        if (granted) {
            begin()
        } else {
            _state.value = VoiceState.Failed(MICROPHONE_REFUSED_MESSAGE, SttFailureReason.Mic, canRetry = false)
        }
    }

    /**
     * "Don't allow" or Back on Karga's own question (F07.02): the person's, not Android's refusal. The question goes
     * away and nothing else shows; the next tap on the mic asks again.
     */
    fun declinePermission() {
        if (_state.value == VoiceState.NeedsPermission) _state.value = VoiceState.Idle
    }

    /**
     * The app is back (ON_RESUME), as from Android's settings: the microphone is looked at again. The microphone-off
     * notice (F09.03) closes when the permission is there now; not there, it stays. Nothing records by itself: the
     * next tap on the mic does.
     */
    fun recheckPermission() {
        val current = _state.value
        if (current is VoiceState.Failed && current.reason == SttFailureReason.Mic && permitted()) _state.value = VoiceState.Idle
    }

    fun retryAfterPermissionDenied() {
        if (_state.value == VoiceState.NeedsPermission) begin()
    }

    fun dismissFailure() {
        if (_state.value is VoiceState.Failed) _state.value = VoiceState.Idle
    }

    /**
     * ST4-3: the owner is going away (the conversation's ViewModel cleared, the
     * runtime stopping). Whatever the take was doing, the mic is released and no
     * coroutine is left pumping frames — a leaked capture keeps the mic indicator
     * lit on V's phone and costs battery.
     */
    fun release() {
        settled = true
        settleSignal?.complete(Unit)
        stopWaitJob?.cancel()
        stopWaitJob = null
        pumpJob?.cancel()
        pumpJob = null
        session?.cancel()
        session = null
        stopCapture()
        closeTakeWriter()
        vault.prune(keepTakeId = takeId)
        startedAt = 0L
        _state.value = VoiceState.Idle
    }

    // ── internals ───────────────────────────────────────────────────────

    private suspend fun onEngineResult(result: SttResult) {        when (result) {
            is SttResult.Partial -> {
                lastPartial = result.text
                when (val current = _state.value) {
                    is VoiceState.Recording ->
                        _state.value = current.copy(partial = result.text)
                    is VoiceState.Transcribing ->
                        _state.value = current.copy(partial = result.text)
                    else -> Unit
                }
            }
            is SttResult.Final -> finish(result.text)
            // ST4-6 (long-take contract §1, §3, §4).
            is SttResult.Segment -> onSegment(result)
            // A tick is keepalive and nothing else: the bytes that carried it already
            // reset the read timeout, and rendering a number would pretend it was text.
            is SttResult.Heartbeat -> Unit
            is SttResult.Limit -> onLimit(result)
            // ST4-4: a stream that dies MID-TAKE — the common loss (order O1) — gets
            // the same silent retry as a death at the end, from the audio kept so far.
            is SttResult.Error ->
                if (!recordOnThrough(result)) retryQuietlyThenFail(result.message, result.reason)
        }
    }

    /**
     * A stream that dies or is refused while V is still speaking does not end the take: the mic keeps recording into
     * the kept audio, the dead upload is closed (so the server's stream slot is free again), and [end] transcribes the
     * file. Only a take that can be replayed records on; a refused token (401) never does.
     */
    private fun recordOnThrough(error: SttResult.Error): Boolean {
        if (_state.value !is VoiceState.Recording) return false
        val network = error.reason == SttFailureReason.Stream ||
            (error.reason == SttFailureReason.Connect && !error.message.startsWith(HttpSttEngine.AUTH_ERROR_MARKER))
        if (!network || silentRetrySpent || takeWriter == null || engine.wholeFile() == null) return false
        if (!streamLost) {
            streamLost = true
            logLine("take id=$takeId stream lost mid-take, recording on: reason=${error.reason}")
            session?.cancel()
            (_state.value as? VoiceState.Recording)?.let { _state.value = it.copy(offline = true) }
        }
        return true
    }

    /**
     * ST4-6 §1: a segment committed. The server's `partial` already carries the
     * joined text, so this changes no words — it says which words are now SAFE.
     * Joined the way the server joins them (one space); [committedChars] only
     * claims the prefix when the live partial really does start with it, so an
     * unexpected join style degrades to "nothing is stable yet" instead of a lie.
     */
    private fun onSegment(segment: SttResult.Segment) {
        segmentCount++
        committedText = if (committedText.isEmpty()) segment.text else "$committedText ${segment.text}"
        emitCommitted()
    }

    /**
     * ST4-6 §4: the server says its own cap (900 s today, warned 60 s before). The
     * app stops guessing: whatever the endpoint enforces is what the bar warns on.
     * At the cap the take ends with a `final`, so nothing here ever stops a take.
     */
    private fun onLimit(limit: SttResult.Limit) {
        capMs = limit.atSec * 1_000L
        warnLeadMs = ((limit.atSec - limit.warnSec).coerceAtLeast(1L)) * 1_000L
        emitCommitted()
    }

    /** Re-emit the live state with the current committed/segment counts. */
    private fun emitCommitted() {
        when (val current = _state.value) {
            is VoiceState.Recording -> _state.value =
                current.copy(committedChars = committedChars, segments = segmentCount, audioCapMs = capMs)

            is VoiceState.Transcribing -> _state.value =
                current.copy(committedChars = committedChars, segments = segmentCount, audioCapMs = capMs)

            else -> Unit
        }
    }

    private fun finish(text: String) {
        if (settled) return
        if (text.isBlank()) {
            // ST4-2 / ST1-09: an empty final is not "nothing to insert" — it is a
            // failure the composer can name, with the live words kept downstream.
            fail("the transcription came back empty", SttFailureReason.Empty)
            return
        }
        settled = true
        settleSignal?.complete(Unit)
        stopWaitJob?.cancel()
        stopWaitJob = null
        pumpJob?.cancel()
        pumpJob = null
        // a take settled by the whole-file retry still holds its dead live upload: close it, or it keeps one of the
        // server's stream slots until the call times out (2026-11-26: 503 "stream cap (2 active)" on the next takes)
        session?.cancel()
        session = null
        stopCapture()
        startedAt = 0L
        // ST4-4: the text is in hand — the take's audio has done its job.
        closeTakeWriter()
        vault.delete(takeId)
        vault.prune()
        logTakeStop()
        dictation.final(
            takeId,
            TakeAudioVault.msOf(takeBytes),
            takeBytes,
            text.trim().length,
            retryCount,
            segmentCount,
        )
        if (text.isNotBlank()) _events.tryEmit(Event.FinalText(text.trim()))
        // Done persists (observable) until the next begin/cancel — an
        // immediate Idle would be conflated away by StateFlow.
        _state.value = VoiceState.Done
    }

    private fun fail(message: String, reason: SttFailureReason = SttFailureReason.Server) {
        if (settled) return
        settled = true
        settleSignal?.complete(Unit)
        stopWaitJob?.cancel()
        stopWaitJob = null
        pumpJob?.cancel()
        pumpJob = null
        session?.cancel() // the failed take's upload is closed, not left holding a server stream slot
        session = null
        stopCapture()
        startedAt = 0L
        closeTakeWriter()
        // ST4-4: a failed take keeps its audio (bounded) so Retry has something to
        // replay; the last few failures only, so minutes-long takes cannot fill the cache.
        vault.prune(keepTakeId = takeId)
        logTakeStop()
        // ST4-5: the error column is a reason token, never the message — a message
        // is one bad endpoint away from carrying speech into the log.
        dictation.fail(
            takeId,
            TakeAudioVault.msOf(takeBytes),
            takeBytes,
            lastPartial.length,
            retryCount,
            reason.name,
            segmentCount,
        )
        // ST4-2 (S4): the live words ride out of the machine with the failure —
        // the composer splices them into the draft, so a death never erases a take.
        _state.value = VoiceState.Failed(message, reason, reason.canRetry, lastPartial)
    }

    // ── ST4-4: the take's audio and the budget that fits it ─────────────────

    /**
     * The final's budget, and the retry's (contract §4, §5, §7.5).
     *
     * With segments the server answers a stop in ≤ ~3 s at any take length, so a
     * flat 15 s floor is what §7.5 asks for. The added quarter-second per second of
     * audio stays for two reasons the contract itself documents: a take against a
     * server without segmentation still pays whole-utterance decode (ST1-05 died
     * exactly here), and §5's own retry formula `0.08 × audio_s + 10 s` is smaller
     * than what ST3-3b-3 measured — 107.5 s of wall time for a 10-minute one-shot
     * retry, floor-bound and accepted as R1. A client that abandons the audio the
     * server is still working on would turn V's rarest recovery into a guaranteed
     * loss, so this budget is the contract's number with the measurement on top.
     */
    fun finalBudgetMs(): Long {
        val audioSeconds = TakeAudioVault.msOf(takeBytes) / 1_000
        return finalTimeoutMs + (audioSeconds / 4) * 1_000
    }

    /**
     * One release per take, whoever gets there first: a mid-take engine error, its
     * silent retry and the failure that follows all end in the same seam, and the
     * mic must be handed back exactly once.
     */
    private fun stopCapture() {
        if (!captureStopped) {
            captureStopped = true
            capture.stop()
        }
    }

    private fun closeTakeWriter() {
        takeWriter?.close()
        takeBytes = takeWriter?.bytes ?: takeBytes
        takeWriter = null
    }

    /** ST4-5: `stop` exactly once per take, whoever reaches the end of the audio first. */
    private fun logTakeStop() {
        if (stopLogged) return
        stopLogged = true
        dictation.stop(takeId, TakeAudioVault.msOf(takeBytes), takeBytes)
    }

    /** A short random id, minted at `begin` and shared with the service's journal line. */
    private fun newTakeId(): String = buildString(TAKE_ID_LENGTH) {
        repeat(TAKE_ID_LENGTH) { append(TAKE_ID_ALPHABET[Random.nextInt(TAKE_ID_ALPHABET.length)]) }
    }

    companion object {
        const val DEFAULT_FINAL_TIMEOUT_MS = 15_000L

        /** ST4-6 §4: the audio cap the client assumes before the server says (`MAX_AUDIO_S` = 900 s). */
        const val DEFAULT_TAKE_CAP_MS = 900_000L

        /** ST4-6 §4: warn this far before the cap (the contract's own lead: 900 s cap, 840 s warn). */
        const val LIMIT_WARN_MS = 60_000L

        private const val TAKE_ID_LENGTH = 8
        private const val TAKE_ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

        /** The failure's message for a microphone Android refused; the composer draws the notice (F09.03) from the reason alone. */
        private const val MICROPHONE_REFUSED_MESSAGE = "the microphone was not allowed"

        /** The idle meter window — a flat row the composer can render as soon as a take starts. */
        val EMPTY_LEVELS: List<Float> = List(VoiceLevelMeter.WINDOW) { 0f }
    }
}
