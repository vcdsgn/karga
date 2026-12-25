package com.karga.android.ui.karga.chat

import com.karga.android.ui.attach.Shared
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.WaitingMessage
import org.junit.Assert.assertEquals
import org.junit.Test

/** BL-20: why what was shared is still kept, as the composer says it (nothing while a chat loads). */
class KargaShareReasonTest {
    private val picture = Shared.Attachment("p.jpg", "1 B", KargaAttachKind.Image, "image/jpeg", byteArrayOf(1))
    private val file = picture.copy(kind = KargaAttachKind.File, mime = "text/plain")
    private val open = TypedChatState()
    private val loading = open.copy(loadingChat = true)
    private val replying = open.copy(runningTurnId = "t1")
    private val queued = open.copy(waiting = listOf(WaitingMessage(text = "later")))

    @Test
    fun `nothing kept is no reason`() {
        assertEquals(Kept.None, keptReason(emptyList(), loading, ConnectionNote.Reconnecting))
    }

    @Test
    fun `with no connection, whatever is kept waits for it, a chat loading or not`() {
        for (state in listOf(open, loading)) for (connection in listOf(ConnectionNote.Reconnecting, ConnectionNote.Connecting, ConnectionNote.Unreachable)) {
            assertEquals(connection.toString(), Kept.ForConnection, keptReason(listOf(picture), state, connection))
            assertEquals(Kept.ForConnection, keptReason(listOf(Shared.Text("hi")), state, connection))
            assertEquals(Kept.ForConnection, keptReason(listOf(file), state, connection))
        }
    }

    @Test
    fun `online and a chat loading is a moment, whatever is kept`() {
        assertEquals(Kept.None, keptReason(listOf(picture), loading, ConnectionNote.Online))
        assertEquals(Kept.None, keptReason(listOf(Shared.Text("hi")), loading, ConnectionNote.Online))
        assertEquals(Kept.None, keptReason(listOf(file), loading, ConnectionNote.Online))
    }

    @Test
    fun `online, a chat open and a reply running or a message waiting keeps a file behind it`() {
        for (state in listOf(replying, queued)) {
            assertEquals(Kept.ForReply, keptReason(listOf(file), state, ConnectionNote.Online))
            assertEquals(Kept.ForReply, keptReason(listOf(file, picture), state, ConnectionNote.Online))
        }
    }
}
