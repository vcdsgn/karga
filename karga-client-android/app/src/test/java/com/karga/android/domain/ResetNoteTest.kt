package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class ResetNoteTest {

    @Test
    fun `the reset note keeps the Telegram shape and only uses what the payload has`() {
        assertEquals(
            "new session started\n◆ Model: glm-5.3\n◆ Provider: zai\n◆ Context: 1.0M tokens (detected)",
            ResetNote.compose("new session started", "glm-5.3", "zai", 1_000_000, "detected"),
        )
        assertEquals("only the header when the payload is empty", "hdr", ResetNote.compose("hdr", "", "", null, null))
        assertEquals("hdr\n◆ Model: m\n✦ Tip: use it", ResetNote.compose("hdr", "m", "", null, null, tip = "use it"))
        assertEquals("200k tokens", ResetNote.formatTokens(200_000))
    }
}
