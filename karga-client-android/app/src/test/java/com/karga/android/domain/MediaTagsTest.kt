package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * N11.5 (6.x) — the `MEDIA:` tag grammar, ported from Desktop's
 * `parts.ts`. Cases mirror the contract §2 grammar and the Python-side
 * behaviors the comments document (punctuation split, ellipsis, degenerate
 * captures, quoted escape hatch).
 */
class MediaTagsTest {
    @Test
    fun `quoted captures keep every character inside the quotes`() {
        assertEquals(
            listOf("/tmp/stop!.md"),
            MediaTags.values("MEDIA:'/tmp/stop!.md'"),
        )
        assertEquals(
            listOf("/tmp/my report.md"),
            MediaTags.values("MEDIA:\"/tmp/my report.md\""),
        )
        assertEquals(
            listOf("/tmp/a.png"),
            MediaTags.values("MEDIA:`/tmp/a.png`"),
        )
    }

    @Test
    fun `anchored paths allow interior spaces and stop at the deliverable extension`() {
        assertEquals(
            listOf("/home/user/reports/weekly report.pdf"),
            MediaTags.values("MEDIA:/home/user/reports/weekly report.pdf"),
        )
        assertEquals(
            listOf("~/shots/screen 2026-10-07 at 10.12.05.png"),
            MediaTags.values("MEDIA:~/shots/screen 2026-10-07 at 10.12.05.png"),
        )
        assertEquals(listOf("C:\\Users\\v\\a.csv"), MediaTags.values("MEDIA:C:\\Users\\v\\a.csv"))
    }

    @Test
    fun `bare captures need a separator or a dot with content`() {
        assertEquals(listOf("report.md"), MediaTags.values("generated MEDIA:report.md for you"))
        assertEquals(listOf("docs/a.png"), MediaTags.values("see MEDIA:docs/a.png."))
        // a bare English word is prose, never a dead media tag (#84361)
        assertEquals(emptyList<String>(), MediaTags.values("MEDIA:important"))
        // an ellipsis is never split into a degenerate capture
        assertEquals(emptyList<String>(), MediaTags.values("MEDIA:..."))
    }

    @Test
    fun `bare captures shed trailing sentence punctuation`() {
        assertEquals(listOf("/tmp/a.pdf"), MediaTags.values("open MEDIA:/tmp/a.pdf."))
        assertEquals(listOf("/tmp/a.pdf"), MediaTags.values("(MEDIA:/tmp/a.pdf)"))
    }

    @Test
    fun `glued tags never merge`() {
        assertEquals(
            listOf("/a.png", "/b.png"),
            MediaTags.values("MEDIA:/a.pngMEDIA:/b.png"),
        )
    }

    @Test
    fun `emphasis-wrapped tags are recognised`() {
        assertEquals(listOf("/x.pdf"), MediaTags.values("**MEDIA:/x.pdf**"))
        assertEquals(listOf("/x.pdf"), MediaTags.values("_MEDIA:/x.pdf_"))
    }

    @Test
    fun `values are distinct across the text`() {
        assertEquals(listOf("/a.png"), MediaTags.values("MEDIA:/a.png and again MEDIA:/a.png"))
    }

    @Test
    fun `render strips standalone lines and labels inline tags`() {
        assertEquals(
            "here you go\n",
            MediaTags.render("here you go\nMEDIA:/tmp/a.png\n"),
        )
        assertEquals(
            "saved a.png for you.",
            MediaTags.render("saved MEDIA:/tmp/a.png for you."),
        )
        // an unknown extension still delivers through the bare capture
        // (the Python side leaves it for the bare-path detector downstream)
        assertEquals(
            "a.exe stays",
            MediaTags.render("MEDIA:/tmp/a.exe stays"),
        )
        assertEquals(listOf("/tmp/a.exe"), MediaTags.values("MEDIA:/tmp/a.exe stays"))
    }

    @Test
    fun `labels are basenames`() {
        assertEquals("a.png", MediaTags.label("/tmp/x/a.png"))
        assertEquals("b.md", MediaTags.label("~/notes/b.md"))
        assertEquals("c.csv", MediaTags.label("C:\\Users\\v\\c.csv"))
    }

    @Test
    fun `a streaming turn with several tags collects them in order`() {
        val text =
            """
            report done.
            MEDIA:/tmp/out/report.pdf
            and the raw data:
            MEDIA:/tmp/out/data.csv
            """.trimIndent()
        assertEquals(listOf("/tmp/out/report.pdf", "/tmp/out/data.csv"), MediaTags.values(text))
        assertEquals("report done.\nand the raw data:\n", MediaTags.render(text))
    }

    @Test
    fun `neighbouring file lines all leave the prose, the way Hermes appends several files at once`() {
        // gateway/run_turn_runner.py: final_response + "\n" + "\n".join(tags), one `MEDIA:` line per file
        fun two(name: String) = "Here are both files.\nMEDIA:/home/user/karga/backup-report.pdf\nMEDIA:/home/user/karga/$name"
        assertEquals("Here are both files.\n", MediaTags.render(two("karga-demo-release-0a1b2c3d.apk")))
        assertEquals(
            listOf("/home/user/karga/backup-report.pdf", "/home/user/karga/karga-demo-release-0a1b2c3d.apk"),
            MediaTags.values(two("karga-demo-release-0a1b2c3d.apk")),
        )
        // three, four: no every-second one is left behind, and no bare file name stays
        val four =
            "Files:\nMEDIA:/x/a.pdf\nMEDIA:/x/b.pdf\nMEDIA:/x/c.png\nMEDIA:/x/d.apk\nDone."
        assertEquals("Files:\nDone.", MediaTags.render(four))
        val rendered = MediaTags.render(four)
        for (name in listOf("a.pdf", "b.pdf", "c.png", "d.apk", "MEDIA:")) {
            assertFalse("'$name' left in the prose: $rendered", name in rendered)
        }
        // lines at the very start of the reply
        assertEquals("enjoy", MediaTags.render("MEDIA:/x/a.png\nMEDIA:/x/b.png\nenjoy"))
        // the sentence before the files keeps its own line break, as before
        assertEquals("saved.\n", MediaTags.render("saved.\nMEDIA:/x/a.pdf"))
    }
}
