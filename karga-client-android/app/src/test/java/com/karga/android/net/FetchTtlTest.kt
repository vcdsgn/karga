package com.karga.android.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FX1-4 (AUD1 F5): TTL gate for connect-time REST pulls. Stop-notice (and
 * any string that cannot change server-side between reconnects) refetches
 * at most once per window — a reconnecting day (41 sessions in the journal,
 * each previously paying challenge+GET) stops draining the sidecar's
 * challenge bucket for unchanged payloads.
 */
class FetchTtlTest {
    private var clock = 0L
    private val ttl = FetchTtl(ttlMs = 5 * 60_000L, now = { clock })

    @Test
    fun `the first fetch always goes out`() {
        assertTrue(ttl.shouldFetch())
    }

    @Test
    fun `a successful fetch closes the window`() {
        ttl.markFetched()
        clock = 4 * 60_000L
        assertFalse("fresh success serves as-is", ttl.shouldFetch())
    }

    @Test
    fun `the window reopens past the ttl`() {
        ttl.markFetched()
        clock = 5 * 60_000L + 1
        assertTrue("past the ttl it fetches again", ttl.shouldFetch())
    }

    @Test
    fun `a fetch that never succeeded never closes the window`() {
        clock = 60_000L // an Online tick after a failed fetch — retry allowed
        assertTrue(ttl.shouldFetch())
    }
}
