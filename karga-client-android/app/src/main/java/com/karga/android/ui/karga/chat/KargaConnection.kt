package com.karga.android.ui.karga.chat

import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ConnectionNote

/** Copy for the connection notice above the composer (todo #134). A decision to confirm: the frames do not draw these lines. */
internal object KargaConnectionCopy {
    /** V, 2026-11-26: nothing was connected before a run's first connection, so it does not say "re". */
    const val CONNECTING = "Connecting to the server\u2026"
    const val RECONNECTING = "Reconnecting to the server\u2026"
    const val UNREACHABLE = "Can’t reach your server. Your message is still here."
}

/**
 * What the chat shows about the connection (todo #134), given whether this run was online before. A retry in progress
 * reads as reconnecting, since the app retries on its own, or as connecting while nothing was connected before it
 * (V, 2026-11-26). A halted or stopped connection needs the user (re-pairing or a restart), so it reads as unreachable.
 */
internal fun connectionNoteOf(status: TransportStatus, everOnline: Boolean): ConnectionNote = when (status) {
    is TransportStatus.Online -> ConnectionNote.Online
    TransportStatus.Idle, TransportStatus.Connecting, is TransportStatus.WaitingToRetry ->
        if (everOnline) ConnectionNote.Reconnecting else ConnectionNote.Connecting
    is TransportStatus.Halted, TransportStatus.Stopped -> ConnectionNote.Unreachable
}

/** The notice above the composer for a connection that is not online (todo #134). */
internal fun connectionNoticeText(connection: ConnectionNote): String = when (connection) {
    ConnectionNote.Unreachable -> KargaConnectionCopy.UNREACHABLE
    ConnectionNote.Connecting -> KargaConnectionCopy.CONNECTING
    ConnectionNote.Online, ConnectionNote.Reconnecting -> KargaConnectionCopy.RECONNECTING
}

/**
 * [connectionNoteOf] for one live connection, remembering whether it was ever online.
 */
internal class ConnectionTracker {
    private val online = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Whether this run's connection was ever online. */
    val everOnline: Boolean get() = online.get()

    fun note(status: TransportStatus): ConnectionNote {
        val note = connectionNoteOf(status, everOnline)
        if (note == ConnectionNote.Online) online.set(true)
        return note
    }
}
