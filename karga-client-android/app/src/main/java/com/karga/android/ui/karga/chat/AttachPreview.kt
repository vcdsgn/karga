package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The longest edge of a tile's copy of a picture. A tile is 44 dp, so this covers the densest screen with room to
 * spare and keeps the copy at a few kilobytes.
 */
private const val PREVIEW_EDGE = 160

/**
 * A small copy of a picture for the attachment tiles (F19.03–F19.05), so the strip and the sent pill draw the photo
 * itself instead of the placeholder. The phone keeps only this, a few kilobytes against the megabytes of the original,
 * which is uploaded and then let go.
 *
 * Decoded by the platform alone: [ImageDecoder] from Android 9, which also turns a photo the camera stored sideways
 * (its EXIF orientation) upright; the older [BitmapFactory] below that. Null for anything that does not open as a
 * picture, and a tile then keeps its glyph. Runs off the main thread: opening a photo is not instant.
 */
internal fun picturePreview(bytes: ByteArray, maxEdge: Int = PREVIEW_EDGE): ByteArray? {
    val opened = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) openWithDecoder(bytes, maxEdge) else openWithFactory(bytes, maxEdge)
    } catch (unreadable: IOException) {
        null
    } catch (unreadable: OutOfMemoryError) {
        null
    } ?: return null
    val out = ByteArrayOutputStream()
    // a drawing with transparency (a screenshot, a logo) keeps it; a photo is written small
    val format = if (opened.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
    return if (opened.compress(format, 86, out)) out.toByteArray() else null
}

private fun openWithDecoder(bytes: ByteArray, maxEdge: Int): Bitmap? {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val longest = max(info.size.width, info.size.height)
        if (longest > maxEdge) {
            val shrink = maxEdge.toFloat() / longest
            decoder.setTargetSize((info.size.width * shrink).roundToInt(), (info.size.height * shrink).roundToInt())
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}

/** Android 8: reads the file at a fraction of its size, so a 12 MP photo is not opened whole. */
private fun openWithFactory(bytes: ByteArray, maxEdge: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val longest = max(bounds.outWidth, bounds.outHeight)
    if (longest <= 0) return null
    var sample = 1
    while (longest / (sample * 2) >= maxEdge) sample *= 2
    val opened = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val shrink = maxEdge.toFloat() / max(opened.width, opened.height)
    if (shrink >= 1f) return opened
    return Bitmap.createScaledBitmap(
        opened,
        (opened.width * shrink).roundToInt().coerceAtLeast(1),
        (opened.height * shrink).roundToInt().coerceAtLeast(1),
        true,
    )
}
