package com.karga.android.net

import android.content.Context
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-key initialization over a fallback chain (A11); first success
 * wins and every failure is recorded per layer and logged under
 * `KargaDeviceKey` (debug build — verbose is correct):
 *
 * 1. **sealed** (preferred — private key never plaintext on disk):
 *    software Ed25519 sealed by an AES-256-GCM key held in
 *    AndroidKeyStore. Sealed-file format unchanged from earlier versions,
 *    so already-paired installs keep loading without re-pairing.
 *    Layers: `load` / `ed25519-generate` / `keystore-aes` / `seal`.
 * 2. **unsealed** (project accepts plaintext-at-rest on owned devices —
 *    pairing screen shows 'degraded: unsealed key'): plain app-private
 *    file. Keygen tries the platform Ed25519 KPG first; if THAT is the
 *    broken piece, the pure-Java net.i2p.crypto ed25519 generator is the
 *    last resort (see README security note). Layers: `plain-load` /
 *    `ed25519-generate` / `plain-write`.
 *
 * [init] never throws (A10 guarantee); the runtime turns the
 * [DeviceKeyChain.Outcome] into diagnostics + a signer-or-broken key.
 */
object AndroidDeviceKey {

    private const val TAG = "KargaDeviceKey"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val SEALED_FILE = "device_key.v1" // unchanged from earlier versions
    private const val PLAIN_FILE = "device_key.plain.v1"
    private const val PLAIN_HEADER = "KARGA-PLAIN-ED25519-V1"
    private const val WRAP_ALIAS = "karga-device-wrap-aes"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val AES_GCM = "AES/GCM/NoPadding"
    private const val AES = "AES"
    private const val ENGINE_PLATFORM = "platform"
    private const val ENGINE_I2P = "i2p"

    /** Runs the full fallback chain; never throws. */
    fun init(context: Context): DeviceKeyChain.Outcome {
        val files = context.applicationContext.filesDir
        val outcome = DeviceKeyChain.run(
            listOf(
                DeviceKeyStage("sealed") { sealedStage(File(files, SEALED_FILE)) },
                DeviceKeyStage("unsealed") { unsealedStage(File(files, PLAIN_FILE)) },
            ),
        )
        outcome.failures.forEach { failure ->
            Log.e(TAG, "stage failure [${failure.layer}]: ${failure.describe()}", failure.cause)
        }
        Log.e(TAG, "key init: stage=${outcome.stage} sealed=${outcome.sealed} failures=${outcome.failures.size}")
        return outcome
    }

    // ── stage 1: Keystore-AES-sealed software Ed25519 ───────────────────

    private fun sealedStage(file: File): DeviceKeySigner =
        if (file.exists()) loadSealed(file) else createSealed(file)

    private fun loadSealed(file: File): DeviceKeySigner = try {
        val aes = keystoreAesKey()
        val blob = file.readBytes()
        val iv = blob.copyOfRange(0, GCM_IV_BYTES)
        val cipher = Cipher.getInstance(AES_GCM).apply {
            init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        val plain = cipher.doFinal(blob, GCM_IV_BYTES, blob.size - GCM_IV_BYTES)
        val (pub, priv) = plain.decodeToString().split('\n', limit = 2)
        SoftwareDeviceKey.fromPkcs8(Base64.getDecoder().decode(priv), pub)
    } catch (t: Throwable) {
        throw DeviceKeyChain.LayeredException("load", t)
    }

    private fun createSealed(file: File): DeviceKeySigner {
        val fresh = tagged("ed25519-generate") { SoftwareDeviceKey.generate(SecureRandom()) }
        val aes = keystoreAesKey()
        val sealed = tagged("seal") {
            val cipher = Cipher.getInstance(AES_GCM).apply { init(Cipher.ENCRYPT_MODE, aes) }
            val plain = (fresh.publicKeyBase64 + '\n' +
                Base64.getEncoder().encodeToString(fresh.privateKeyPkcs8())).encodeToByteArray()
            cipher.iv + cipher.doFinal(plain)
        }
        tagged("plain-write") { file.writeBytes(sealed) }
        return fresh
    }

    /** AES-256-GCM key held in AndroidKeyStore (generated on first use). */
    private fun keystoreAesKey(): SecretKey = try {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(WRAP_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(AES, ANDROID_KEYSTORE)
        generator.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generator.generateKey()
    } catch (t: Throwable) {
        throw DeviceKeyChain.LayeredException("keystore-aes", t)
    }

    // ── stage 2: plain app-private file ─────────────────────────────────

    private fun unsealedStage(file: File): DeviceKeySigner =
        if (file.exists()) loadPlain(file) else createPlain(file)

    private fun loadPlain(file: File): DeviceKeySigner = try {
        val lines = file.readText().trim().split('\n')
        require(lines.size >= 3 && lines[0] == PLAIN_HEADER) { "unknown plain key format" }
        val pub = lines[1]
        val material = Base64.getDecoder().decode(lines[2])
        when (lines.getOrElse(3) { ENGINE_PLATFORM }) {
            ENGINE_I2P -> I2pEd25519Key.fromSeedAndPublic(material, pub)
            else -> SoftwareDeviceKey.fromPkcs8(material, pub)
        }
    } catch (t: Throwable) {
        throw DeviceKeyChain.LayeredException("plain-load", t)
    }

    private fun createPlain(file: File): DeviceKeySigner {
        // platform KPG first; pure-Java i2p generator is the last resort
        // when the platform Ed25519 KPG is the broken piece itself
        val (engine, key) = try {
            ENGINE_PLATFORM to SoftwareDeviceKey.generate(SecureRandom())
        } catch (t: Throwable) {
            Log.e(TAG, "platform Ed25519 KPG failed, falling back to i2p ed25519", t)
            ENGINE_I2P to tagged("ed25519-generate") { I2pEd25519Key.generate() }
        }
        val body = when (key) {
            is I2pEd25519Key -> Base64.getEncoder().encodeToString(key.seed())
            is SoftwareDeviceKey -> Base64.getEncoder().encodeToString(key.privateKeyPkcs8())
            else -> error("unreachable")
        }
        tagged("plain-write") { file.writeText("$PLAIN_HEADER\n${key.publicKeyBase64}\n$body\n$engine\n") }
        return key
    }

    private inline fun <T> tagged(layer: String, block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        throw DeviceKeyChain.LayeredException(layer, t)
    }
}
