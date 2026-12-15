package com.karga.android.net

import com.karga.android.contract.generated.GatewayEvents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Per-session `seq` watermark + `replay_epoch` persistence
 * (PROTOCOL.md §reconnect). Drives `session.events.since {last_seen}` on
 * resume and full re-sync when the epoch changes.
 */
interface WatermarkStore {

    /** Current persisted state: epoch (null = never connected) + per-session watermarks. */
    suspend fun snapshot(): Snapshot

    suspend fun setEpoch(epoch: String)

    /** Only moves forward — a stale replayed seq never rewinds the watermark. */
    suspend fun setSeq(sessionId: String, seq: Long)

    /** Forgets one session's watermark: the server no longer holds that session, so it has nothing to replay for it. */
    suspend fun removeSeq(sessionId: String)

    /** Epoch changed (backend restart): drop every watermark, keep the new epoch. */
    suspend fun clear(newEpoch: String)

    data class Snapshot(val epoch: String?, val seqs: Map<String, Long>)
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

    override suspend fun snapshot(): WatermarkStore.Snapshot = mutex.withLock {
        WatermarkStore.Snapshot(epochValue, seqsValue.value.toMap())
    }

    override suspend fun setEpoch(epoch: String) {
        mutex.withLock { epochValue = epoch }
    }

    override suspend fun setSeq(sessionId: String, seq: Long) {
        mutex.withLock {
            val current = seqsValue.value
            if ((current[sessionId] ?: Long.MIN_VALUE) < seq) {
                seqsValue.value = current + (sessionId to seq)
            }
        }
    }

    override suspend fun removeSeq(sessionId: String) {
        mutex.withLock { seqsValue.value = seqsValue.value - sessionId }
    }

    override suspend fun clear(newEpoch: String) {
        mutex.withLock {
            epochValue = newEpoch
            seqsValue.value = emptyMap()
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
