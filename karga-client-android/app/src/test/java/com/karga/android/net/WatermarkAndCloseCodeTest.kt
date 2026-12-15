package com.karga.android.net

import com.karga.android.contract.generated.GatewayEvents
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Close-code decision table (sidecar/README.md B4) + watermark store +
 * re-sync decision table (same epoch / changed epoch / never connected).
 */
class CloseCodesTest {

    @Test
    fun `1011 upstream unavailable retries immediately`() {
        assertEquals(CloseCodes.Action.RETRY_NOW, CloseCodes.onClosed(1011, "upstream unavailable").action)
        assertEquals(CloseCodes.Action.RETRY_NOW, CloseCodes.onClosed(1011, "upstream lost").action)
    }

    @Test
    fun `sidecar 1001 family retries with backoff`() {
        for (reason in listOf("idle timeout", "connection ended", "sidecar shutting down")) {
            assertEquals(CloseCodes.Action.RETRY_BACKOFF, CloseCodes.onClosed(1001, reason).action)
        }
    }

    @Test
    fun `normal and unknown closes retry with backoff`() {
        assertEquals(CloseCodes.Action.RETRY_BACKOFF, CloseCodes.onClosed(1000, "client shutdown").action)
        assertEquals(CloseCodes.Action.RETRY_BACKOFF, CloseCodes.onClosed(4999, "weird").action)
        assertEquals(CloseCodes.Action.RETRY_BACKOFF, CloseCodes.onClosed(-1, "").action)
    }

    @Test
    fun `dashboard gates 4401 and 4403 halt as config errors`() {
        assertEquals(CloseCodes.Action.HALT, CloseCodes.onClosed(4401, "auth").action)
        assertEquals(CloseCodes.Action.HALT, CloseCodes.onClosed(4403, "chat disabled").action)
    }

    @Test
    fun `pairing rejection and device key failure halt`() {
        assertEquals(CloseCodes.Action.HALT, CloseCodes.onFailure(PairingRejectedException("401")).action)
        assertEquals(CloseCodes.Action.HALT, CloseCodes.onFailure(DeviceKeyUnavailableException()).action)
        assertEquals(
            CloseCodes.Action.HALT,
            CloseCodes.onFailure(RuntimeException("x"), httpCode = 401).action,
        )
    }

    @Test
    fun `rate limits and generic io failures retry`() {
        assertEquals(CloseCodes.Action.RETRY_BACKOFF, CloseCodes.onFailure(ChallengeRateLimitedException("429")).action)
        assertEquals(CloseCodes.Action.RETRY_BACKOFF, CloseCodes.onFailure(java.io.IOException("reset")).action)
        assertEquals(
            CloseCodes.Action.RETRY_BACKOFF,
            CloseCodes.onFailure(OkHttpTransport.UpgradeFailedException(RuntimeException("t"), 429)).action,
        )
    }
}

/** Watermark store semantics + the re-sync decision table. */
class WatermarkResyncTest {

    @Test
    fun `resync decision table`() {
        // never connected
        assertEquals(ResyncPolicy.Plan.FRESH, ResyncPolicy.decide(null, "e1"))
        // same epoch → incremental replay
        assertEquals(ResyncPolicy.Plan.REPLAY, ResyncPolicy.decide("e1", "e1"))
        // changed epoch → full re-sync
        assertEquals(ResyncPolicy.Plan.FULL, ResyncPolicy.decide("e0", "e1"))
    }

    @Test
    fun `watermarks only move forward`() = runBlocking {
        val store = InMemoryWatermarks()
        store.setSeq("s1", 10)
        store.setSeq("s1", 7) // stale replay
        store.setSeq("s1", 11)
        assertEquals(mapOf("s1" to 11L), store.snapshot().seqs)
    }

    /** karga-dev #26: a session the server no longer holds loses its watermark; the others and the epoch stay. */
    @Test
    fun `one session's watermark is forgotten alone`() = runBlocking {
        val store = InMemoryWatermarks()
        store.setEpoch("e1")
        store.setSeq("s1", 10)
        store.setSeq("s2", 3)
        store.removeSeq("s1")
        store.removeSeq("never-there")
        val snapshot = store.snapshot()
        assertEquals("e1", snapshot.epoch)
        assertEquals(mapOf("s2" to 3L), snapshot.seqs)
        // and events of that session watermarks it anew, from the start
        store.setSeq("s1", 1)
        assertEquals(mapOf("s2" to 3L, "s1" to 1L), store.snapshot().seqs)
    }

    @Test
    fun `epoch change clears every session watermark`() = runBlocking {
        val store = InMemoryWatermarks()
        store.setEpoch("e0")
        store.setSeq("s1", 10)
        store.setSeq("s2", 3)
        store.clear("e1")
        val snapshot = store.snapshot()
        assertEquals("e1", snapshot.epoch)
        assertTrue(snapshot.seqs.isEmpty())
    }

    @Test
    fun `snapshot with no history reads as never connected`() = runBlocking {
        val snapshot = InMemoryWatermarks().snapshot()
        assertNull(snapshot.epoch)
        assertTrue(snapshot.seqs.isEmpty())
    }

    @Test
    fun `delta writes throttle, everything else persists immediately`() {
        // fresh session: first delta persists because elapsed is huge
        assertTrue(WatermarkPolicy.shouldPersist(GatewayEvents.MESSAGE_DELTA, msSinceLastPersist = 999_999))
        // burst within the window: throttled
        assertFalse(WatermarkPolicy.shouldPersist(GatewayEvents.MESSAGE_DELTA, 0))
        assertFalse(WatermarkPolicy.shouldPersist(GatewayEvents.REASONING_DELTA, 1_999))
        // window elapsed: persists
        assertTrue(WatermarkPolicy.shouldPersist(GatewayEvents.THINKING_DELTA, 2_000))
        // non-deltas always persist
        assertTrue(WatermarkPolicy.shouldPersist(GatewayEvents.MESSAGE_COMPLETE, 0))
        assertTrue(WatermarkPolicy.shouldPersist(GatewayEvents.TOOL_COMPLETE, 0))
        // unknown future types: safe default persists
        assertTrue(WatermarkPolicy.shouldPersist("some.future.event", 0))
    }
}
