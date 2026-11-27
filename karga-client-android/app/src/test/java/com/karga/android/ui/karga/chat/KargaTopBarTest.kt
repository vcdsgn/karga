package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.karga.kit.KARGA_NOT_SHARED
import org.junit.Assert.assertEquals
import org.junit.Test

/** The chat top bar's title and status line: what they say for each known and unknown value. */
class KargaTopBarTest {

    @Test
    fun status_line_names_the_connection_state() {
        assertEquals("Online", topBarStatusLabel(ConnectionNote.Online))
        assertEquals("Connecting\u2026", topBarStatusLabel(ConnectionNote.Connecting))
        assertEquals("Reconnecting\u2026", topBarStatusLabel(ConnectionNote.Reconnecting))
        assertEquals("Unreachable", topBarStatusLabel(ConnectionNote.Unreachable))
    }

    @Test
    fun title_uses_the_chat_model_then_the_configured_model() {
        assertEquals("glm-5.3", topBarModelLabel("glm-5.3", "zai/other"))
        assertEquals("glm-5.3", topBarModelLabel(null, "glm-5.3"))
        assertEquals("glm-5.3", topBarModelLabel("  ", "glm-5.3"))
    }

    @Test
    fun title_reads_not_shared_only_when_no_model_is_known() {
        assertEquals(KARGA_NOT_SHARED, topBarModelLabel(null, null))
        assertEquals(KARGA_NOT_SHARED, topBarModelLabel("", " "))
    }
}
