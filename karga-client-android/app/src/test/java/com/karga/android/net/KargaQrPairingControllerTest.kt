package com.karga.android.net

import com.karga.android.pairing.PairingResult
import com.karga.android.pairing.Refusal
import com.karga.android.pairing.userMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Karga scan-to-pair state machine, with the join stubbed at its seam. */
class KargaQrPairingControllerTest {

    private val nonce = "b".repeat(43)
    private val uri = "karga-pair://192.0.2.10:8904/phone/$nonce?v=1"

    /** Signer that never leaves the test; only the join seam is under test here. */
    private val signer = object : DeviceKeySigner {
        override val publicKeyBase64: String = "A".repeat(43) + "="
        override fun sign(data: ByteArray): ByteArray = ByteArray(64)
    }

    private fun controller(result: PairingResult, onJoin: (String) -> Unit = {}) =
        QrPairingController { offer, _ ->
            onJoin(offer.nonce)
            result
        }

    @Test
    fun `a paired result settles to Paired with the offer`() = runBlocking {
        val state = controller(PairingResult.Paired("0123456789abcdef")).onScanned(uri, signer)
        assertTrue(state is QrPairingController.State.Paired)
        state as QrPairingController.State.Paired
        assertEquals("0123456789abcdef", state.fingerprint)
        assertEquals("phone", state.payload.deviceName)
    }

    @Test
    fun `a refusal settles to Failed with fixed user text`() = runBlocking {
        val state = controller(PairingResult.Refused(Refusal.Expired)).onScanned(uri, signer)
        assertEquals(QrPairingController.State.Failed(PairingResult.Refused(Refusal.Expired).userMessage()), state)
    }

    @Test
    fun `a legacy vexline-pair payload never reaches the join`() = runBlocking {
        var joined = false
        val legacy = "vexline-pair://192.0.2.10:8904/phone/$nonce"
        val state = controller(PairingResult.Paired("0123456789abcdef")) { joined = true }.onScanned(legacy, signer)
        assertEquals(QrPairingController.State.Failed("Not a supported pairing QR"), state)
        assertTrue("no request may be sent for a refused payload", !joined)
    }

    @Test
    fun `a thrown join becomes a failed state, not a crash`() = runBlocking {
        val state = QrPairingController { _, _ -> throw IllegalStateException("boom") }.onScanned(uri, signer)
        assertEquals(QrPairingController.State.Failed(PairingResult.Failed.userMessage()), state)
    }

    @Test
    fun `camera denial keeps manual pairing reachable without a join`() {
        val c = controller(PairingResult.Paired("x"))
        c.onCameraPermissionDenied()
        assertEquals(QrPairingController.State.CameraDenied, c.state)
        c.onDismissed()
        assertEquals(QrPairingController.State.Idle, c.state)
    }

    @Test
    fun `refusal text never echoes server wording`() {
        val messages = Refusal.entries.map { PairingResult.Refused(it).userMessage() } + PairingResult.Failed.userMessage()
        messages.forEach { assertTrue(it, !it.contains("signature mismatch") && !it.contains("error")) }
    }
}
