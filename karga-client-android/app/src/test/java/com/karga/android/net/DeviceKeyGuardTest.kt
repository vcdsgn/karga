package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A10: Application.onCreate must survive ANY device-key failure. The guard
 * is pure so the crash-loop class is pinned on the JVM.
 */
class DeviceKeyGuardTest {

    private val workingKey = SoftwareDeviceKey.fromSeed(
        ByteArray(32) { it.toByte() },
        "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg=",
    )

    @Test
    fun `a healthy factory passes through untouched`() {
        val key = DeviceKeyGuard.safeCreate { workingKey }
        assertEquals(workingKey.publicKeyBase64, key.publicKeyBase64)
    }

    @Test
    fun `any exception degrades to a broken key instead of propagating`() {
        for (failure in listOf(
            DeviceKeyUnavailableException(RuntimeException("keystore says no")),
            RuntimeException("NoSuchAlgorithmException: Ed25519 not found"),
            java.security.GeneralSecurityException("provider misbehaved"),
        )) {
            val key = DeviceKeyGuard.safeCreate { throw failure }
            assertTrue(key is BrokenDeviceKey)
            assertEquals("", key.publicKeyBase64)
            val thrown = runCatching { key.sign("karga-hs1x".encodeToByteArray()) }.exceptionOrNull()
            assertTrue(
                "sign() throws the typed unavailable failure, was $thrown",
                thrown is DeviceKeyUnavailableException,
            )
        }
    }

    @Test
    fun `errors do not escape the creation site`() {
        val key = DeviceKeyGuard.safeCreate { error("boot-time chaos") }
        assertTrue(key is BrokenDeviceKey)
    }

    @Test
    fun `i2p fallback signer is byte-compatible with the sidecar verification vector`() {
        // Same fixed seed as SidecarHandshakeTest's Python cryptography vector:
        // the i2p engine must produce the identical signature bytes.
        val seed = ByteArray(32) { it.toByte() }
        val pub = "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg="
        val nonce = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8="
        val key = I2pEd25519Key.fromSeedAndPublic(seed, pub)
        val sig = java.util.Base64.getEncoder()
            .encodeToString(key.sign(("karga-hs1" + nonce).encodeToByteArray()))
        assertEquals(
            "WL8y5zmwgd3b2s6U10eXp9nmgbxZ71sc7AQnztzf6S3ndCB9b9DGi1Oq9PXqJt3zoWXUTcoW3KDRvE39LjgiBQ==",
            sig,
        )
        assertEquals(pub, key.publicKeyBase64)
    }

    @Test
    fun `i2p generated keys round-trip through seed persistence`() {
        val fresh = I2pEd25519Key.generate()
        val reloaded = I2pEd25519Key.fromSeedAndPublic(fresh.seed(), fresh.publicKeyBase64)
        val message = "karga-hs1-check".encodeToByteArray()
        assertTrue(fresh.sign(message).contentEquals(reloaded.sign(message)))
    }
}
