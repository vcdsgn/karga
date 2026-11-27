package com.karga.android.net

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The device's long-term ed25519 identity for the sidecar challenge
 * handshake (sidecar/README.md "Handshake spec"). The transport only ever
 * sees this interface — Android Keystore specifics live in
 * [AndroidDeviceKey]; fixed test vectors live in test fakes.
 *
 * JCA note: an ed25519 *private* key reconstructs fine from raw bytes and
 * signs correctly, but the platform offers no public-key derivation from a
 * private spec — so implementations carry the public key explicitly
 * (generated alongside, or supplied with a fixed vector).
 */
interface DeviceKeySigner {

    /** Raw 32-byte public key, base64 (44 chars) — the `X-Karga-Device` header and the value pasted into `karga pair`. */
    val publicKeyBase64: String

    /** Pure ed25519 signature over the exact bytes given (no pre-hashing). */
    fun sign(data: ByteArray): ByteArray
}

/** The device cannot produce an ed25519 key at all (pre-Android-13 without platform support). */
class DeviceKeyUnavailableException(cause: Throwable? = null) :
    IllegalStateException("device cannot provide an ed25519 device key", cause)

/**
 * Pure-JVM software ed25519 key — the reference [DeviceKeySigner].
 *
 * JDK 17 and Android 13+ ship `Ed25519` in the default providers, so this
 * one class serves unit tests, fixed cross-implementation vectors, and the
 * pre-Keystore fallback path on devices that provide the algorithms.
 *
 * Signing was verified byte-identical against Python `cryptography` over
 * `"karga-hs1" || nonce` (see SidecarHandshakeTest's pinned vector).
 */
class SoftwareDeviceKey private constructor(
    privateKey: PrivateKey,
    override val publicKeyBase64: String,
) : DeviceKeySigner {

    private val privateKey = privateKey

    override fun sign(data: ByteArray): ByteArray = Signature.getInstance(ALGORITHM).run {
        initSign(this@SoftwareDeviceKey.privateKey)
        update(data)
        sign()
    }

    /** PKCS#8 DER of the private key — what [fromPkcs8] undoes. */
    fun privateKeyPkcs8(): ByteArray = privateKey.encoded

    companion object {
        const val ALGORITHM = "Ed25519"

        /** Every ed25519 SPKI (X.509) encoding starts with these 12 bytes; the raw key follows. */
        val SPKI_PREFIX = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
        )
        const val SEED_BYTES = 32
        const val RAW_KEY_BYTES = 32

        /** Key from a raw 32-byte seed plus its known public key (fixed vectors / stored pairs). */
        fun fromSeed(seed: ByteArray, publicKeyBase64: String): SoftwareDeviceKey {
            require(seed.size == SEED_BYTES) { "ed25519 seed must be $SEED_BYTES bytes, was ${seed.size}" }
            val key = KeyFactory.getInstance(ALGORITHM).generatePrivate(
                EdECPrivateKeySpec(NamedParameterSpec(ALGORITHM), seed),
            )
            return SoftwareDeviceKey(key, publicKeyBase64)
        }

        /** Key from stored PKCS#8 bytes plus its public key (encrypted-file fallback). */
        fun fromPkcs8(pkcs8: ByteArray, publicKeyBase64: String): SoftwareDeviceKey {
            val key = KeyFactory.getInstance(ALGORITHM).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            return SoftwareDeviceKey(key, publicKeyBase64)
        }

        /** Fresh random keypair (platform `Ed25519` KeyPairGenerator). */
        fun generate(random: SecureRandom = SecureRandom()): SoftwareDeviceKey {
            val generator = KeyPairGenerator.getInstance(ALGORITHM)
            generator.initialize(NamedParameterSpec(ALGORITHM), random)
            val pair: KeyPair = generator.generateKeyPair()
            return SoftwareDeviceKey(
                pair.private,
                Base64.getEncoder().encodeToString(rawPublicKey(pair.public.encoded)),
            )
        }

        /** Raw 32-byte key from an X.509 SPKI encoding (prefix checked). */
        fun rawPublicKey(encoded: ByteArray): ByteArray {
            require(encoded.size == SPKI_PREFIX.size + RAW_KEY_BYTES) {
                "unexpected ed25519 SPKI size ${encoded.size}"
            }
            require(encoded.copyOfRange(0, SPKI_PREFIX.size).contentEquals(SPKI_PREFIX)) {
                "not an ed25519 SPKI encoding"
            }
            return encoded.copyOfRange(SPKI_PREFIX.size, encoded.size)
        }
    }
}
