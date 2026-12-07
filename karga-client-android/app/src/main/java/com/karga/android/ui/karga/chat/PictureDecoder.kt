package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/** A size in pixels. */
internal data class PictureBox(val width: Int, val height: Int)

/** What came of opening a received picture's bytes (Flow 36, task 7). */
internal sealed interface PictureDecode {
    /** The picture, upright, at the size its target asked for. */
    data class Decoded(val bitmap: Bitmap) : PictureDecode

    /**
     * The bytes hold no picture the platform opens: the path stays the file card it was (svg, tiff, a file a
     * deliverable extension names but something else fills).
     */
    data object NotAPicture : PictureDecode

    /** The picture could not be read here (its file is gone or short, memory ran out): a Retry asks again. */
    data class Failed(val reason: String) : PictureDecode
}

/**
 * The box, in pixels, that a picture of [width] x [height] (upright) is decoded into. Its own ratio is kept inside
 * the box; nothing is blown up.
 */
internal fun interface PictureTarget {
    fun box(width: Int, height: Int): PictureBox
}

internal object PictureTargets {
    /** The chat (F36.02, F36.06, A2): a wide or square picture fills the column, a tall one is [tallPx] high. */
    fun inline(columnPx: Int, tallPx: Int): PictureTarget = PictureTarget { width, height ->
        if (width >= height) PictureBox(columnPx, columnPx) else PictureBox(tallPx, tallPx)
    }

    /**
     * The viewer: twice the picture's fit, so the double-tap's 2x (F36.05) is crisp. A page is one picture, so the
     * longer edge is held to [KargaPictureDecoders.VIEWER_MAX_EDGE] by the decoder.
     */
    fun viewer(viewportWidth: Int, viewportHeight: Int): PictureTarget = PictureTarget { _, _ -> PictureBox(viewportWidth * 2, viewportHeight * 2) }
}

/** Opens a received picture from its cache file. Never throws: what cannot be read is [PictureDecode.Failed]. */
internal fun interface PictureDecoder {
    /** Decodes [file] into the box [target] gives it, its longer edge no more than [maxEdge]. */
    fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode
}

/** The same, with no cap on the longer edge: what the chat's blocks ask for. */
internal fun PictureDecoder.decode(file: File, target: PictureTarget): PictureDecode = decode(file, target, Int.MAX_VALUE)

/**
 * The size a picture of [width] x [height] takes inside [box]: its own ratio, never larger than it is, and its
 * longer edge no more than [maxEdge].
 */
