package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * N16 P3b (R4e C7) — a broken device key must surface as a Failure event the
 * loop can classify (HALT "device key unavailable"), never an uncaught
 * exception on the OkHttp callback thread (= process death, journal-silent).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OkHttpTransportBrokenKeyTest {
    /** Succeeds instantly with a nonce — the throw happens at header signing. */
    private val instantFetcher = ChallengeFetcher { _, onResult -> onResult(Result.success("nonce-123")) }

    @Test
    fun `a throwing signer emits a device key failure instead of crashing the callback`() =
        runTest {
            val transport =
                OkHttpTransport(
                    config = ConnectionConfig(host = "100.64.0.25"),
                    key = BrokenDeviceKey(IOException("keystore gone")),
                    fetchChallenge = instantFetcher,
                )
            val seen = mutableListOf<TransportEvent>()
            val collector = backgroundScope.launch { transport.events.collect { seen += it } }
            try {
                runCurrent()
                transport.connect() // was: uncaught DeviceKeyUnavailableException on the callback thread
                runCurrent()
                val failure = seen.filterIsInstance<TransportEvent.Failure>().firstOrNull()
                assertTrue("the failure reached the event flow: $seen", failure != null)
                assertTrue(
                    "classified as the typed key failure (→ HALT), got ${failure?.cause?.javaClass}",
                    failure?.cause is DeviceKeyUnavailableException,
                )
            } finally {
                collector.cancel()
                transport.disconnect()
            }
        }

    @Test
    fun `a live subscriber never misses the failure`() =
        runTest {
            val transport =
                OkHttpTransport(
                    config = ConnectionConfig(host = "100.64.0.25"),
                    key = BrokenDeviceKey(IOException("keystore gone")),
                    fetchChallenge = instantFetcher,
                )
            try {
                // the flow is replay-0 by design; the loop subscribes at start —
                // the contract the real consumer relies on is that a LIVE
                // subscriber sees the failure, every time it attempts.
                val seen = mutableListOf<TransportEvent>()
                val collector = backgroundScope.launch { transport.events.collect { seen += it } }
                runCurrent()
                transport.connect()
                runCurrent()
                assertTrue(seen.filterIsInstance<TransportEvent.Failure>().isNotEmpty())
                collector.cancel()
            } finally {
                transport.disconnect()
            }
        }
}
