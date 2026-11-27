package com.karga.android.net

/**
 * One stage failure, tagged with the layer that threw (A11):
 * `ed25519-generate` / `keystore-aes` / `seal` / `load` / `plain-load` /
 * `plain-write` / `sign-engine` — surfaced to the pairing screen and
 * logcat so device-only key-init breakage is diagnosable.
 */
data class KeyInitFailure(val layer: String, val cause: Throwable) {
    /** "layer: ExceptionClass: message" — the debug-build display form. */
    fun describe(): String = "$layer: ${cause.javaClass.simpleName}: ${cause.message}"
}

/** A fallback-chain stage: named attempt producing a working signer or throwing. */
class DeviceKeyStage(val name: String, val attempt: () -> DeviceKeySigner)

/**
 * Pure device-key init chain (A11): stages run in order, the first success
 * wins, every failure is recorded with its layer. JVM-testable — the
 * Android stage assembly lives in [AndroidDeviceKey].
 */
object DeviceKeyChain {

    data class Outcome(
        val key: DeviceKeySigner?,
        val stage: String?,
        val failures: List<KeyInitFailure>,
        /** Sealed = private key never on disk in the clear (preferred stage). */
        val sealed: Boolean,
    )

    fun run(stages: List<DeviceKeyStage>, sealedStages: Set<String> = setOf("sealed")): Outcome {
        val failures = mutableListOf<KeyInitFailure>()
        for (stage in stages) {
            try {
                val key = stage.attempt()
                return Outcome(key = key, stage = stage.name, failures = failures, sealed = stage.name in sealedStages)
            } catch (t: Throwable) {
                if (t is kotlin.coroutines.cancellation.CancellationException) throw t
                val failure = (t as? LayeredException)?.let { KeyInitFailure(it.layer, it.cause ?: it) }
                    ?: KeyInitFailure("unknown", t)
                failures += failure
            }
        }
        return Outcome(key = null, stage = null, failures = failures, sealed = false)
    }

    /** Thrown by stage internals to tag the exact layer that broke. */
    class LayeredException(val layer: String, cause: Throwable) : RuntimeException("layer $layer failed", cause)
}

/**
 * UI-facing summary of key init (A11): what to show on the pairing screen
 * and what V reads back from a bug report.
 */
data class DeviceKeyDiagnostics(
    val available: Boolean,
    /** True when the key works but is stored unsealed (app-private plaintext). */
    val degradedUnsealed: Boolean,
    val stage: String?,
    val failures: List<String>,
) {
    fun warnLine(): String? = when {
        !available -> null
        degradedUnsealed -> "degraded: unsealed key — private key stored app-private, not Keystore-sealed"
        else -> null
    }

    fun errorLines(): List<String> = failures

    companion object {
        fun ok() = DeviceKeyDiagnostics(available = true, degradedUnsealed = false, stage = "sealed", failures = emptyList())

        fun from(outcome: DeviceKeyChain.Outcome): DeviceKeyDiagnostics = DeviceKeyDiagnostics(
            available = outcome.key != null,
            degradedUnsealed = outcome.key != null && !outcome.sealed,
            stage = outcome.stage,
            failures = outcome.failures.map { it.describe() },
        )

        fun unavailable(outcome: DeviceKeyChain.Outcome): DeviceKeyDiagnostics =
            from(outcome).let { it.copy(available = false) }
    }
}
