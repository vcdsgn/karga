package com.karga.android.notify.inbox

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Client fixture model, not a wire contract. No message previews or executable prompt content. */
internal data class NoticeScope(val server: String, val profile: String)
internal enum class NoticeKind { Attention, Completion }
internal data class Notice(val id: String, val kind: NoticeKind, val expiresAt: Long? = null)
internal data class NoticeCursor(val epoch: String, val sequence: Long)

internal data class NoticeProjection(
    val scope: NoticeScope,
    val cursor: NoticeCursor? = null,
    val pending: Map<String, Notice> = emptyMap(),
) {
    /** Call only for a fresh, authenticated snapshot for this scope. */
    fun snapshot(batchScope: NoticeScope, next: NoticeCursor, notices: List<Notice>): NoticeProjection {
        require(batchScope == scope)
        if (cursor?.epoch == next.epoch && next.sequence < cursor.sequence) return this
        return copy(cursor = next, pending = notices.associateBy(Notice::id))
    }

    /** Null means replay cannot bridge the gap: fetch a snapshot, don't advance the cursor. */
    fun replay(
        batchScope: NoticeScope,
        after: NoticeCursor,
        through: NoticeCursor,
        upserts: List<Notice>,
        resolved: Set<String>,
    ): NoticeProjection? {
        require(batchScope == scope)
        require(after.epoch == through.epoch && through.sequence > after.sequence)
        val current = cursor ?: return null
        if (through.epoch == current.epoch && through.sequence <= current.sequence) return this
        if (after != current) return null
        return copy(cursor = through, pending = (pending + upserts.associateBy(Notice::id)) - resolved)
    }

    fun visible(now: Long, inView: String? = null): Map<String, NoticeKind> = pending.values
        .filter { it.id != inView && (it.expiresAt == null || it.expiresAt > now) }
        .associate { it.id to it.kind }
}

internal data class NoticeSnapshot(val scope: NoticeScope, val cursor: NoticeCursor, val pending: List<Notice>)
internal data class NoticeReplay(
    val scope: NoticeScope,
    val after: NoticeCursor,
    val through: NoticeCursor,
    val upserts: List<Notice> = emptyList(),
    val resolved: Set<String> = emptySet(),
)

/** In-process fixture boundary. A missing replay requests snapshot recovery. */
internal interface NoticeFeed {
    suspend fun snapshot(scope: NoticeScope): NoticeSnapshot
    suspend fun replay(scope: NoticeScope, after: NoticeCursor): NoticeReplay?
}

/** Serializes one scope's updates. Storage, wake registration and Android posting are not wired here. */
internal class NoticeSync(private val scope: NoticeScope, private val feed: NoticeFeed) {
    private val mutex = Mutex()
    private var projection = NoticeProjection(scope)

    suspend fun sync(): NoticeProjection = mutex.withLock {
        val replay = projection.cursor?.let { feed.replay(scope, it) }
        projection = replay?.let {
            projection.replay(it.scope, it.after, it.through, it.upserts, it.resolved)
        } ?: feed.snapshot(scope).let { projection.snapshot(it.scope, it.cursor, it.pending) }
        projection
    }
}

/** The reconciler compares trusted state with the platform's currently posted identities. */
internal data class NoticeKey(val scope: NoticeScope, val id: String)
internal data class NoticeChanges(val upsert: Map<NoticeKey, NoticeKind>, val cancel: Set<NoticeKey>)

internal fun NoticeProjection.reconcile(
    posted: Map<NoticeKey, NoticeKind>,
    now: Long,
    inView: String? = null,
): NoticeChanges {
    val desired = visible(now, inView).mapKeys { (id, _) -> NoticeKey(scope, id) }
    return NoticeChanges(
        upsert = desired.filter { (key, kind) -> posted[key] != kind },
        cancel = posted.keys.filterTo(mutableSetOf()) { it.scope == scope && it !in desired },
    )
}
