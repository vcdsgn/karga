package com.karga.android.domain

import com.karga.android.contract.generated.PromptSubmitStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** N11.4 (5.3) — the busy-ack contract's pair table + the 30 s debounce. */
class BusyAckTest {
    @Test
    fun `redirected and steered map to their own lines`() {
        assertEquals(BusyAck.REDIRECTED, BusyAck.compose(PromptSubmitStatus.REDIRECTED, modeInterrupt = true, hasImages = false))
        assertEquals(BusyAck.STEERED, BusyAck.compose(PromptSubmitStatus.STEERED, modeInterrupt = false, hasImages = true))
    }

    @Test
    fun `queue mode always reads queued`() {
        assertEquals(BusyAck.QUEUED, BusyAck.compose(PromptSubmitStatus.QUEUED, modeInterrupt = false, hasImages = false))
        assertEquals(BusyAck.QUEUED, BusyAck.compose(PromptSubmitStatus.QUEUED, modeInterrupt = false, hasImages = true))
    }

    @Test
    fun `interrupt mode with text only says interrupting - media queues without interrupting`() {
        assertEquals(BusyAck.INTERRUPTING, BusyAck.compose(PromptSubmitStatus.QUEUED, modeInterrupt = true, hasImages = false))
        assertEquals(BusyAck.QUEUED, BusyAck.compose(PromptSubmitStatus.QUEUED, modeInterrupt = true, hasImages = true))
    }

    @Test
    fun `streaming never acknowledges`() {
        assertNull(BusyAck.compose(PromptSubmitStatus.STREAMING, modeInterrupt = true, hasImages = false))
    }

    @Test
    fun `one line per 30 s per turn`() {
        assertTrue(BusyAck.allows(now = 1_000, lastAt = 0L)) // never shown this turn
        assertFalse(BusyAck.allows(now = 20_000, lastAt = 1_000)) // 19 s: too soon
        assertTrue(BusyAck.allows(now = 31_000, lastAt = 1_000)) // 30 s: allowed
    }
}
