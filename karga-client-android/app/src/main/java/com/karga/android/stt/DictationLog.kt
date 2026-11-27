package com.karga.android.stt

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ST4-5 (S6): one row per take — what happened, how long it was, how it ended.
 *
 * **Never any transcript text.** `chars` counts characters delivered; the words
 * themselves stay in the composer's draft and nowhere else. The `error` column is
 * a reason token from [SttFailureReason] (`Stream`, `Timeout`, …), not the server's
 * prose, because a message field is one bad endpoint away from carrying words.
 */
data class DictationTake(
    /** When the take began, epoch ms. */
    val timeMs: Long,
    /** The same short id the server logged as `X-Karga-Take`. */
    val id: String,
    /** Audio heard, in ms. */
    val ms: Long,
    val bytes: Long,
    /** Characters that reached the draft — 0 when nothing did. Never the text. */
    val chars: Int,
    /** final | fail | cancel */
    val outcome: String,
    /** Whole-file replays spent on this take (the silent one counts). */
    val retries: Int,
    /** A reason token, or empty when the take succeeded. */
    val error: String,
) {
    companion object {
        const val OUTCOME_FINAL = "final"
        const val OUTCOME_FAIL = "fail"
        const val OUTCOME_CANCEL = "cancel"
    }
}

/**
 * The codec and the share rendering (pure, JVM-provable), mirroring
 * `notify/PushLog`: ONE TSV line per take, fixed and sanitized fields, a corrupt
 * line self-evident and dropped on the next append.
 */
object DictationLog {

    /** ST1's bound: the last 50 takes. */
    const val MAX_ENTRIES = 50

    /** The logcat tag the whole voice machine speaks under (ST4-5). */
    const val TAG = "KargaStt"

    private val TIME_ZONE: TimeZone = TimeZone.getTimeZone("UTC")

    @Synchronized
    fun formatTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TIME_ZONE }
            .format(Date(ms))

    /** No tab, newline or long run can smuggle a field; nothing here can hold a sentence. */
    fun sanitize(field: String): String =
        field.replace(Regex("[\\t\\n\\r]"), " ").trim().take(40)

    fun encode(take: DictationTake): String =
        listOf(
            take.timeMs.toString(),
            sanitize(take.id),
            take.ms.toString(),
            take.bytes.toString(),
            take.chars.toString(),
            sanitize(take.outcome),
            take.retries.toString(),
            sanitize(take.error),
        ).joinToString("\t")

    /** Null on any malformed line (wrong field count, non-numeric numbers, blank id/outcome). */
    fun decode(line: String): DictationTake? {
        val parts = line.split('\t')
        if (parts.size != 8) return null
        val time = parts[0].toLongOrNull() ?: return null
        val ms = parts[2].toLongOrNull() ?: return null
        val bytes = parts[3].toLongOrNull() ?: return null
        val chars = parts[4].toIntOrNull() ?: return null
        val retries = parts[6].toIntOrNull() ?: return null
        if (parts[1].isBlank() || parts[5].isBlank()) return null
        return DictationTake(
            timeMs = time,
            id = parts[1],
            ms = ms,
            bytes = bytes,
            chars = chars,
            outcome = parts[5],
            retries = retries,
            error = parts[7],
        )
    }

    /** One logcat line: `key=value` fields, the take id first so a take can be grepped. */
    fun line(event: String, fields: List<Pair<String, Any?>>): String =
        buildString {
            append(event)
            fields.forEach { (key, value) -> if (value != null) append(" ").append(key).append('=').append(value) }
        }

    /** Plain text, newest first — the same plain look as the push log, no new design. */
    fun formatShare(entries: List<DictationTake>): String = buildString {
        appendLine("Karga dictation log — last ${entries.size} takes, no speech text")
        appendLine("time  id  audio_ms  bytes  chars  outcome  retries  error")
        entries.asReversed().forEach {
            appendLine(
                "${formatTime(it.timeMs)}  ${it.id}  ${it.ms}  ${it.bytes}  ${it.chars}" +
                    "  ${it.outcome}  ${it.retries}  ${it.error}",
            )
        }
    }
}

interface DictationStore {
    fun read(): List<DictationTake>
    fun append(take: DictationTake)
}

/**
 * App-storage ring buffer of the last [DictationLog.MAX_ENTRIES] takes; a file, so
 * it survives process death and OEM kills. Corrupt lines are skipped on read and
 * healed away by the next append's rewrite. Synchronized: the voice machine runs
 * its endings on whichever coroutine the engine's thread woke.
 */
class FileDictationStore(private val file: File) : DictationStore {

    private val lock = Any()

    override fun read(): List<DictationTake> = synchronized(lock) { readLocked() }

    override fun append(take: DictationTake) = synchronized(lock) {
        val kept = (readLocked() + take).takeLast(DictationLog.MAX_ENTRIES)
        file.parentFile?.mkdirs()
        file.writeText(kept.joinToString("\n", postfix = "\n") { DictationLog.encode(it) })
    }

    private fun readLocked(): List<DictationTake> =
        if (file.exists()) file.readLines().mapNotNull(DictationLog::decode) else emptyList()
}
