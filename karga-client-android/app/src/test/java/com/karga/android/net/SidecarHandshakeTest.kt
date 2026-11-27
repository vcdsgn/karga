package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Handshake message construction + signing, against a cross-implementation
 * vector: the key/nonce/signature below were produced by Python
 * `cryptography` (Ed25519PrivateKey.from_private_bytes) over the exact sidecar
 * signing domain — if this class and the sidecar ever disagree, this test
 * fails first.
 */
class SidecarHandshakeTest {

    private val seed = ByteArray(32) { it.toByte() } // 00 01 02 … 1f
    private val publicKeyB64 = "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg="
    private val nonce = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8="
    private val expectedSig =
        "WL8y5zmwgd3b2s6U10eXp9nmgbxZ71sc7AQnztzf6S3ndCB9b9DGi1Oq9PXqJt3zoWXUTcoW3KDRvE39LjgiBQ=="

    private fun key() = SoftwareDeviceKey.fromSeed(seed, publicKeyB64)

    @Test
    fun `signed bytes are prefix plus nonce string bytes`() {
        val expected = "karga-hs1".encodeToByteArray() + nonce.encodeToByteArray()
        assertTrue("9 + 44 bytes", expected.size == 9 + 44)
        assertTrue(expected.contentEquals(SidecarHandshake.signedBytes(nonce)))
    }

    @Test
    fun `signature matches the python cryptography vector`() {
        val headers = SidecarHandshake.headers(key(), nonce)
        assertEquals(publicKeyB64, headers.getValue(SidecarHandshake.HEADER_DEVICE))
        assertEquals(nonce, headers.getValue(SidecarHandshake.HEADER_NONCE))
        assertEquals(expectedSig, headers.getValue(SidecarHandshake.HEADER_SIG))
        assertEquals(44, headers.getValue(SidecarHandshake.HEADER_DEVICE).length)
        assertEquals(44, headers.getValue(SidecarHandshake.HEADER_NONCE).length)
        assertEquals(88, headers.getValue(SidecarHandshake.HEADER_SIG).length) // 64 bytes b64
    }

    @Test
    fun `signature is over the nonce string not its decoded bytes`() {
        val decoded = Base64.getDecoder().decode(nonce)
        val wrongDomain = key().sign("karga-hs1".encodeToByteArray() + decoded)
        val right = Base64.getDecoder().decode(expectedSig)
        assertNotEquals(
            "signing decoded nonce bytes must NOT reproduce the vector",
            true,
            wrongDomain.contentEquals(right),
        )
    }

    @Test
    fun `different nonces produce different signatures`() {
        val other = SidecarHandshake.headers(key(), "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=")
        assertNotEquals(expectedSig, other.getValue(SidecarHandshake.HEADER_SIG))
    }

    @Test
    fun `generated keys sign and verify in round trip`() {
        val key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(1, 2, 3)))
        val message = "karga-hs1${key.publicKeyBase64}".encodeToByteArray()
        val signature = key.sign(message)
        // Verify via a second key object reconstructed from the same material.
        val again = SoftwareDeviceKey.fromPkcs8(key.privateKeyPkcs8(), key.publicKeyBase64)
        assertEquals(signature.toList(), again.sign(message).toList())
    }

    @Test
    fun `challenge body parses to the nonce`() {
        assertEquals(nonce, SidecarHandshake.parseNonce("""{"nonce":"$nonce"}"""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `challenge body without nonce is rejected`() {
        SidecarHandshake.parseNonce("""{"error":"nope"}""")
    }
}
