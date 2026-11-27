package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** The switch and the Pause or Resume action send the matching cron action (todo #135). */
class CronActionTest {

    @Test
    fun `the action puts the job into the state the caller wants`() {
        // the target, not the current state: the port passes what the switch should become
        assertEquals("pause", cronActionFor(targetPaused = true))
        assertEquals("resume", cronActionFor(targetPaused = false))
    }
}
