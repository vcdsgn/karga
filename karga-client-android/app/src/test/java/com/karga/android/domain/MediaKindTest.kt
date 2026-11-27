package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/** N11.5 (6.x) — the extension → kind partition (gateway/run.py's dispatch). */
class MediaKindTest {
    @Test
    fun `images videos audio apk and everything else partition`() {
        assertEquals(MediaKind.IMAGE, MediaKindDispatch.of("/tmp/shot.png"))
        assertEquals(MediaKind.IMAGE, MediaKindDispatch.of("/tmp/shot.PNG"))
        assertEquals(MediaKind.VIDEO, MediaKindDispatch.of("~/clips/demo.mp4"))
        assertEquals(MediaKind.AUDIO, MediaKindDispatch.of("/tmp/voice.opus"))
        assertEquals(MediaKind.APK, MediaKindDispatch.of("karga-723875e.apk"))
        assertEquals(MediaKind.DOCUMENT, MediaKindDispatch.of("/tmp/report.pdf"))
        assertEquals(MediaKind.DOCUMENT, MediaKindDispatch.of("/tmp/data.csv"))
    }

    @Test
    fun `chips mirror the reference`() {
        assertEquals("APK", MediaKindDispatch.chip("karga-723875e.apk"))
        assertEquals("PDF", MediaKindDispatch.chip("/tmp/report.pdf"))
        assertEquals("IMG", MediaKindDispatch.chip("/tmp/shot.png"))
        assertEquals("VID", MediaKindDispatch.chip("demo.mp4"))
    }
}
