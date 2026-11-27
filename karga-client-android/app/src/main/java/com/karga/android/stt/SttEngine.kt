package com.karga.android.stt

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Streaming speech-to-text results (A6a). Partials are assumed CUMULATIVE
 * (each Partial carries the best-so-far transcription of the whole
 * utterance); Final is the settled text for the stopped session.
 */
sealed interface SttResult {
    data class Partial(val text: String) : SttResult
    data class Final(val text: String) : SttResult

    /**
     * ST4-6 (`docs/contracts/stt-long-takes.md` §1): a committed segment — text the
     * server finalised and will not change again. The `partial` line stays
     * cumulative (committed segments joined + the open segment), so a client that
     * only renders text needs nothing here; this is for knowing WHICH part of the
     * live text is already stable, and for counting segments in the log.
     */
    data class Segment(val index: Int, val text: String, val endSec: Double) : SttResult

    /**
     * ST4-6 §3: the keepalive — sent whenever ≥ 10 s pass with no other line. The
     * bytes on the wire are the whole point (they reset the read timeout); the
     * number is never rendered.
     */
    data class Heartbeat(val audioSec: Double) : SttResult

    /**
     * ST4-6 §4: the server's own cap, sent as the stream's first line and again at
     * the warning lead. The client takes its limit numbers from here instead of
     * guessing them, and the cap ends with a `final`, never an error.
     */
    data class Limit(val atSec: Long, val warnSec: Long) : SttResult

    /**
     * ST4-2: an error carries WHY it happened (contract §3) — the engine knows
     * whether the stream died, the endpoint refused or the server answered with
     * `{"error"}`, and that is what the composer's failure line shows.
     */
    data class Error(
        val message: String,
        val cause: Throwable? = null,
        val reason: SttFailureReason = SttFailureReason.Server,
    ) : SttResult
}

/**
 * One recognition session. The capture pipeline feeds raw PCM16LE mono
 * 16 kHz frames; results arrive on [results] until the session completes.
 */
interface SttSession {
    /** Live results; completes after [stop] settles or [cancel]. */
    val results: Flow<SttResult>

    /** Feed one PCM16LE chunk (any size; ~20 ms cadence typical). */
    fun feed(pcm: ByteArray)

    /** Signal end-of-audio; a Final (or Error) then completion follows. */
    fun stop()

    /** Discard this utterance; no Final is emitted. */
    fun cancel()
}

/**
 * ST4-4: the B9 one-shot — POST a whole take (one `application/octet-stream`
 * body, NOT multipart) and get its final back. This is what the silent retry and
 * the failure line's Retry speak; the same `/v1/stt` endpoint as the live stream.
 */
fun interface WholeFileStt {
    /** [SttResult.Final] with the text, or [SttResult.Error] — never a throw, never silence. */
    suspend fun transcribe(pcm: ByteArray, takeId: String, timeoutMs: Long): SttResult
}

fun interface SttEngine {
    /** Opens a session; safe to call per utterance. */
    fun start(): SttSession

    /**
     * ST4-4: open a session that carries [takeId] to the server as
     * `X-Karga-Take`, so the app's log and the service's journal line up on one
     * id. Engines that cannot send it keep [start]'s behaviour.
     */
    fun startTake(takeId: String): SttSession = start()

    /**
     * B0: false when this engine cannot transcribe (STT unconfigured). The
     * controller surfaces an error instead of pretending to record — a
     * silent stub must never stand in for a missing engine in production.
     */
    fun isReady(): Boolean = true

    /**
     * ST4-4: null = this engine cannot replay a saved take (a fake, an
     * unconfigured engine). The controller only offers Retry when this answers.
     */
    fun wholeFile(): WholeFileStt? = null
}

/** B0: plain error carried in voice state when no STT engine is configured. */
const val STT_NOT_CONFIGURED_MESSAGE = "speech-to-text is not configured — it is fetched from the server on connect"

/**
 * ST4-1 (contract §3): WHY a take failed, in the vocabulary the composer shows.
 * [canRetry] is the honest answer to "does Retry have anything to replay?" — a
 * mic that never worked and an endpoint that never answered have nothing.
 */
enum class SttFailureReason(val canRetry: Boolean) {
    /** never opened: unconfigured / 401 / connect failure / non-2xx (ST1 order O6) */
    Connect(canRetry = false),

    /** died mid-take: stream dropped, write failed (O1, O2) */
    Stream(canRetry = true),

    /** no final inside the audio-scaled budget (O4) */
    Timeout(canRetry = true),

    /** the server said `{"error": …}` (O9) */
    Server(canRetry = true),

    /** the final came back blank (O5) */
    Empty(canRetry = true),

    /** capture failed / permission lost (O3, O7, O8) */
    Mic(canRetry = false),
}

/**
 * Deterministic engine for TESTS ONLY (B0: production never falls back to
 * it — an unconfigured [SettingsBackedEngine] is an error, not a stub).
 *
 * Each [SttSession.feed] emits a Partial with a growing prefix of
 * [transcript] (proportional to the audio fed so far); [SttSession.stop]
 * emits Final(transcript). With an empty transcript it stays silent —
 * recording works, transcription simply produces nothing.
 */
class StubEngine(private val transcript: String = "") : SttEngine {

    override fun start(): SttSession = Session(transcript)

    private class Session(private val transcript: String) : SttSession {
        private val _results = MutableSharedFlow<SttResult>(extraBufferCapacity = 32)
        override val results = _results.asSharedFlow()

        private var fedBytes = 0L
        private val totalToEmit = transcript.length

        override fun feed(pcm: ByteArray) {
            fedBytes += pcm.size
            if (totalToEmit == 0) return
            // ~one character per 12.5 ms of audio (200 bytes) — steady partials
            val chars = ((fedBytes / BYTES_PER_CHAR).toInt()).coerceAtMost(totalToEmit)
            _results.tryEmit(SttResult.Partial(transcript.take(chars)))
        }

        override fun stop() {
            _results.tryEmit(SttResult.Final(transcript))
        }

        override fun cancel() = Unit
    }

    companion object {
        const val BYTES_PER_CHAR = 200L
    }
}
