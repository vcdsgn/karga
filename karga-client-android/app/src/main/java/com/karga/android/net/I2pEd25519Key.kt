package com.karga.android.net

import net.i2p.crypto.eddsa.EdDSAEngine
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import java.security.SecureRandom

/**
 * Last-resort Ed25519 signer over the pure-Java net.i2p.crypto eddsa
 * library (A11 stage-2c): zero transitive dependencies, pure JVM — works
 * on EVERY API level and OEM provider set, which is exactly the property
 * the fallback needs (README security note justifies the dependency).
 * Pure Ed25519 — byte-compatible with the sidecar's Python `cryptography`
 * verification.
 */
class I2pEd25519Key private constructor(
    private val privateKey: EdDSAPrivateKey,
    override val publicKeyBase64: String,
) : DeviceKeySigner {

    /** The 32-byte seed — the persisted private material for this engine. */
    fun seed(): ByteArray = privateKey.seed

    override fun sign(data: ByteArray): ByteArray = EdDSAEngine().run {
        initSign(privateKey)
        update(data)
        sign()
    }

    companion object {
        fun generate(@Suppress("UNUSED_PARAMETER") random: SecureRandom = SecureRandom()): I2pEd25519Key {
            // net.i2p KeyPairGenerator defaults to the Ed25519 named curve
            // with its own SecureRandom — deterministic seeding isn't needed.
            val pair = net.i2p.crypto.eddsa.KeyPairGenerator().generateKeyPair()
            val pub = pair.public as net.i2p.crypto.eddsa.EdDSAPublicKey
            return I2pEd25519Key(
                privateKey = pair.private as EdDSAPrivateKey,
                publicKeyBase64 = java.util.Base64.getEncoder()
                    .encodeToString(SoftwareDeviceKey.rawPublicKey(pub.encoded)),
            )
        }

        fun fromSeedAndPublic(seed: ByteArray, publicKeyBase64: String): I2pEd25519Key =
            I2pEd25519Key(
                EdDSAPrivateKey(EdDSAPrivateKeySpec(seed, EdDSANamedCurveTable.ED_25519_CURVE_SPEC)),
                publicKeyBase64,
            )
    }
}
