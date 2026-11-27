package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** The size limit and the size labels for attachments (todo #128). */
class AttachLimitsTest {

    @Test
    fun `sizes read in bytes, kilobytes and megabytes`() {
        assertEquals("512 B", attachmentSizeLabel(512))
        assertEquals("2 KB", attachmentSizeLabel(2048))
        assertEquals("2.5 MB", attachmentSizeLabel(2_621_440))
    }

    @Test
    fun `the limit reads as ten megabytes`() {
        assertEquals("10.0 MB", attachmentSizeLabel(ATTACH_LIMIT_BYTES))
    }
}
