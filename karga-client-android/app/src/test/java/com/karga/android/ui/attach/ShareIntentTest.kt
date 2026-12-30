package com.karga.android.ui.attach

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.text.SpannableString
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.karga.android.ui.chat.ATTACH_FAILED_REASON
import com.karga.android.ui.karga.chat.ATTACH_LIMIT_BYTES
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachCopy
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-20: what a share into Karga carries, from the intent to [ShareIntake] ([ShareIntent.read]), over files behind
 * Robolectric's content resolver: pictures and files in the order shared, the limit, what cannot be read, and the
 * text the way Android's share sheet sends it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShareIntentTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val files = ShareFiles()

    @Before
    fun install() = files.install(context)

    @After
    fun clear() = ShareIntake.clear()

    private fun send(vararg uris: Uri, type: String? = "image/jpeg"): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type?.let { setType(it) }
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))
        }

    private fun clip(intent: Intent, vararg uris: Uri): Intent = intent.apply {
        clipData = ClipData("shared", arrayOf(type ?: "*/*"), ClipData.Item(uris.first())).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
    }

    private fun sendMultiple(vararg uris: Uri, type: String? = "image/jpeg"): Intent =
        send(*uris, type = type).setAction(Intent.ACTION_SEND_MULTIPLE)

    /** Reads [intent] as the activity does, into a list of its own. */
    private fun read(intent: Intent): List<Shared> {
        val out = mutableListOf<Shared>()
        runBlocking { ShareIntent.read(context, intent) { out += it } }
        return out
    }

    /** Reads through the intake, as the activity offers it. */
    private fun readIntoIntake(intent: Intent): List<Shared> {
        runBlocking { ShareIntent.read(context, intent) }
        return ShareIntake.pending.value
    }

    @Test
    fun `one picture is read whole, with the name, size and type its provider declares`() {
        val uri = files.add("photos/one.jpg", byteArrayOf(1, 2, 3), name = "one.jpg", mime = "image/jpeg")
        val item = read(send(uri)).single() as Shared.Attachment
        assertEquals("one.jpg", item.name)
        assertEquals("3 B", item.size)
        assertEquals("image/jpeg", item.mime)
        assertEquals(KargaAttachKind.Image, item.kind)
        assertTrue(item.bytes.contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals("the stream was opened once", 1, files.opened(uri))
    }

    @Test
    fun `several files are read one after another, in the order shared`() {
        val first = files.add("a.jpg", byteArrayOf(1), name = "a.jpg")
        val second = files.add("b.png", byteArrayOf(2), name = "b.png", mime = "image/png")
        val third = files.add("c.pdf", byteArrayOf(3), name = "c.pdf", mime = "application/pdf")
        val items = read(clip(send(first, second, third), first, second, third))
        assertEquals(listOf("a.jpg", "b.png", "c.pdf"), items.map { (it as Shared.Attachment).name })
        assertEquals(listOf(KargaAttachKind.Image, KargaAttachKind.Image, KargaAttachKind.File), items.map { (it as Shared.Attachment).kind })
    }

    @Test
    fun `the eleventh file of one share is not read, and one item says so`() {
        val uris = (1..11).map { files.add("p$it.jpg", byteArrayOf(it.toByte()), name = "p$it.jpg") }
        val items = read(sendMultiple(*uris.toTypedArray()))
        assertEquals((1..10).map { "p$it.jpg" }, items.take(10).map { (it as Shared.Attachment).name })
        assertEquals(listOf(Shared.TooMany), items.drop(10))
        assertEquals("ten were opened", 1, files.opened(uris[9]))
        assertEquals("the eleventh never", 0, files.opened(uris[10]))
    }

    @Test
    fun `a file the provider declares over the limit is refused by that size, and its stream is never opened`() {
        val uri = files.add("big.jpg", byteArrayOf(1), name = "big.jpg", size = ATTACH_LIMIT_BYTES + 2 * 1024 * 1024)
        val item = read(send(uri)).single() as Shared.Refused
        assertEquals("big.jpg", item.name)
        assertEquals("12.0 MB", item.size)
        assertEquals("Too big · 12.0 MB, the limit is 10.0 MB", item.reason)
        assertEquals(KargaAttachKind.Image, item.kind)
        assertEquals("never opened", 0, files.opened(uri))
    }

    @Test
    fun `a file over the limit whose size nothing declared is read no further than the limit`() {
        val uri = files.zeros("endless.bin", length = ATTACH_LIMIT_BYTES * 3, name = "endless.bin")
        val item = read(send(uri, type = "*/*")).single() as Shared.Refused
        assertEquals("endless.bin", item.name)
        assertEquals("its size is not known", "", item.size)
        assertEquals("Too big · over 10.0 MB", item.reason)
        assertEquals(KargaAttachCopy.moreThanLimit("10.0 MB"), item.reason)
        assertEquals("the limit and one byte more", ATTACH_LIMIT_BYTES + 1, files.read(uri))
        assertTrue("and the stream is closed there", files.streams.getValue(uri.toString()).single().closed)
    }

    @Test
    fun `a file whose stream will not open is refused as unreadable, by its name`() {
        val uri = files.unopenable("gone.jpg", name = "gone.jpg")
        val item = read(send(uri)).single() as Shared.Refused
        assertEquals("gone.jpg", item.name)
        assertEquals(ATTACH_FAILED_REASON, item.reason)
        assertEquals(KargaAttachKind.Image, item.kind)
    }

    @Test
    fun `a provider that throws when asked, and refuses the stream, is refused too`() {
        val uri = files.refusing("locked.jpg", name = "locked.jpg")
        files.throwsOnQuery = true
        val item = read(send(uri)).single() as Shared.Refused
        assertEquals("locked.jpg", item.name)
        assertEquals(ATTACH_FAILED_REASON, item.reason)
    }

    @Test
    fun `a file URI is refused without being read, though the file is there`() {
        // a file URI could name one of Karga's own files, so none is read whatever it names
        val uri = files.diskFile(context, "own.txt", byteArrayOf(9, 9, 9))
        val item = read(send(uri)).single() as Shared.Refused
        assertEquals("own.txt", item.name)
        assertEquals(ATTACH_FAILED_REASON, item.reason)
    }

    @Test
    fun `the type is the provider's, else the share's own when it names one, else no known type`() {
        val plain = files.add("doc.pdf", byteArrayOf(1), name = "doc.pdf", mime = "application/pdf")
        val untold = files.add("doc2", byteArrayOf(1), name = "doc2", mime = null)
        val any = files.add("doc3", byteArrayOf(1), name = "doc3", mime = null)
        val items = read(clip(send(plain, untold, any, type = "application/pdf"), plain, untold, any))
        assertEquals("the provider's, else the share's", listOf("application/pdf", "application/pdf", "application/pdf"), items.map { (it as Shared.Attachment).mime })
        // a wildcard names no type: the file is one of no known type, and goes as a file
        val wildcard = read(send(any, type = "*/*")).single() as Shared.Attachment
        assertEquals("application/octet-stream", wildcard.mime)
        assertEquals(KargaAttachKind.File, wildcard.kind)
        val picture = read(send(untold, type = "image/png")).single() as Shared.Attachment
        assertEquals(KargaAttachKind.Image, picture.kind)
    }

    @Test
    fun `a name the provider gives none is the URI's last segment`() {
        val plain = files.add("folder/photo-1.jpg", byteArrayOf(1), name = null)
        assertEquals("photo-1.jpg", (read(send(plain)).single() as Shared.Attachment).name)
    }

    @Test
    fun `text alone is shared as text`() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.com/a")
        assertEquals(listOf(Shared.Text("https://example.com/a")), read(intent))
    }

    @Test
    fun `a subject comes before the text on a line of its own`() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "A page")
            .putExtra(Intent.EXTRA_TEXT, "https://example.com/a")
        assertEquals(listOf(Shared.Text("A page\nhttps://example.com/a")), read(intent))
    }

    @Test
    fun `a subject the text already contains is not repeated`() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "A page")
            .putExtra(Intent.EXTRA_TEXT, "Read A page now")
        assertEquals(listOf(Shared.Text("Read A page now")), read(intent))
    }

    @Test
    fun `a subject alone is text only when nothing is shared with it`() {
        val link = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "  ")
        assertEquals("a blank subject is no text", emptyList<Shared>(), read(link))
        val title = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Notes")
        assertEquals(listOf(Shared.Text("Notes")), read(title))
        // a gallery puts a title there, beside its pictures
        val uri = files.add("gallery.jpg", byteArrayOf(1), name = "gallery.jpg")
        val items = read(send(uri).putExtra(Intent.EXTRA_SUBJECT, "Holiday"))
        assertEquals("only the picture: the title is no text", emptyList<Shared.Text>(), items.filterIsInstance<Shared.Text>())
        assertEquals("gallery.jpg", (items.single() as Shared.Attachment).name)
    }

    @Test
    fun `text and a picture are both shared, the text first`() {
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        val items = read(send(uri).putExtra(Intent.EXTRA_TEXT, "see this"))
        assertEquals(Shared.Text("see this"), items[0])
        assertEquals("page.jpg", (items[1] as Shared.Attachment).name)
    }

    @Test
    fun `SEND_MULTIPLE with EXTRA_STREAM and no clip shares every stream`() {
        val first = files.add("m1.jpg", byteArrayOf(1), name = "m1.jpg")
        val second = files.add("m2.jpg", byteArrayOf(2), name = "m2.jpg")
        val items = read(sendMultiple(first, second))
        assertEquals(listOf("m1.jpg", "m2.jpg"), items.map { (it as Shared.Attachment).name })
    }

    @Test
    fun `SEND_MULTIPLE with a list of texts joins them by newlines`() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")
            .putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, ArrayList<CharSequence>(listOf("one", "two")))
        assertEquals(listOf(Shared.Text("one\ntwo")), read(intent))
    }

    @Test
    fun `the same URI shared twice is read once`() {
        val uri = files.add("same.jpg", byteArrayOf(1), name = "same.jpg")
        val items = read(clip(send(uri), uri, uri))
        assertEquals(1, items.size)
        assertEquals(1, files.opened(uri))
    }

    @Test
    fun `an intent with nothing to share offers nothing`() {
        assertTrue(read(Intent(Intent.ACTION_SEND).setType("*/*")).isEmpty())
        assertTrue(read(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "   ")).isEmpty())
        // a clip of text names no file, and the text itself is not read from the clip
        val text = Intent(Intent.ACTION_SEND).setType("text/plain").apply { clipData = ClipData.newPlainText("shared", "hi") }
        assertTrue(read(text).isEmpty())
    }

    /**
     * A copy of [intent] whose extras throw as they are read, as ones holding a class this app has not do on a phone
     * ([BadParcelableException] from [Bundle.get]). Robolectric's parcel does not fail on a missing class, so the
     * intent answers with the fault itself where the reader meets it.
     */
    private fun unreadable(intent: Intent): Intent = object : Intent(intent) {
        override fun getExtras(): Bundle = throw BadParcelableException("Parcelable encountered ClassNotFoundException reading a Serializable object (name = com.example.stranger.Missing)")
    }

    @Test
    fun `an intent whose extras hold a class this app has not shares nothing`() {
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        val intent = unreadable(send(uri).putExtra(Intent.EXTRA_TEXT, "see this"))
        // the fault the reader guards against: the extras throw as they are read
        assertThrows(BadParcelableException::class.java) { intent.extras }
        assertTrue(read(intent).isEmpty())
        assertEquals("its stream is never asked for", 0, files.opened(uri))
        assertTrue(ShareIntent.urisOf(intent).isEmpty())
        assertNull(ShareIntent.textOf(intent, files = false))
        assertTrue(readIntoIntake(intent).isEmpty())
    }

    @Test
    fun `a subject that is any CharSequence counts, as the text does`() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, SpannableString("A page"))
            .putExtra(Intent.EXTRA_TEXT, StringBuilder("https://example.com/a") as CharSequence)
        assertEquals(listOf(Shared.Text("A page\nhttps://example.com/a")), read(intent))
    }

    @Test
    fun `what is read is offered to the intake as it comes, the text first and in order`() {
        val uri = files.add("page.jpg", byteArrayOf(1), name = "page.jpg")
        val items = readIntoIntake(send(uri).putExtra(Intent.EXTRA_TEXT, "see this"))
        assertEquals(Shared.Text("see this"), items[0])
        assertEquals("page.jpg", (items[1] as Shared.Attachment).name)
    }
}