internal fun fitted(width: Int, height: Int, box: PictureBox, maxEdge: Int = Int.MAX_VALUE): PictureBox {
    var scale = minOf(box.width.toFloat() / width, box.height.toFloat() / height, 1f)
    val longest = maxOf(width, height)
    if (maxEdge < longest) scale = minOf(scale, maxEdge.toFloat() / longest)
    return PictureBox(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
}

/** No larger than the box the target gives it: the decoders are told their size, this makes sure of it. */
internal fun withinBox(bitmap: Bitmap, target: PictureTarget, maxEdge: Int): Bitmap {
    val wanted = fitted(bitmap.width, bitmap.height, target.box(bitmap.width, bitmap.height), maxEdge)
    if (bitmap.width <= wanted.width && bitmap.height <= wanted.height) return bitmap
    return Bitmap.createScaledBitmap(bitmap, wanted.width, wanted.height, true)
}

internal object KargaPictureDecoders {
    /**
     * The viewer's longest edge in pixels. Twice the fit covers every phone up to about 3x density, so the double-tap
     * is crisp there, and one page stays a handful of megabytes rather than a camera's whole frame.
     */
    const val VIEWER_MAX_EDGE = 2560

    /** What the chat keeps of what it decoded: a conversation's worth of blocks, so one scrolled back into view does not decode again. */
    const val CHAT_KEEP_BYTES = 32 * 1024 * 1024

    /** The platform's own decoder for this phone: ImageDecoder from Android 9, BitmapFactory with inSampleSize on 8.0 and 8.1. */
    fun platform(): PictureDecoder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ImageDecoderPictureDecoder() else BitmapFactoryPictureDecoder()

    /** The chat's decoder: the platform's, keeping what it decoded by file and by size. */
    fun cached(delegate: PictureDecoder = platform(), maxBytes: Int = CHAT_KEEP_BYTES): PictureDecoder = CachingPictureDecoder(delegate, maxBytes)
}

/** What the chat decodes with, for as long as the chat is open: the platform's decoder behind a keep of what it decoded. */
@Composable
internal fun rememberChatPictureDecoder(): PictureDecoder = remember { KargaPictureDecoders.cached() }

/**
 * Android 9 and up: [ImageDecoder], which decodes straight to the target size and turns a camera's EXIF orientation
 * upright itself: the size it reports in the header is the size the picture will stand at, and the target is taken
 * in that space too. Its own verdict separates bytes that are no picture ([PictureDecode.NotAPicture]) from a read
 * that failed ([PictureDecode.Failed]).
 */
internal class ImageDecoderPictureDecoder : PictureDecoder {
    override fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode = try {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            val wanted = fitted(width, height, target.box(width, height), maxEdge)
            if (wanted.width != width || wanted.height != height) decoder.setTargetSize(wanted.width, wanted.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        PictureDecode.Decoded(withinBox(bitmap, target, maxEdge))
    } catch (broken: ImageDecoder.DecodeException) {
        // SOURCE_MALFORMED_DATA (read here on the platform's own native decoder): no codec opens these bytes, so they
        // are no picture, or a damaged one, and the path keeps its file card. SOURCE_INCOMPLETE or SOURCE_EXCEPTION is a
        // read that failed: a tap asks for the bytes again.
        if (broken.error == ImageDecoder.DecodeException.SOURCE_MALFORMED_DATA) {
            PictureDecode.NotAPicture
        } else {
            PictureDecode.Failed(broken.message ?: "decode error ${broken.error}")
        }
    } catch (unreadable: IOException) {
        // the file could not be opened at all (it is gone): a tap fetches it again
        PictureDecode.Failed(unreadable.message ?: unreadable.javaClass.simpleName)
    } catch (oom: OutOfMemoryError) {
        PictureDecode.Failed("out of memory")
    } catch (fault: Exception) {
        PictureDecode.Failed(fault.message ?: fault.javaClass.simpleName)
    }
}

/**
 * Android 8.0 and 8.1: [BitmapFactory] reads the bounds first, then the file at a fraction of its size
 * (`inSampleSize` is a power of two, so the result is cut to the target afterwards), and the EXIF orientation is
 * applied by hand. Run on later systems by its test, on the same bytes.
 */
internal class BitmapFactoryPictureDecoder : PictureDecoder {
    override fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode {
        if (!file.isFile || !file.canRead()) return PictureDecode.Failed("unreadable: ${file.name}")
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return PictureDecode.NotAPicture
            val orientation = orientationOf(file)
            val turned = orientation == ExifInterface.ORIENTATION_TRANSPOSE || orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE || orientation == ExifInterface.ORIENTATION_ROTATE_270
            // the picture as it will stand: the tag's quarter turns swap its sides
            val width = if (turned) bounds.outHeight else bounds.outWidth
            val height = if (turned) bounds.outWidth else bounds.outHeight
            val wanted = fitted(width, height, target.box(width, height), maxEdge)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= wanted.width && bounds.outHeight / (sample * 2) >= wanted.height) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val opened = BitmapFactory.decodeFile(file.path, options) ?: return PictureDecode.NotAPicture
            val upright = upright(opened, orientation)
            PictureDecode.Decoded(withinBox(upright, target, maxEdge))
        } catch (oom: OutOfMemoryError) {
            PictureDecode.Failed("out of memory")
        } catch (fault: RuntimeException) {
            PictureDecode.Failed(fault.message ?: fault.javaClass.simpleName)
        }
    }

    private fun orientationOf(file: File): Int = try {
        // these two systems read the tag from JPEG alone; later ones do more, and use ImageDecoder anyway
        ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (unreadable: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    }

    /** Turns a bitmap the way its EXIF orientation says a camera stored it. */
    private fun upright(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(270f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}

/**
 * Keeps what it decoded, by file, by what the file holds and by the size asked for, so a block scrolled out of view
 * and back is drawn at once instead of saying "Loading picture…" again. A bitmap is never recycled here: a block
 * may still be drawing it.
 */
internal class CachingPictureDecoder(private val delegate: PictureDecoder, maxBytes: Int) : PictureDecoder {
    /** The file, by path and by what it holds now, and the size asked for. A target is compared by reference: two asks for the same size share one target. */
    private data class Ask(val path: String, val length: Long, val modified: Long, val target: PictureTarget, val maxEdge: Int)

    private val keep = object : LruCache<Ask, Bitmap>(maxBytes) {
        override fun sizeOf(key: Ask, value: Bitmap): Int = value.allocationByteCount
    }

    override fun decode(file: File, target: PictureTarget, maxEdge: Int): PictureDecode {
        val ask = Ask(file.path, file.length(), file.lastModified(), target, maxEdge)
        keep.get(ask)?.let { return PictureDecode.Decoded(it) }
        return when (val result = delegate.decode(file, target, maxEdge)) {
            is PictureDecode.Decoded -> { keep.put(ask, result.bitmap); result }
            else -> result
        }
    }
}
