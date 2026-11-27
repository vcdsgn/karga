package com.karga.android.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * FX1-6 (AUD1 F8): Keystore init off the app's critical paths.
 *
 * [com.karga.android.ClientRuntime]'s constructor used to run
 * AndroidKeyStore key generation synchronously on main during
 * Application.onCreate — every cold start paid it before the first frame.
 * This source launches the init chain on [Dispatchers.Default] and LATCHES:
 *
 *  - the transport threads (challenge sign, ws handshake) block only when
 *    they genuinely race the init;
 *  - the pairing/settings reads (surfaces that only exist after start-up)
 *    find it complete;
 *  - a failed init resolves the latch to the stage outcome, preserving
 *    [BrokenDeviceKey] semantics end-to-end (HALT verdict, diagnostics).
 */
class AsyncDeviceKeySource(
    private val init: () -> DeviceKeyChain.Outcome,
    scope: CoroutineScope,
    /** FX1-6 follow-up: injectable so tests run the init on the test
     *  scheduler — a real `Dispatchers.Default` thread races the test's
     *  assertions (observed flake at 0bca020). Production keeps the
     *  default: the chain runs off the constructor's thread. */
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
) : DeviceKeySigner {

    private val outcome = CompletableDeferred<DeviceKeyChain.Outcome>()

    init {
        scope.launch(ioDispatcher) {
            outcome.complete(
                try {
                    init()
                } catch (t: Throwable) {
                    if (t is kotlin.coroutines.cancellation.CancellationException) throw t
                    DeviceKeyChain.Outcome(
                        key = null,
                        stage = null,
                        failures = listOf(KeyInitFailure("unknown", t)),
                        sealed = false,
                    )
                },
            )
        }
    }

    /** Thread-blocking latch — call only from background threads or after start-up. */
    fun awaitOutcome(): DeviceKeyChain.Outcome =
        if (outcome.isCompleted) outcome.getCompleted() else runBlocking { outcome.await() }

    private fun signer(): DeviceKeySigner =
        awaitOutcome().key ?: com.karga.android.net.BrokenDeviceKey(awaitOutcome().failures)

    override val publicKeyBase64: String
        get() = signer().publicKeyBase64

    override fun sign(data: ByteArray): ByteArray = signer().sign(data)
}
