package com.karga.android.net

import com.karga.android.contract.generated.GatewayEvents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Per-session `seq` watermark + `replay_epoch` persistence
 * (PROTOCOL.md §reconnect). Drives `session.events.since {last_seen}` on
 * resume and full re-sync when the epoch changes.
 *
 * BL-09: Hermes 1.0 counts each session's `seq` in an epoch of the session's own, and answers a replay asked without
 * it (`replay_epoch`) as truncated, with no event. So the epoch a seq counts in is kept beside it
 * ([Snapshot.sessionEpochs], [setSeq]); a seq kept by an older app has none, and is asked for without one, as before.
 */
interface WatermarkStore {

    /**
     * Current persisted state: the process epoch (null = never connected), the per-session watermarks, and for each the
     * epoch its seq counts in, where known.
     */
    suspend fun snapshot(): Snapshot

    suspend fun setEpoch(epoch: String)

    /**
     * Keeps [seq] for the session. Only moves forward — a stale replayed seq never rewinds the watermark — while the
     * seq counts in the epoch the store knows for the session. A frame that names another [epoch] starts the numbering
     * over: it replaces both, whatever its seq. A frame of a wire that stamps no epoch (null) moves the seq and leaves
     * the epoch as it is.
     */
    suspend fun setSeq(sessionId: String, seq: Long, epoch: String? = null)

    /** Forgets one session's watermark: the server no longer holds that session, so it has nothing to replay for it. */
    suspend fun removeSeq(sessionId: String)

    /** Epoch changed (backend restart): drop every watermark, keep the new epoch. */
    suspend fun clear(newEpoch: String)

    data class Snapshot(val epoch: String?, val seqs: Map<String, Long>, val sessionEpochs: Map<String, String> = emptyMap())
}

/**
 * Write-through rate for watermark persistence: delta bursts (message.delta
 * etc., coalesced ~33 ms server-side) would otherwise mean a disk write per
 * frame. Rule: non-delta events persist immediately; deltas persist at most
 * once per [INTERVAL_MS] per session.
 */
object WatermarkPolicy {

    /** Event types whose watermark is worth a disk write the moment they arrive. */
    val IMMEDIATE_TYPES: Set<String> = setOf(
        GatewayEvents.MESSAGE_COMPLETE,
        GatewayEvents.MESSAGE_INTERIM,
        GatewayEvents.TOOL_START,
        GatewayEvents.TOOL_COMPLETE,
        GatewayEvents.TODO_UPDATED,
        GatewayEvents.SESSION_TITLE,
        GatewayEvents.SESSION_USAGE,
        GatewayEvents.ERROR,
        GatewayEvents.NOTICE,
    )

    private val DELTA_TYPES: Set<String> = setOf(
        GatewayEvents.MESSAGE_DELTA,
        GatewayEvents.REASONING_DELTA,
        GatewayEvents.THINKING_DELTA,
    )

    const val INTERVAL_MS: Long = 2_000L

    fun shouldPersist(type: String, msSinceLastPersist: Long): Boolean =
        when (type) {
            in DELTA_TYPES -> msSinceLastPersist >= INTERVAL_MS
            else -> true // non-delta events always persist (includes unknown types — safe default)
        }
}

/** In-memory [WatermarkStore] — tests, and the runtime cache in front of persistence. */
class InMemoryWatermarks : WatermarkStore {

    private val mutex = Mutex()
    private var epochValue: String? = null
    private val seqsValue = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val sessionEpochsValue = MutableStateFlow<Map<String, String>>(emptyMap())

    override suspend fun snapshot(): WatermarkStore.Snapshot = mutex.withLock {
        WatermarkStore.Snapshot(epochValue, seqsValue.value.toMap(), sessionEpochsValue.value.toMap())
    }

    override suspend fun setEpoch(epoch: String) {
        mutex.withLock { epochValue = epoch }
    }

    override suspend fun setSeq(sessionId: String, seq: Long, epoch: String?) {
        mutex.withLock {
            val current = seqsValue.value
            val known = sessionEpochsValue.value[sessionId]
            if (epoch != null && epoch != known) {
                // another epoch: the numbering starts over
                seqsValue.value = current + (sessionId to seq)
                sessionEpochsValue.value = sessionEpochsValue.value + (sessionId to epoch)
            } else if ((current[sessionId] ?: Long.MIN_VALUE) < seq) {
                seqsValue.value = current + (sessionId to seq)
            }
        }
    }

    override suspend fun removeSeq(sessionId: String) {
        mutex.withLock {
            seqsValue.value = seqsValue.value - sessionId
            sessionEpochsValue.value = sessionEpochsValue.value - sessionId
        }
    }

    override suspend fun clear(newEpoch: String) {
        mutex.withLock {
            epochValue = newEpoch
            seqsValue.value = emptyMap()
            sessionEpochsValue.value = emptyMap()
        }
    }
}

/**
 * Re-sync decision on `gateway.ready` (PROTOCOL.md §reconnect):
 *
 * - never connected (no stored epoch) → [FRESH]: nothing to replay.
 * - same epoch → [REPLAY]: `session.events.since` per watermarked session.
 * - epoch changed (backend restart) → [FULL]: watermarks reset, sessions
 *   re-synced from scratch by the session layer.
 */
object ResyncPolicy {

    sealed interface Plan {
        data object FRESH : Plan
        data object REPLAY : Plan
        data object FULL : Plan
    }

    fun decide(storedEpoch: String?, currentEpoch: String): Plan = when (storedEpoch) {
        null -> Plan.FRESH
        currentEpoch -> Plan.REPLAY
        else -> Plan.FULL
    }
}
