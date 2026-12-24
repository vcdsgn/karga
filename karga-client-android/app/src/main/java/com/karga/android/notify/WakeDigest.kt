package com.karga.android.notify

import android.content.Context
import com.karga.android.contract.generated.SessionListRow
import com.karga.android.contract.generated.TranscriptMessage
import kotlinx.coroutines.runBlocking

/**
 * N14.2: one chat the wake found news in — a `session.list` row whose
 * message count grew past the stored high-water mark (or a session the
 * app had never seen, with messages in it).
 */
data class WakeSessionNews(
    val storedId: String,
    /** How many rows the transcript grew by (never seen ⇒ all of them). */
    val newMessages: Long,
    val knownBefore: Boolean,
    val startedAt: Double,
    val source: String,
)

/** N14.3: growth the digest saw but will not notify — always with the reason. */
data class WakeSkip(val storedId: String, val reason: String, val kind: WakeSkipKind)

/** Why a chat the wake looked at was not notified. */
enum class WakeSkipKind {
    /** N14.3: growth from another platform, heard there already. */
    OTHER_PLATFORM,
    /** D4: the bot is muted on this phone. */
    MUTED,
    /** The chat grew but has no assistant reply to announce. */
    NO_REPLY,
}

/** N14.2/N14.3: the digest's answer — what to notify, what was skipped and why. */
data class WakeDigestResult(val news: List<WakeSessionNews>, val skipped: List<WakeSkip>)

/**
 * N14.2 — the wake digest (pure, JVM-provable): compare `session.list`
 * rows with the stored per-session high-water marks and answer "what is
 * new since the last wake".
 *
 * Rules:
 *  - a NEVER-SEEN session with messages is news (a brand-new chat nobody has
 *    opened yet — the R4f live finding: a session titled "Push test 5" got the
 *    generic notice because nothing knew the session existed).
 *  - a KNOWN session is news when its `message_count` grew; the delta is
 *    informational (the wake fetches the tail to see whether there is a reply).
 *  - the very FIRST wake (no marks at all) adopts the baseline silently —
 *    a fresh install must not burst notifications for every old chat.
 *  - a zero-message session is never news.
 *  - newest chat first, capped at [MAX_CHATS_PER_WAKE] — one bounded
 *    batch of resumes per wake.
 *
 * Marks are `message_count`, not per-row ids: the count is stable under
 * `session.list` while rows shift; a compaction that shrinks a count is
 * adopted (the observed count is the source of truth).
 */
object WakeDigest {

    /** One bounded batch: the newest chats, never the whole history. */
    const val MAX_CHATS_PER_WAKE = 5

    /** The app's own chats on the wire (`session.list` `source` value). */
    const val CLIENT_SOURCE = "karga"

    /**
     * N14.3 (V's 8 Oct decision): until Telegram is retired, wakes notify
     * `source=karga` chats ONLY — Telegram/CLI chats already reach V there;
     * double notifications are noise. THE single switch: flip to true the day
     * Telegram goes. Foreign growth always advances its mark either way, so
     * the flip never releases a burst of old chats.
     */
    const val notifyForeignSources: Boolean = false

    fun changed(
        marks: Map<String, Long>,
        rows: List<SessionListRow>,
        foreignSources: Boolean = notifyForeignSources,
    ): WakeDigestResult {
        if (marks.isEmpty()) return WakeDigestResult(emptyList(), emptyList()) // first wake: baseline adoption
        val news = mutableListOf<WakeSessionNews>()
        val skipped = mutableListOf<WakeSkip>()
        for (row in rows) {
            val known = marks[row.id]
            val grew = when {
                known == null && row.messageCount > 0 -> true
                known != null && row.messageCount > known -> true
                else -> false
            }
            if (!grew) continue
            if (!foreignSources && row.source != CLIENT_SOURCE) {
                skipped += WakeSkip(row.id, "source=${row.source} (notifyForeignSources=false)", WakeSkipKind.OTHER_PLATFORM)
                continue
            }
            news += WakeSessionNews(
                storedId = row.id,
                newMessages = if (known == null) row.messageCount else row.messageCount - known,
                knownBefore = known != null,
                // no pinned Hermes requires them of a row (BL-41): a row without them counts as unread
                startedAt = row.startedAt ?: 0.0,
                source = row.source ?: "",
            )
        }
        return WakeDigestResult(news.sortedByDescending { it.startedAt }.take(MAX_CHATS_PER_WAKE), skipped)
    }

