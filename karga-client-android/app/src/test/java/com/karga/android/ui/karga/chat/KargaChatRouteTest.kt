package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** Todo #38, Flow 5: with no dictation set up the chat has no speech banner and no mic. */
class KargaChatRouteTest {

    @Test
    fun `no dictation set up hides the speech banner whatever the host reports`() {
        KargaSpeech.values().forEach { host ->
            assertEquals(KargaSpeech.Ready, speechForRoute(dictationOn = false, speech = host))
        }
    }

    @Test
    fun `dictation set up passes the host speech state through`() {
        KargaSpeech.values().forEach { host ->
            assertEquals(host, speechForRoute(dictationOn = true, speech = host))
        }
    }
}
