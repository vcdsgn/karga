package com.karga.android.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A21: onboarding routing + animation guard rails, pure JVM.
 */
class OnboardingFlowTest {

    @Test
    fun `starts at the welcome screen - the splash is the app gate's, not a stage of this flow`() {
        assertEquals(OnboardingFlow.Stage.CONNECTION, OnboardingFlow().stage)
    }

    @Test
    fun `scan and pasted branches both end paired - the last stage`() {
        val scan = OnboardingFlow()
        assertEquals(OnboardingFlow.Stage.CAMERA, scan.chooseScan())
        assertEquals(OnboardingFlow.Stage.CONFIRM, scan.scanned())
        assertEquals(OnboardingFlow.Stage.PAIRING, scan.startPairing())
        assertEquals(OnboardingFlow.Stage.PAIRED, scan.pairingSucceeded())

        val pasted = OnboardingFlow()
        assertEquals(OnboardingFlow.Stage.PASTE, pasted.choosePaste())
        assertEquals(OnboardingFlow.Stage.CONFIRM, pasted.pasteAccepted())
        assertEquals(OnboardingFlow.Stage.PAIRING, pasted.startPairing())
        assertEquals(OnboardingFlow.Stage.PAIRED, pasted.pairingSucceeded())
    }

    @Test
    fun `paste is reachable from the welcome and from the scanner, and never a manual host and port`() {
        val flow = OnboardingFlow()
        flow.chooseScan()
        assertEquals(OnboardingFlow.Stage.PASTE, flow.choosePaste())
        assertEquals(OnboardingFlow.Stage.CONNECTION, flow.backToConnection())
        assertEquals(OnboardingFlow.Stage.PASTE, flow.choosePaste())
    }

    @Test
    fun `a pasted link refused as used or expired goes back to the paste screen`() {
        val flow = OnboardingFlow()
        flow.choosePaste()
        flow.pasteAccepted()
        flow.startPairing()
        assertEquals(OnboardingFlow.Stage.PASTE, flow.pairingRefusedFromPaste())
    }

    @Test
    fun `an unreachable server keeps the pairing stage under the notice and retries from it`() {
        val flow = OnboardingFlow()
        flow.chooseScan()
        flow.scanned()
        flow.startPairing()
        assertEquals(OnboardingFlow.Stage.UNREACHABLE, flow.pairingUnreachable())
        assertEquals(OnboardingFlow.Stage.PAIRING, flow.tryAgain())
        assertEquals(OnboardingFlow.Stage.PAIRED, flow.pairingSucceeded())
    }

    @Test
    fun `a refused pairing returns to confirm, not to the unreachable notice`() {
        val flow = OnboardingFlow()
        flow.chooseScan()
        flow.scanned()
        flow.startPairing()
        assertEquals(OnboardingFlow.Stage.CONFIRM, flow.pairingRefused())
    }

    @Test
    fun `unreachable can only be entered from pairing`() {
        val flow = OnboardingFlow()
        flow.chooseScan()
        assertThrows(IllegalStateException::class.java) { flow.pairingUnreachable() }
    }
}
