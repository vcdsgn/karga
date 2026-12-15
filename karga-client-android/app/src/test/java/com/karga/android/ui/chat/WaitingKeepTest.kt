package com.karga.android.ui.chat

import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaChatCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** karga-dev #24: what waits, as the chat's preferences keep it and read it back. */
class WaitingKeepTest {

    private val picture = StagedAttachment(
        7,
        KargaAttachment("shot.png", "1 KB", KargaAttachKind.Image, KargaAttachState.Ready),
        ref = null,
        path = "/home/user/karga/shot.png",
    )

    @Test
    fun `what waits survives the round trip, and a picture comes back marked`() {
        val kept = listOf(WaitingMessage("see this", staged = listOf(picture)), WaitingMessage("and then the logs"))

        val back = WaitingKeep.decode(WaitingKeep.encode(kept))

        assertEquals(listOf("see this", "and then the logs"), back.map { it.text })
        val tile = back.first().staged.single()
        assertEquals("shot.png", tile.attachment.name)
        assertEquals("1 KB", tile.attachment.size)
        assertEquals(KargaAttachKind.Image, tile.attachment.kind)
        assertEquals("its bytes are gone: it says so", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), tile.attachment.state)
        assertTrue(back.first().staged.single().held == null)
        assertTrue(back[1].staged.isEmpty())
    }

    @Test
    fun `an entry that cannot be read keeps nothing`() {
        assertTrue(WaitingKeep.decode("not json").isEmpty())
        assertTrue(WaitingKeep.decode("""[{"pictures":[]}]""").isEmpty())
        assertTrue(WaitingKeep.decode("""[{"text":"ok","pictures":[["shot.png","1 KB","Postcard"]]}]""").single().staged.isEmpty())
    }

    @Test
    fun `an empty line keeps an empty list`() {
        assertTrue(WaitingKeep.decode(WaitingKeep.encode(emptyList())).isEmpty())
    }
}
