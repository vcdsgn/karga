package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * Synthetic pictures for the tests and the captures: flat colours at the frames' ratios (F36.02, F36.06, and a
 * square for A2). Made here, pixel by pixel; nobody's artwork.
 */
internal object PictureFixtures {
    const val BLUE = 0xFF3B6BC4.toInt()
    const val RED = 0xFFC43B3B.toInt()
    const val GREEN = 0xFF2F8F5B.toInt()

    /** The wide picture of F36.02 and F36.06: 380 x 220 in the frame. [scale] multiplies both sides. */
    fun wide(colour: Int = BLUE, scale: Int = 1): ByteArray = png(380 * scale, 220 * scale, colour)

    /** The tall picture of F36.06: 120 x 192 in the frame. */
    fun tall(colour: Int = RED, scale: Int = 1): ByteArray = png(120 * scale, 192 * scale, colour)

    fun square(colour: Int = GREEN, scale: Int = 1): ByteArray = png(220 * scale, 220 * scale, colour)

    /**
     * The wide picture with a red band on each side and blue between. Zoomed about the centre and left there, only
     * blue shows; a pan brings a band back in from the side it was dragged towards, which is how a test can see a pan
     * (a flat colour has nothing to move).
     */
    fun banded(scale: Int = 1): ByteArray {
        val w = 380 * scale
        val h = 220 * scale
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(IntArray(w * h) { i -> val x = i % w; if (x < w / 4 || x >= w * 3 / 4) RED else BLUE }, 0, w, 0, 0, w, h)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compress refused" }
        return out.toByteArray()
    }

    fun png(width: Int, height: Int, colour: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(colour)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compress refused" }
        return out.toByteArray()
    }

    fun jpeg(width: Int, height: Int, colour: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(colour)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) { "JPEG compress refused" }
        return out.toByteArray()
    }

    /** Puts an EXIF orientation tag at the head of a JPEG, the way a camera does (as AttachPreviewTest does). */
    fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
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
