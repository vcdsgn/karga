package com.karga.android

import com.karga.android.net.ConnectionConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * N16 P3 (R4e C2) — the client starts as soon as the config store yields a
 * usable config, with NO composition involved. This seam is what
 * KargaApplication.onCreate collects; a sticky-restarted FGS process (and
 * an N14 push-woken one) gets a live client from it alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LaunchClientWhenConfiguredTest {
    @Test
    fun `config emission starts the client - no composition`() =
        runTest {
            val store = MutableStateFlow<ConnectionConfig?>(null)
            val applied = mutableListOf<ConnectionConfig>()
            val job = backgroundScope.launch { launchClientWhenConfigured(store, apply = { applied += it }) }
            try {
                runCurrent()
                assertEquals("nothing applied while unpaired", 0, applied.size)

                store.value = ConnectionConfig() // host blank = still not configured
                runCurrent()
                assertEquals("an unconfigured value never starts a client", 0, applied.size)

                val config = ConnectionConfig(host = "100.64.0.25", port = 8904)
                store.value = config
                runCurrent()
                assertEquals("the usable config starts the client at once", listOf(config), applied)
            } finally {
                job.cancel()
            }
        }

    /** N14 (R4c §1 row 2): a backgrounded idle process parks — only foreground or a wake opens the gate. */
    @Test
    fun `the N14 gate holds the client back while backgrounded idle`() =
        runTest {
            val config = ConnectionConfig(host = "100.64.0.25", port = 8904)
            val store = MutableStateFlow<ConnectionConfig?>(config)
            val applied = mutableListOf<ConnectionConfig>()
            var wanted = false
            val job = backgroundScope.launch {
                launchClientWhenConfigured(store, { applied += it }) { wanted }
            }
            try {
                runCurrent()
                assertEquals("background idle: parked, no client", 0, applied.size)

                wanted = true // foreground gained, or a wake's fetch window opened
                store.value = config.copy(port = 8905)
                runCurrent()
                assertEquals("the gate open — the client starts", 1, applied.size)
            } finally {
                job.cancel()
            }
        }
}
