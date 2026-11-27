package com.karga.android.net

/**
 * Degraded [DeviceKeySigner] used when the real key could not be created
 * (A10): key init happens during Application.onCreate — ANY provider /
 * Keystore / OEM quirk there is an instant crash loop, so failures are
 * captured instead. The public key reads blank (pairing screen shows an
 * error line) and every signing attempt throws the typed
 * [DeviceKeyUnavailableException], which the transport maps to a
 * non-retryable config error — the app starts, shows ERROR, and can be
 * reconfigured instead of boot-looping.
 */
class BrokenDeviceKey(failures: List<KeyInitFailure>) : DeviceKeySigner {

    val failureLines: List<String> = failures.map { it.describe() }

    private val failure: DeviceKeyUnavailableException =
        DeviceKeyUnavailableException(failures.firstOrNull()?.cause)

    constructor(cause: Throwable) : this(listOf(KeyInitFailure("guard", cause)))

    override val publicKeyBase64: String get() = ""

    override fun sign(data: ByteArray): ByteArray = throw failure
}

/**
 * Wraps device-key construction so it can never take the process down
 * (A10). Pure — JVM-testable with failing factories.
 */
object DeviceKeyGuard {

    fun safeCreate(create: () -> DeviceKeySigner): DeviceKeySigner =
        try {
            create()
        } catch (e: DeviceKeyUnavailableException) {
            BrokenDeviceKey(e)
        } catch (e: Exception) {
            BrokenDeviceKey(e)
        }
}
