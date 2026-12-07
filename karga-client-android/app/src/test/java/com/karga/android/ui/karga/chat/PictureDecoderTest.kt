package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import android.util.Base64
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Flow 36, task 7: a received picture is decoded off the main thread from its cache file, to the size its block
 * needs, by the platform alone: ImageDecoder from Android 9, BitmapFactory with inSampleSize on 8.0 and 8.1, a
 * camera's EXIF orientation honoured on both. Bytes that are no picture say so; a file that cannot be read is a
 * failure a Retry can ask again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class PictureDecoderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(bytes: ByteArray, name: String): File = tmp.newFile(name).apply { writeBytes(bytes) }

    /** Both platform paths. The BitmapFactory one is Android 8's, run here on the same bytes. */
    private fun paths(): List<Pair<String, PictureDecoder>> = listOf(
        "ImageDecoder" to ImageDecoderPictureDecoder(),
        "BitmapFactory" to BitmapFactoryPictureDecoder(),
    )

    private val column = PictureTarget { _, _ -> PictureBox(1140, 1140) }

    /** The chat's rule for a 412 dp phone at 3x: the column for a wide or square picture, 192 dp for a tall one. One instance: the keep knows a size by its target. */
    private val chat = PictureTargets.inline(columnPx = 1140, tallPx = 576)

    @org.junit.Before
    fun warmThePlatformDecoder() = PictureFixtures.warmPlatformDecoder()

    @Test
    fun `fitted keeps the ratio inside the box and never upscales`() {
        assertEquals(PictureBox(1140, 660), fitted(3800, 2200, PictureBox(1140, 1140)))
        assertEquals("no upscaling", PictureBox(600, 600), fitted(600, 600, PictureBox(1140, 1140)))
        assertEquals(PictureBox(144, 192), fitted(300, 400, PictureBox(192, 192)))
        assertEquals("the cap on the longer edge wins", PictureBox(570, 570), fitted(3800, 3800, PictureBox(1140, 1140), maxEdge = 570))
        assertEquals(PictureBox(1, 1), fitted(3, 3, PictureBox(1, 1)))
    }

    @Test
    fun `the chat's target box is the column for a wide or square picture and 192 dp for a tall one`() {
        assertEquals(PictureBox(1140, 1140), chat.box(380, 220))
        assertEquals(PictureBox(1140, 1140), chat.box(600, 600))
        assertEquals("tall: 192 dp at 3x", PictureBox(576, 576), chat.box(120, 192))
    }

    @Test
    fun `the viewer's target box is twice the viewport`() {
        val viewer = PictureTargets.viewer(viewportWidth = 1236, viewportHeight = 2385)
        assertEquals(PictureBox(2472, 4770), viewer.box(412, 659))
        // twice the fit of a 3800 x 2200 picture in 1236 x 2385, with its longer edge held to 2560
        val decoded = ImageDecoderPictureDecoder().decode(file(PictureFixtures.jpeg(3800, 2200, PictureFixtures.BLUE), "wide.jpg"), viewer, maxEdge = 2560)
        val bitmap = (decoded as PictureDecode.Decoded).bitmap
        assertEquals(2472, bitmap.width)
        assertEquals(1431, bitmap.height)
    }

    @Test
    fun `a wide picture decodes to the width of its column at its own ratio`() {
        val file = file(PictureFixtures.jpeg(3800, 2200, PictureFixtures.BLUE), "wide.jpg")
        for ((name, decoder) in paths()) {
            val bitmap = (decoder.decode(file, chat) as PictureDecode.Decoded).bitmap
            assertEquals("$name: the column's width", 1140, bitmap.width)
            assertEquals("$name: its own ratio", 660, bitmap.height)
        }
    }

    @Test
    fun `a square picture decodes to the full width`() {
        val file = file(PictureFixtures.png(2400, 2400, PictureFixtures.GREEN), "square.png")
        for ((name, decoder) in paths()) {
            val bitmap = (decoder.decode(file, chat) as PictureDecode.Decoded).bitmap
            assertEquals("$name: the column's width", 1140, bitmap.width)
            assertEquals("$name: square", 1140, bitmap.height)
        }
    }

    @Test
    fun `a tall picture decodes 192 dp high at its ratio, and a camera's sideways file is turned upright`() {
        // a camera writes a portrait shot as a landscape file and turns it with its EXIF tag; 6 is a quarter turn
        val file = file(PictureFixtures.withOrientation(PictureFixtures.jpeg(1200, 600, PictureFixtures.RED), 6), "portrait.jpg")
        for ((name, decoder) in paths()) {
            val bitmap = (decoder.decode(file, chat) as PictureDecode.Decoded).bitmap
            assertEquals("$name: upright, 192 dp high at 3x", 576, bitmap.height)
            assertEquals("$name: at its own ratio", 288, bitmap.width)
        }
    }

    @Test
    fun `a small picture is not blown up`() {
        val file = file(PictureFixtures.png(50, 80, PictureFixtures.RED), "small.png")
        for ((name, decoder) in paths()) {
            val bitmap = (decoder.decode(file, chat) as PictureDecode.Decoded).bitmap
            assertEquals("$name: as it is", 50, bitmap.width)
            assertEquals("$name: as it is", 80, bitmap.height)
        }
    }

    @Test
    fun `a png, a jpeg and a gif open`() {
        val files = listOf(
            file(PictureFixtures.png(64, 48, PictureFixtures.BLUE), "a.png"),
            file(PictureFixtures.jpeg(64, 48, PictureFixtures.RED), "a.jpg"),
            // a 1 x 1 gif, as a browser's clear pixel is written
            file(Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", Base64.DEFAULT), "a.gif"),
        )
        for ((name, decoder) in paths()) {
            for (file in files) {
                val result = decoder.decode(file, PictureTarget { _, _ -> PictureBox(64, 64) })
                assertTrue("$name: ${file.name} opens, got $result", result is PictureDecode.Decoded)
            }
        }
    }

    @Test
    fun `bytes that hold no picture are not a picture, on either path`() {
        val notPictures = listOf(
            file("size,name\n12 KB,notes.txt\n".toByteArray(), "notes.png"),
            file(ByteArray(0), "empty.png"),
        )
        for ((name, decoder) in paths()) {
            for (file in notPictures) assertEquals("$name: ${file.name}", PictureDecode.NotAPicture, decoder.decode(file, chat))
        }
    }

    @Test
    fun `a file that cannot be read is a failure a Retry can ask again`() {
        val missing = File(tmp.root, "gone.png")
        for ((name, decoder) in paths()) {
            val result = decoder.decode(missing, chat)
            assertTrue("$name: $result", result is PictureDecode.Failed)
        }
    }

    @Test
    fun `on Android 9 and up the platform decoder is ImageDecoder`() {
        assertTrue(KargaPictureDecoders.platform() is ImageDecoderPictureDecoder)
    }

    @Test
    fun `the chat's decoder keeps what it decoded, by file, by size and by what the file holds`() {
        val counting = object : PictureDecoder {
            var calls = 0
            override fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode {
                calls++
                return PictureDecode.Decoded(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888))
            }
        }
        val cached = CachingPictureDecoder(counting, maxBytes = 1 shl 20)
        val file = file(PictureFixtures.png(8, 8, PictureFixtures.BLUE), "kept.png")
        val first = (cached.decode(file, chat) as PictureDecode.Decoded).bitmap
        assertSame("a second ask is answered from the keep", first, (cached.decode(file, chat) as PictureDecode.Decoded).bitmap)
        assertEquals(1, counting.calls)
        cached.decode(file, column)
        assertEquals("another size is another decode", 2, counting.calls)
        // the same rule, asked as another instance, is still this picture's size: one more decode, not a wrong answer
        cached.decode(file, PictureTargets.inline(columnPx = 1140, tallPx = 576))
        assertEquals(3, counting.calls)
        file.writeBytes(PictureFixtures.png(9, 9, PictureFixtures.RED))
        cached.decode(file, chat)
        assertEquals("a file that changed is decoded again", 4, counting.calls)
    }

    @Test
    fun `nothing the keep cannot use is kept`() {
        val answers = ArrayDeque(listOf<PictureDecode>(PictureDecode.NotAPicture, PictureDecode.Failed("io"), PictureDecode.Decoded(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))))
        val decoder = PictureDecoder { _, _, _ -> answers.removeFirst() }
        val cached = CachingPictureDecoder(decoder, maxBytes = 1 shl 20)
        val file = file(ByteArray(4), "x.png")
        assertEquals(PictureDecode.NotAPicture, cached.decode(file, chat))
        assertEquals(PictureDecode.Failed("io"), cached.decode(file, chat))
        assertTrue(cached.decode(file, chat) is PictureDecode.Decoded)
        assertTrue("the third answer was asked for, not remembered", answers.isEmpty())
    }
}
