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
    fun `a quoted capture is a path only when it is shaped like one`() {
        // anchored, with a separator, in any case, with its own spaces: kept whole
        assertEquals(listOf("docs/report.pdf"), MediaTags.values("MEDIA:'docs/report.pdf'"))
        assertEquals(listOf("./notes/plan.md"), MediaTags.values("MEDIA:`./notes/plan.md`"))
        assertEquals(listOf("../out/a.PNG"), MediaTags.values("MEDIA:'../out/a.PNG'"))
        assertEquals(listOf("C:\\Users\\v\\a.csv"), MediaTags.values("MEDIA:\"C:\\Users\\v\\a.csv\""))
        assertEquals(listOf("~/shots/screen 2026 deep.png"), MediaTags.values("MEDIA:`~/shots/screen 2026 deep.png`"))
        // the whitespace around the content is not part of the path
        assertEquals(listOf("/tmp/a.png"), MediaTags.values("MEDIA:' /tmp/a.png '"))
        // no anchor and no separator: a bare word in quotes is prose, like a bare word without them
        assertEquals(emptyList<String>(), MediaTags.values("MEDIA:'report.md'"))
        assertEquals(emptyList<String>(), MediaTags.values("MEDIA:'important'"))
        // a separator but no deliverable extension is not a path in quotes. Unquoted, the same file still
        // delivers through the bare capture, which is where a file with an unknown extension belongs
        assertEquals(emptyList<String>(), MediaTags.values("MEDIA:'/x/a.exe'"))
        assertEquals(listOf("/x/a.exe"), MediaTags.values("MEDIA:/x/a.exe"))
        // a separator and an extension, but prose: a quoted capture cannot tell this one from `docs/report.pdf`
        assertEquals(listOf("see docs/report.pdf"), MediaTags.values("the MEDIA: \"see docs/report.pdf\" note"))
    }

    @Test
    fun `a tag after a mention in code is still found`() {
        // the first match runs from the mention's closing backtick to the next span's opening one, and names
        // nothing; the scan resumes inside the second span, where a real tag sits
        assertEquals(listOf("/x/a.png"), MediaTags.values("`MEDIA:` is the tag; `MEDIA:/x/a.png` ends the reply"))
        // the backtick left before the label is the second code span's own opening mark: the tag sat inside the
        // span, and a span's marks are not the tag's
        assertEquals(
            "`MEDIA:` is the tag; `a.png ends the reply",
            MediaTags.render("`MEDIA:` is the tag; `MEDIA:/x/a.png` ends the reply"),
        )
    }

    @Test
    fun `the newsletter relay payload yields exactly its five photos in order`() {
        // how Hermes appends several files at once: `MEDIA: /abs/path`, one line per file
        val text =
            "Today's issue attached.\n" +
                "MEDIA: /home/user/newsletter/2026-12-07/ab12cd34-01.jpg\n" +
                "MEDIA: /home/user/newsletter/2026-12-07/ab12cd34-02.jpg\n" +
                "MEDIA: /home/user/newsletter/2026-12-07/ab12cd34-03.webp\n" +
                "MEDIA: /home/user/newsletter/2026-12-07/ab12cd34-04.jpg\n" +
                "MEDIA: /home/user/newsletter/2026-12-07/ab12cd34-05.jpg\n"
        assertEquals(
            listOf(
                "/home/user/newsletter/2026-12-07/ab12cd34-01.jpg",
                "/home/user/newsletter/2026-12-07/ab12cd34-02.jpg",
                "/home/user/newsletter/2026-12-07/ab12cd34-03.webp",
                "/home/user/newsletter/2026-12-07/ab12cd34-04.jpg",
                "/home/user/newsletter/2026-12-07/ab12cd34-05.jpg",
            ),
            MediaTags.values(text),
        )
        assertEquals("Today's issue attached.\n", MediaTags.render(text))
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
    fun `a reply that mentions the tag in code grows no file out of the prose between two code spans`() {
        // V, 2026-12-07: two cards titled with these sentences, each "Couldn't download" — a claim for a sentence
        // can never succeed. The optional leading backtick ate the code span's opening one, and the quoted branch
        // ran from its closing backtick to the next span's opening backtick.
        val perPhoto =
            "It prints the posts as a relay payload with a `MEDIA:` line per photo. Sender checks and text " +
                "sanitising kept; `MEDIA:` is neutralised in the text."
        val perPost =
            "One `MEDIA:` line per post, email text marked untrusted). Telegram stays available behind `MEDIA:` " +
                "for the others."
        assertEquals(emptyList<String>(), MediaTags.values(perPhoto))
        assertEquals(emptyList<String>(), MediaTags.values(perPost))
        // and the prose is left as it was written
        assertEquals(perPhoto, MediaTags.render(perPhoto))
        assertEquals(perPost, MediaTags.render(perPost))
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
