package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import java.io.File
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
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
     * The wide picture with the frames' own subject, a valley at sundown (F36.02, F36.03, F36.06): flat shapes in the
     * illustration's colours, a tan sky, a low sun, three ridges and the water's lines. Drawn here, as a gesture at
     * the frame so a capture can be set beside it; nobody's artwork. 760 x 440, the frame's 380 x 220 at 2x.
     */
    fun valley(): ByteArray = landscape(760, 440)

    /** The tall picture with the same subject: 480 x 768, the frame's 120 x 192 at 4x. */
    fun river(): ByteArray = landscape(480, 768)

    private fun landscape(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val w = width.toFloat()
        val h = height.toFloat()
        fun ridge(colour: Int, vararg points: Pair<Float, Float>) {
            paint.color = colour
            val path = Path()
            points.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
            path.lineTo(w, h)
            path.lineTo(0f, h)
            path.close()
            canvas.drawPath(path, paint)
        }
        canvas.drawColor(0xFFE7C895.toInt())
        paint.color = 0xFFCE6946.toInt()
        canvas.drawCircle(w * 0.7f, h * 0.29f, h * 0.14f, paint)
        ridge(
            0xFF929B81.toInt(),
            0f to h * 0.45f, w * 0.08f to h * 0.34f, w * 0.16f to h * 0.42f, w * 0.22f to h * 0.36f, w * 0.34f to h * 0.47f,
            w * 0.44f to h * 0.27f, w * 0.54f to h * 0.43f, w * 0.62f to h * 0.37f, w * 0.74f to h * 0.49f, w * 0.84f to h * 0.32f,
            w * 0.92f to h * 0.42f, w to h * 0.36f,
        )
        ridge(
            0xFF526F66.toInt(),
            0f to h * 0.59f, w * 0.12f to h * 0.53f, w * 0.24f to h * 0.61f, w * 0.4f to h * 0.54f, w * 0.53f to h * 0.62f,
            w * 0.68f to h * 0.55f, w * 0.84f to h * 0.63f, w to h * 0.54f,
        )
        ridge(
            0xFF314E4C.toInt(),
            0f to h * 0.68f, w * 0.16f to h * 0.65f, w * 0.34f to h * 0.71f, w * 0.55f to h * 0.66f, w * 0.79f to h * 0.72f, w to h * 0.67f,
        )
        paint.color = 0xFF75866E.toInt()
        var y = h * 0.75f
        while (y < h) {
            canvas.drawRect(0f, y, w, y + h * 0.0045f, paint)
            y += h * 0.025f
        }
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compress refused" }
        return out.toByteArray()
    }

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

    /**
     * Decodes one tiny picture on the calling thread. Call it before a test that shows pictures.
     *
     * Why: the platform's decoder opens a file through its file descriptor, and the framework's JNI code looks its
     * constants up on the process's first such call. An app process inherits that lookup from the zygote. Under
     * Robolectric nothing has done it yet, and two decodes that start in the same millisecond (a reply's two
     * pictures, fetched together) race it: the loser's lookup fails, the runtime logs a fatal, and the test JVM
     * aborts, leaving no failing test to show for it. One decode first, on one thread, makes every later one safe.
     * It is done for every test, not once: a suite may run in more than one sandbox, and each has its own copy.
     */
    fun warmPlatformDecoder() {
        val file = File(File(System.getProperty("java.io.tmpdir"), "karga-picture-warmup"), "warm.png")
        try {
            file.parentFile!!.mkdirs()
            file.writeBytes(png(2, 2, BLUE))
            KargaPictureDecoders.platform().decode(file, PictureTarget { _, _ -> PictureBox(2, 2) })
        } finally {
            file.delete()
            file.parentFile?.delete()
        }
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
