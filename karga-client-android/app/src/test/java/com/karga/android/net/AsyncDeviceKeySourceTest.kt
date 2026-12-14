package com.karga.android.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * FX1-6 (AUD1 F8): Keystore init must never run on the constructor's
 * thread — Application.onCreate pays nothing; the chain runs on the
 * background dispatcher and callers latch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AsyncDeviceKeySourceTest {

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeKey(override val publicKeyBase64: String = "pub-1") : DeviceKeySigner {
        override fun sign(data: ByteArray): ByteArray = data.reversedArray()
    }

    @Test
    fun `construction performs no init - the dispatcher does`() = runTest(dispatcher) {
        var calls = 0
        val source = AsyncDeviceKeySource({ calls++; DeviceKeyChain.Outcome(FakeKey(), "sealed", emptyList(), true) }, scope, ioDispatcher = dispatcher)
        assertEquals("no Keystore work on the calling thread", 0, calls)

        scope.advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals("pub-1", source.awaitOutcome().key?.publicKeyBase64)
    }

    @Test
    fun `sign and publicKey forward through the latch`() = runTest(dispatcher) {
        val source = AsyncDeviceKeySource({ DeviceKeyChain.Outcome(FakeKey(), "sealed", emptyList(), true) }, scope, ioDispatcher = dispatcher)
        scope.advanceUntilIdle()
        assertEquals("pub-1", source.publicKeyBase64)
        assertTrue(source.sign(byteArrayOf(1, 2, 3)).contentEquals(byteArrayOf(3, 2, 1)))
    }

    @Test
    fun `a failed chain preserves BrokenDeviceKey semantics`() = runTest(dispatcher) {
        val failures = listOf(KeyInitFailure("keystore-aes", IllegalStateException("no keystore")))
        val source = AsyncDeviceKeySource({ DeviceKeyChain.Outcome(null, null, failures, false) }, scope, ioDispatcher = dispatcher)
        scope.advanceUntilIdle()

        val outcome = source.awaitOutcome()
        assertEquals(null, outcome.key)
        assertEquals("keystore-aes", source.awaitOutcome().failures.first().layer)
        assertThrows(DeviceKeyUnavailableException::class.java) { source.sign(ByteArray(8)) }
    }

    @Test
    fun `an init crash resolves to an outcome instead of a stuck latch`() = runTest(dispatcher) {
        val source = AsyncDeviceKeySource({ throw RuntimeException("keystore daemon died") }, scope, ioDispatcher = dispatcher)
        scope.advanceUntilIdle()

        val outcome = source.awaitOutcome()
        assertEquals(null, outcome.key)
        assertEquals(1, outcome.failures.size)
        assertTrue(outcome.failures.first().describe().contains("keystore daemon died"))
    }
}
