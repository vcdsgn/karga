package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.theme.KargaTokenColors
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The copy of a picture that the attachment tiles draw (F19.03–F19.05), on the platform decoders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class AttachPreviewTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `a photo becomes a small copy for the tiles`() {
        val copy = copyOf(picture(2400, 1600, 0xFFC43B3B.toInt(), Bitmap.CompressFormat.JPEG))
        val opened = BitmapFactory.decodeByteArray(copy, 0, copy.size)
        assertEquals(160, opened.width)
        assertEquals(107, opened.height)
        val seen = opened.getPixel(80, 53)
        assertTrue(
            "the photo's colour survives: #%08x".format(seen),
            AndroidColor.red(seen) > 180 && AndroidColor.green(seen) < 90 && AndroidColor.blue(seen) < 90,
        )
        assertTrue("a few kilobytes, not the photo's megabytes: ${copy.size}", copy.size < 32_000)
    }

    @Test
    fun `a photo the camera stored sideways is turned upright`() {
        // a camera writes a portrait shot as a landscape file and turns it with its EXIF tag; 6 is a quarter turn
        val sideways = picture(120, 60, 0xFF3B6BC4.toInt(), Bitmap.CompressFormat.JPEG)
        val copy = copyOf(withOrientation(sideways, 6))
        val opened = BitmapFactory.decodeByteArray(copy, 0, copy.size)
        assertEquals(60, opened.width)
        assertEquals(120, opened.height)
    }

    @Test
    fun `a drawing with transparency keeps it`() {
        val copy = copyOf(picture(64, 64, 0x00000000, Bitmap.CompressFormat.PNG))
        // a photo would be written as a JPEG (ff d8); a drawing stays a PNG (89 50 4e 47)
        assertEquals("89504e47", copy.take(4).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `something that is not a picture gives no copy`() {
        assertNull(picturePreview("size,name\n12 KB,notes.txt\n".toByteArray()))
        assertNull(picturePreview(ByteArray(0)))
    }

    @Test
    fun `the sent pill shows the picture in its tile`() {
        val copy = copyOf(picture(2400, 1600, 0xFFC43B3B.toInt(), Bitmap.CompressFormat.JPEG))
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaSentAttachment(KargaAttachment("rack.jpg", "2.4 MB", KargaAttachKind.Image, KargaAttachState.Ready, copy))
            }
        }
        compose.onNodeWithText("rack.jpg").assertIsDisplayed()
        val pill = compose.onNodeWithTag(SENT_ATTACHMENT_TAG).captureToImage().toPixelMap()
        // the tile: the frame's 1 dp stroke, 6 dp padding, then 22 dp to its centre
        val centre = ((1 + 6 + 22) * compose.density.density).toInt()
        val seen = pill[centre, centre]
        assertTrue(
            "the tile is the photo, not the placeholder: $seen",
            seen.red > 0.6f && seen.green < 0.45f && seen.blue < 0.45f,
        )
    }

    private fun copyOf(bytes: ByteArray): ByteArray = requireNotNull(picturePreview(bytes)) { "no copy was made" }

    private fun picture(width: Int, height: Int, colour: Int, format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(colour)
        val out = ByteArrayOutputStream()
        bitmap.compress(format, 92, out)
        return out.toByteArray()
    }

    /** Puts an EXIF orientation tag at the head of a JPEG, the way a camera does. */
    private fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        // TIFF in little endian: the header, then one entry (tag 0x0112, a short, value = the orientation)
        val tiff = byteArrayOf(
            'I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00,
            0x01, 0x00, 0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, orientation.toByte(), 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        val body = "Exif\u0000\u0000".toByteArray() + tiff
        val length = body.size + 2
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + body + jpeg.copyOfRange(2, jpeg.size)
    }
}
