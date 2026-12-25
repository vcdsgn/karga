package com.karga.android.ui.attach

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.karga.android.ui.chat.ATTACH_FAILED_REASON
import com.karga.android.ui.karga.chat.ATTACH_LIMIT_BYTES
import com.karga.android.ui.karga.chat.KargaAttachCopy
import com.karga.android.ui.karga.chat.attachmentSizeLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * What came of reading a picked, captured or shared file ([FileAttachLoader.read]): its bytes, or exactly why there
 * are none. Never silent: every outcome names the file.
 */
sealed interface StageFileResult {
    /** Read whole: the bytes are the phone's. */
    data class Read(val name: String, val mime: String, val bytes: ByteArray) : StageFileResult

    /** A file that was not read: [name] is what its tile shows. */
    sealed interface NotRead : StageFileResult {
        val name: String
    }

    /** Over the limit: [size] as the provider declared it, or null when only "more than the limit" is known. */
    data class TooLarge(override val name: String, val size: Long?) : NotRead

    /** Not a `content:` URI, or no stream would open for it (no provider answers, it moved, its grant is gone). */
    data class Unreadable(override val name: String) : NotRead
}

/** A file that was not read, as the composer refuses it (F19.06): its tile's name and size, and the reason it shows. */
internal data class RefusedFile(val name: String, val size: String, val reason: String)

/** The composer's refusal of a file [FileAttachLoader.read] did not read. */
internal fun StageFileResult.NotRead.refused(): RefusedFile =
    when (this) {
        is StageFileResult.TooLarge -> RefusedFile(
            name,
            size?.let(::attachmentSizeLabel).orEmpty(),
            if (size == null) KargaAttachCopy.moreThanLimit(attachmentSizeLabel(ATTACH_LIMIT_BYTES))
            else KargaAttachCopy.tooLarge(attachmentSizeLabel(size), attachmentSizeLabel(ATTACH_LIMIT_BYTES)),
        )
        is StageFileResult.Unreadable -> RefusedFile(name, "", ATTACH_FAILED_REASON)
    }

/**
 * The one reader of a file the composer takes (F19): the picker's and the camera's, and a share into Karga (BL-20).
 * The query, the type and the read all run on [Dispatchers.IO]. Only `content:` URIs are read: a `file:` URI could
 * name one of Karga's own files. A size the provider declares over [ATTACH_LIMIT_BYTES] is refused without the stream
 * being opened; otherwise at most limit + 1 bytes are read, so a larger file never loads whole (the whole base64
 * payload must fit one WebSocket frame through the sidecar, 16 MiB). The bytes are read raw, with no re-encode: the
 * agent gets the file itself. Any failure but cancellation makes the file unreadable.
 */
object FileAttachLoader {
    /** The name of a file whose provider gives none and whose URI has no last segment. */
    const val UNNAMED = "attachment"

    /**
     * Reads [uri]. [declaredMime] is the type a share said of it, for a provider that names none: a type with a `*`
     * stands for none.
     */
    suspend fun read(context: Context, uri: Uri, declaredMime: String? = null): StageFileResult =
        withContext(Dispatchers.IO) {
            val name = uri.lastPathSegment ?: UNNAMED
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext StageFileResult.Unreadable(name)
            val resolver = context.contentResolver
            val shown = displayName(resolver, uri) ?: name
            val declared = declaredSize(resolver, uri)
            if (declared != null && declared > ATTACH_LIMIT_BYTES) return@withContext StageFileResult.TooLarge(shown, declared)
            val bytes = try {
                resolver.openInputStream(uri)?.use { readUpTo(it, ATTACH_LIMIT_BYTES + 1) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return@withContext StageFileResult.Unreadable(shown)
            if (bytes.size.toLong() > ATTACH_LIMIT_BYTES) return@withContext StageFileResult.TooLarge(shown, null)
            StageFileResult.Read(shown, mimeOf(runCatching { resolver.getType(uri) }.getOrNull(), declaredMime), bytes)
        }

    /** At most [max] bytes of [input], read in chunks; a longer stream is closed where the limit is past. */
    internal fun readUpTo(input: InputStream, max: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0L
        while (total < max) {
            val n = input.read(chunk, 0, minOf(chunk.size.toLong(), max - total).toInt())
            if (n < 0) break
            out.write(chunk, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    /** The type the resolver names, else the share's own when it names one (no wildcard), else a file of no known type. */
    internal fun mimeOf(resolverType: String?, declared: String?): String =
        sequenceOf(resolverType, declared).firstOrNull { !it.isNullOrBlank() && '*' !in it } ?: "application/octet-stream"

    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        }.getOrNull()?.takeUnless { it.isNullOrBlank() }

    private fun declaredSize(resolver: ContentResolver, uri: Uri): Long? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }.getOrNull()?.takeIf { it >= 0 }
}
