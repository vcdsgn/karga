package com.karga.android.stt

import android.util.Log

/**
 * ST4-5 (S6): the voice machine keeps its own record — logcat under `KargaStt`
 * always, and the persisted last-50 ring when the mic provided somewhere to keep
 * it ([VoiceCapture.storage]). ST1's complaint was that there was nothing to
 * read after a loss ("no client logging at all", ST1-08), so every take is
 * accounted for: `begin`, `stop`, `retry`, then exactly one of `final` / `fail` /
 * `cancel`.
 *
 * Both places carry the same fields and neither can carry speech: the lines are
 * built from ids, counts and [SttFailureReason] tokens, never from a message body.
 */
class DictationRecorder(
    private val store: DictationStore?,
    private val now: () -> Long = System::currentTimeMillis,
    private val logcat: (String) -> Unit = defaultLogcat,
) {

    private var startedAt = 0L

    companion object {
        /**
         * The real sink. `android.util.Log` is an unmocked stub under JVM unit
         * tests, and a log line must never be the reason a take fails, so the call
         * is guarded: production writes to logcat, a test that did not inject a
         * sink simply loses the line.
         */
        val defaultLogcat: (String) -> Unit = { line -> runCatching { Log.i(DictationLog.TAG, line) } }
    }

    fun begin(id: String) {
        startedAt = now()
        logcat(DictationLog.line("begin", listOf("id" to id)))
    }

    /** The audio stopped: how much there was is the first answer to "did it hear me". */
    fun stop(id: String, ms: Long, bytes: Long) {
        logcat(DictationLog.line("stop", listOf("id" to id, "ms" to ms, "bytes" to bytes)))
    }

    /** B9 replay of the kept audio — silent in the UI, never silent in the log. */
    fun retry(id: String, attempt: Int, bytes: Long) {
        logcat(DictationLog.line("retry", listOf("id" to id, "attempt" to attempt, "bytes" to bytes)))
    }

    fun final(id: String, ms: Long, bytes: Long, chars: Int, retries: Int, segments: Int = 0) {
        logcat(
            DictationLog.line(
                "final",
                listOf(
                    "id" to id,
                    "ms" to ms,
                    "bytes" to bytes,
                    "chars" to chars,
                    "retries" to retries,
                    // ST4-6 §6: the server journals `segments=` as well, so one id lines up.
                    "segments" to segments,
                ),
            ),
        )
        record(id, ms, bytes, chars, DictationTake.OUTCOME_FINAL, retries, "")
    }

    fun fail(
        id: String,
        ms: Long,
        bytes: Long,
        chars: Int,
        retries: Int,
        error: String,
        segments: Int = 0,
    ) {
        logcat(
            DictationLog.line(
                "fail",
                listOf(
                    "id" to id,
                    "ms" to ms,
                    "bytes" to bytes,
                    "chars" to chars,
                    "retries" to retries,
                    "segments" to segments,
                    "error" to error,
                ),
            ),
        )
        record(id, ms, bytes, chars, DictationTake.OUTCOME_FAIL, retries, error)
    }

    fun cancel(id: String, ms: Long, bytes: Long, retries: Int) {
        logcat(DictationLog.line("cancel", listOf("id" to id, "ms" to ms, "bytes" to bytes)))
        record(id, ms, bytes, 0, DictationTake.OUTCOME_CANCEL, retries, "")
    }

    private fun record(
        id: String,
        ms: Long,
        bytes: Long,
        chars: Int,
        outcome: String,
        retries: Int,
        error: String,
    ) {
        store?.append(
            DictationTake(
                timeMs = if (startedAt == 0L) now() else startedAt,
                id = id,
                ms = ms,
                bytes = bytes,
                chars = chars,
                outcome = outcome,
                retries = retries,
                error = error,
            ),
        )
    }
}
