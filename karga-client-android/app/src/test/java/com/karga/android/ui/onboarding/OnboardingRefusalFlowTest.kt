package com.karga.android.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Refusal routing added with F04.06–F04.09 and F03.02: a scanned code the server refuses shows a
 * notice, a pasted link keeps its F02.06 path, and each notice's Try again goes back to the source.
 */
class OnboardingRefusalFlowTest {

    private fun atPairing(): OnboardingFlow {
        val flow = OnboardingFlow()
        return flow
    }

    @Test
    fun `a scanned code refused with a notice returns to the scanner on try again`() {
        val flow = atPairing()
        flow.chooseScan()
        flow.scanned()
        flow.startPairing()
        assertEquals(OnboardingFlow.Stage.REFUSED, flow.pairingRefusedNotice())
        assertEquals(OnboardingFlow.Stage.CAMERA, flow.refusedTryAgain(fromPaste = false))
    }

    @Test
    fun `a pasted link refused with a notice returns to the paste screen on try again`() {
        val flow = atPairing()
        flow.choosePaste()
        flow.pasteAccepted()
        flow.startPairing()
        assertEquals(OnboardingFlow.Stage.REFUSED, flow.pairingRefusedNotice())
        assertEquals(OnboardingFlow.Stage.PASTE, flow.refusedTryAgain(fromPaste = true))
    }

    @Test
    fun `an expired scanned code shows F03 and scan again returns to the scanner`() {
        val flow = atPairing()
        flow.chooseScan()
        flow.scanned()
        flow.startPairing()
        assertEquals(OnboardingFlow.Stage.EXPIRED, flow.pairingExpired())
        assertEquals(OnboardingFlow.Stage.CAMERA, flow.expiredScanAgain())
    }

    @Test
    fun `an expired scanned code can switch to the paste screen`() {
        val flow = atPairing()
        flow.chooseScan()
        flow.scanned()
        flow.startPairing()
        flow.pairingExpired()
        assertEquals(OnboardingFlow.Stage.PASTE, flow.expiredPaste())
    }

    @Test
    fun `refusal and expiry are reachable only from pairing`() {
        val flow = atPairing()
        flow.chooseScan()
        assertThrows(IllegalStateException::class.java) { flow.pairingRefusedNotice() }
        assertThrows(IllegalStateException::class.java) { flow.pairingExpired() }
        assertThrows(IllegalStateException::class.java) { flow.refusedTryAgain(fromPaste = false) }
        assertThrows(IllegalStateException::class.java) { flow.expiredScanAgain() }
    }
}