    /**
     * The growth of a wake was the cron lane's: Bot Chat grew and it is among the skipped rows (the lane is
     * excluded from the news, E1). The cron watch decides inside the wake's window whether a notification is
     * posted — it holds a still-running turn's — so nothing was shown yet, and the wake is not served here.
     */
    fun cronGrew(skipped: List<WakeSkip>, cronStoredId: String?, cronTitleIds: Set<String>): Boolean =
        skipped.any { it.storedId == cronStoredId || it.storedId in cronTitleIds }

    /**
     * BL-15: whether a wake was served — its must-post guarantee stands down (§5b) — from what the digest found:
     * [notified], the chats whose notice went out (now, or already by the socket's replay), and [skipped], every other
     * chat it looked at. Anything notified serves it. With nothing notified, the skips serve it only when every one was
     * a choice: growth from another platform (N14.3), or a muted bot's (D4: the mute is silent; it never becomes the
     * vaguer generic notice). The cron lane's growth does not ([cronGrew]: its watch decides inside the window), nor
     * does a chat without a reply to announce, alone or beside a muted one, nor a wake that found nothing at all (V4).
     */
    fun served(notified: List<String>, skipped: List<WakeSkip>, cronStoredId: String?, cronTitleIds: Set<String>): Boolean {
        if (notified.isNotEmpty()) return true
        if (cronGrew(skipped, cronStoredId, cronTitleIds)) return false
        if (skipped.any { it.kind == WakeSkipKind.NO_REPLY }) return false
        return skipped.isNotEmpty()
    }

    /**
     * N14.3: whether the fetched tail has a reply to announce — its LATEST non-blank assistant row. Null = skip the
     * chat (push-log says why): never a literal placeholder like "Message". The text itself is never shown.
     */
    fun replyOf(messages: List<TranscriptMessage>): String? =
        messages.asReversed().firstNotNullOfOrNull { row ->
            com.karga.android.ui.chat.rowText(row)?.takeIf { row.role == "assistant" && it.isNotBlank() }
        }
}

/** N14.2: the per-session high-water marks (`message_count` per stored id). */
interface WakeMarksStore {
    suspend fun snapshot(): Map<String, Long>
    suspend fun setAll(marks: Map<String, Long>)
}

/** In-memory [WakeMarksStore] — tests and previews. */
class MemoryWakeMarksStore : WakeMarksStore {
    private val marks = mutableMapOf<String, Long>()
    override suspend fun snapshot(): Map<String, Long> = marks.toMap()
    override suspend fun setAll(marks: Map<String, Long>) {
        this.marks.putAll(marks)
    }
}

/** Test seam: the runtime calls suspend APIs from coroutines. */
fun WakeMarksStore.snapshotBlocking(): Map<String, Long> = runBlocking { snapshot() }

/** Test seam: see [snapshotBlocking]. */
fun WakeMarksStore.setAllBlocking(marks: Map<String, Long>) = runBlocking { setAll(marks) }

/**
 * SharedPreferences-backed [WakeMarksStore] — the wake marks must survive
 * process death like the push log (the next wake must not re-notify).
 * One string key per session (`mark.<storedId>`); [setAll] is the wake's
 * single adopt point.
 */
class SharedPrefsWakeMarksStore(context: Context) : WakeMarksStore {

    private val prefs = context.applicationContext.getSharedPreferences("notification_cursors", Context.MODE_PRIVATE)

    override suspend fun snapshot(): Map<String, Long> =
        prefs.all.entries
            .filter { it.key.startsWith(PREFIX) }
            .mapNotNull { (k, v) -> (v as? String)?.toLongOrNull()?.let { k.removePrefix(PREFIX) to it } }
            .toMap()

    override suspend fun setAll(marks: Map<String, Long>) {
        prefs.edit().apply { marks.forEach { (id, count) -> putString(PREFIX + id, count.toString()) } }.apply()
    }

    private companion object { const val PREFIX = "mark." }
}
