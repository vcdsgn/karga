package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Flow 25, turn on dictation later: the Settings row and the how-to name the real command and the paired server. */
class DictationLaterTest {

    @Test
    fun `the off row and the how-to name the same command karga accepts`() {
        assertEquals("karga setup dictation", KargaDictationSetupCopy.COMMAND)
        assertTrue(KargaDictationSetupCopy.OFF_DETAIL.endsWith(KargaDictationSetupCopy.COMMAND))
    }

    @Test
    fun `the how-to and the ready toast name the paired server, not the frames' fixture`() {
        assertEquals("On 100.64.0.25, run", KargaDictationSetupCopy.runOn("100.64.0.25"))
        assertTrue(KargaDictationSetupCopy.body("nas").contains("transcribes on nas,"))
        assertEquals("Dictation is ready on nas", KargaDictationSetupCopy.readyToast("nas"))
    }
}
