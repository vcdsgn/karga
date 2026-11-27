package com.karga.android.notify

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * N14.1 (R4f §5): one content-free wake event — what happened, when, why.
 * No message content, no tokens, no payloads: the doorbell is one byte of
 * meaning, and its log is too.
 */
data class PushLogEntry(
    val timeMs: Long,
    /** DOORBELL | FALLBACK | SERVICE_RESTART | MEDIA_CLAIM | MEDIA_FETCH | MEDIA_INSTALL (N18-C media record). */
    val trigger: String,
    /** opened | ignored | fgs-rejected | no-config — or a media status: ok | rejected | unavailable | refused | failed | install-launched | grant-screen | launch-failed. */
    val outcome: String,
    /** The Ignored/early-return reason, human-readable (N14.1: every wake-path exit is logged). */
    val reason: String,
)

/**
 * The push-log codec and ring semantics (pure, JVM-provable). File format:
 * ONE TSV line per event — `timeMs\ttrigger\toutcome\treason` — because the
 * fields are fixed and sanitized, TSV needs no escaping machinery and a
 * truncated/corrupt line is self-evident (dropped on the next append).
 */
object PushLog {

    /** R4f §5: the last ~50 wake events. */
    const val MAX_ENTRIES = 50

    /** Share/copy renders UTC ISO-8601; SimpleDateFormat isn't thread-safe → synchronized. */
    private val TIME_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
    private val TIME_ZONE = TimeZone.getTimeZone("UTC")

    @Synchronized
    fun formatTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TIME_ZONE }
            .format(Date(ms))

    /** A reason is one line, capped — no tabs/newlines can smuggle extra fields. */
    fun sanitize(reason: String): String = reason.replace(Regex("[\\t\\n\\r]"), " ").trim().take(200)

    fun encode(entry: PushLogEntry): String =
        listOf(entry.timeMs.toString(), entry.trigger, entry.outcome, sanitize(entry.reason))
            .joinToString("\t")

    /** Null on any malformed line (wrong field count, non-numeric time, blank trigger/outcome). */
    fun decode(line: String): PushLogEntry? {
        val parts = line.split('\t')
        if (parts.size != 4) return null
        val time = parts[0].toLongOrNull() ?: return null
        if (parts[1].isBlank() || parts[2].isBlank()) return null
        return PushLogEntry(time, parts[1], parts[2], parts[3])
    }

    /** Plain text, newest first — one line per event under a content-free header. */
    fun formatShare(entries: List<PushLogEntry>): String = buildString {
        appendLine("Karga push log — last ${entries.size} events, no message content")
        entries.asReversed().forEach {
            appendLine("${formatTime(it.timeMs)}  ${it.trigger}  ${it.outcome}  ${it.reason}")
        }
    }
}

interface PushLogStore {
    fun read(): List<PushLogEntry>
    fun append(entry: PushLogEntry)
}

/**
 * App-storage-backed ring buffer ([PushLog.MAX_ENTRIES]); survives process
 * death, OEM kills and reboots (a file, not memory). Corrupt lines are
 * skipped on read and healed away by the next append's rewrite. Synchronized:
 * FCM main-thread callbacks and runtime coroutines share one instance.
 */
class FilePushLogStore(private val file: File) : PushLogStore {

    private val lock = Any()

    override fun read(): List<PushLogEntry> = synchronized(lock) { readLocked() }

    override fun append(entry: PushLogEntry) = synchronized(lock) {
        val kept = (readLocked() + entry).takeLast(PushLog.MAX_ENTRIES)
        file.parentFile?.mkdirs()
        file.writeText(kept.joinToString("\n", postfix = "\n") { PushLog.encode(it) })
    }

    private fun readLocked(): List<PushLogEntry> =
        if (file.exists()) file.readLines().mapNotNull(PushLog::decode) else emptyList()
}
