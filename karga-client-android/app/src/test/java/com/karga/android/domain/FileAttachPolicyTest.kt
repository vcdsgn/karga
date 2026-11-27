package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * N15 — the pure rules of sending any file: the data-URL shape the gateway
 * decodes, the prompt-text assembly Desktop uses (@file: refs ABOVE the
 * visible words), size formatting and name sanitising.
 */
class FileAttachPolicyTest {
    @Test
    fun `data url carries the mime and the base64 marker`() {
        assertEquals(
            "data:application/pdf;base64,JVBERi0",
            FileAttachPolicy.dataUrl("application/pdf", "JVBERi0"),
        )
        assertEquals(
            "a blank mime falls back to octet-stream",
            "data:application/octet-stream;base64,QUJD",
            FileAttachPolicy.dataUrl("", "QUJD"),
        )
    }

    @Test
    fun `refs ride above the text with a blank line between`() {
        assertEquals(
            "@file:attachments/report.pdf\n\nsummarize this",
            FileAttachPolicy.promptText(listOf("@file:attachments/report.pdf"), "summarize this"),
        )
    }

    @Test
    fun `several refs each on their own line`() {
        assertEquals(
            "@file:attachments/a.zip\n@file:attachments/b.pdf\n\nhere",
            FileAttachPolicy.promptText(listOf("@file:attachments/a.zip", "@file:attachments/b.pdf"), "here"),
        )
    }

    @Test
    fun `a file-only turn submits the refs alone`() {
        assertEquals(
            "@file:attachments/report.pdf",
            FileAttachPolicy.promptText(listOf("@file:attachments/report.pdf"), "  "),
        )
    }

    @Test
    fun `no refs and no text is empty - the image fallback applies there`() {
        assertEquals("", FileAttachPolicy.promptText(emptyList(), ""))
    }

    @Test
    fun `sizes format like the 6_2 card`() {
        assertEquals("0 B", FileAttachPolicy.formatBytes(0))
        assertEquals("999 B", FileAttachPolicy.formatBytes(999))
        assertEquals("10 KB", FileAttachPolicy.formatBytes(10_000))
        assertEquals("10.5 MB", FileAttachPolicy.formatBytes(10_500_000))
        assertEquals("2.0 MB", FileAttachPolicy.formatBytes(2_000_000))
    }

    @Test
    fun `names sanitize to one safe segment`() {
        assertEquals("report.pdf", FileAttachPolicy.safeName("report.pdf"))
        assertEquals("directories drop like the gateway's Path(name).name", "b.txt", FileAttachPolicy.safeName("a/b.txt"))
        assertEquals("ape.pdf", FileAttachPolicy.safeName("../esc/ape.pdf"))
        assertEquals("no..dots.pdf", FileAttachPolicy.safeName("..no..dots.pdf"))
        assertEquals("file", FileAttachPolicy.safeName(null))
        assertEquals("file", FileAttachPolicy.safeName("   "))
    }

    @Test
    fun `the cap is 10 MiB - under the sidecar frame limit after base64`() {
        // 16 MiB proxy cap; base64 inflates 3→4; JSON adds a little more
        val framed = FileAttachPolicy.MAX_UPLOAD_BYTES * 4 / 3
        assertTrue("10 MiB raw must frame under 16 MiB: $framed", framed < 16L * 1024 * 1024)
    }

    private fun assertTrue(
        message: String,
        condition: Boolean,
    ) = org.junit.Assert.assertTrue(message, condition)
}
