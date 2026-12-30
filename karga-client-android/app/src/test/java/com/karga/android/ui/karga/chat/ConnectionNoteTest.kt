package com.karga.android.ui.karga.chat

import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ConnectionNote
import org.junit.Assert.assertEquals
import org.junit.Test

/** Connection states as the chat shows them (todo #134). */
class ConnectionNoteTest {

    @Test
    fun `an online connection shows no notice`() {
        assertEquals(ConnectionNote.Online, connectionNoteOf(TransportStatus.Online("epoch"), everOnline = false))
        assertEquals(ConnectionNote.Online, connectionNoteOf(TransportStatus.Online("epoch"), everOnline = true))
    }

    @Test
    fun `before this run was online a connect in progress reads as connecting, not reconnecting`() {
        assertEquals(ConnectionNote.Connecting, connectionNoteOf(TransportStatus.Connecting, everOnline = false))
        assertEquals(ConnectionNote.Connecting, connectionNoteOf(TransportStatus.Idle, everOnline = false))
        assertEquals(ConnectionNote.Connecting, connectionNoteOf(TransportStatus.WaitingToRetry(2, 4000L, "timeout"), everOnline = false))
    }

    @Test
    fun `after a loss a retry or a connect in progress reads as reconnecting`() {
        assertEquals(ConnectionNote.Reconnecting, connectionNoteOf(TransportStatus.Connecting, everOnline = true))
        assertEquals(ConnectionNote.Reconnecting, connectionNoteOf(TransportStatus.Idle, everOnline = true))
        assertEquals(ConnectionNote.Reconnecting, connectionNoteOf(TransportStatus.WaitingToRetry(2, 4000L, "timeout"), everOnline = true))
    }

    @Test
    fun `a halted or stopped connection reads as unreachable`() {
        assertEquals(ConnectionNote.Unreachable, connectionNoteOf(TransportStatus.Halted("device key refused"), everOnline = false))
        assertEquals(ConnectionNote.Unreachable, connectionNoteOf(TransportStatus.Stopped, everOnline = true))
    }

    @Test
    fun `the notice above the composer names what is happening`() {
        assertEquals("Connecting to the server\u2026", connectionNoticeText(ConnectionNote.Connecting))
        assertEquals("Reconnecting to the server\u2026", connectionNoticeText(ConnectionNote.Reconnecting))
        assertEquals("Can’t reach your server. Your message is still here.", connectionNoticeText(ConnectionNote.Unreachable))
    }

    @Test
    fun `the tracker remembers the first connection for the rest of the run`() {
        val tracker = ConnectionTracker()
        assertEquals("nothing was online yet", false, tracker.everOnline)
        assertEquals(ConnectionNote.Connecting, tracker.note(TransportStatus.Connecting))
        assertEquals(ConnectionNote.Online, tracker.note(TransportStatus.Online("epoch")))
        assertEquals(true, tracker.everOnline)
        assertEquals("the pure mapping has no memory of its own", ConnectionNote.Connecting, connectionNoteOf(TransportStatus.Connecting, everOnline = false))
        assertEquals(ConnectionNote.Reconnecting, tracker.note(TransportStatus.Connecting))
        assertEquals(ConnectionNote.Reconnecting, tracker.note(TransportStatus.WaitingToRetry(1, 1000L, "timeout")))
    }
}
