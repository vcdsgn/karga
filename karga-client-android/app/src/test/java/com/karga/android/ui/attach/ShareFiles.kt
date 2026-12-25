package com.karga.android.ui.attach

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * Files behind Robolectric's content resolver, as another app's provider holds them: each URI's display name, declared
 * size and type are the test's, and the stream handed out for it counts what was read of it and how often it was
 * opened. The app reads through ContentResolver as it does on a phone.
 */
internal class ShareFiles {
    /** One URI's row: what the provider says of the file. */
    private class Entry(val name: String?, val size: Long?, val mime: String?, val open: () -> InputStream)

    /** A stream the test gave, and what became of it. */
    class Counted(source: InputStream) : InputStream() {
        private val source = source
        var read = 0L
            private set
        var closed = false
            private set

        override fun read(): Int = source.read().also { if (it >= 0) read++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len).also { if (it > 0) read += it }
        override fun close() {
            closed = true
            source.close()
        }
    }

    /** As many zero bytes as asked for, made as they are read. */
    private class Zeros(private val length: Long) : InputStream() {
        private var position = 0L

        override fun read(): Int = if (position < length) { position++; 0 } else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= length) return -1
            val n = minOf(len.toLong(), length - position).toInt()
            position += n
            return n
        }
    }

    private val entries = HashMap<String, Entry>()

    /** The streams handed out so far, by URI: one that would not open left no stream, only an attempt. */
    val streams = HashMap<String, MutableList<Counted>>()
    private val attempts = HashMap<String, Int>()

    private var resolver: ShadowContentResolver? = null

    /** Whether the provider throws when asked about a file, as a broken one does. */
    var throwsOnQuery = false

    private val provider = object : ContentProvider() {
        override fun onCreate() = true

        override fun getType(uri: Uri): String? = entries[uri.toString()]?.mime

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            if (throwsOnQuery) throw IllegalStateException("the provider is broken")
            val entry = entries[uri.toString()] ?: throw FileNotFoundException("nothing is shared at $uri")
            val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return android.database.MatrixCursor(columns).apply {
                addRow(columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> entry.name
                        OpenableColumns.SIZE -> entry.size
                        else -> null
                    }
                })
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = throw FileNotFoundException("no pipe in tests")

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<out String>? = null
    }

    /** A file of [bytes], with its name, size and type as the provider declares them ([size] null: it declares none). */
    fun add(path: String, bytes: ByteArray, name: String? = path, size: Long? = bytes.size.toLong(), mime: String? = "image/jpeg"): Uri =
        add(path, name, size, mime) { ByteArrayInputStream(bytes) }

    /** A file of [length] zero bytes that the provider declares at [size] (null: nothing). */
    fun zeros(path: String, length: Long, size: Long? = null, mime: String? = null, name: String? = path): Uri =
        add(path, name, size, mime) { Zeros(length) }

    /** A file whose stream will not open, as one whose grant is gone. */
    fun unopenable(path: String, name: String? = path): Uri = add(path, name, 1, null) { throw FileNotFoundException("gone: $path") }

    /** A file whose provider throws when asked, and whose stream is refused. */
    fun refusing(path: String, name: String? = path): Uri = add(path, name, 1, null) { throw SecurityException("refused: $path") }

    /** A file whose stream opens only once [gate] opens; [entered] counts down when the read has asked for it. */
    fun blocking(path: String, gate: CountDownLatch, entered: CountDownLatch, name: String? = path): Uri =
        add(path, name, 1, null) {
            entered.countDown()
            gate.await(30, TimeUnit.SECONDS)
            ByteArrayInputStream(byteArrayOf(1))
        }

    private fun add(path: String, name: String?, size: Long?, mime: String?, open: () -> InputStream): Uri =
        Uri.parse("content://$AUTHORITY/$path").also { uri ->
            entries[uri.toString()] = Entry(name, size, mime, open)
            // the stream is registered as a supplier, so that every open hands out a fresh stream of the file's
            resolver?.registerInputStreamSupplier(uri, Supplier {
                attempts[uri.toString()] = (attempts[uri.toString()] ?: 0) + 1
                Counted(entries.getValue(uri.toString()).open()).also { streams.getOrPut(uri.toString()) { mutableListOf() } += it }
            })
        }

    /** Hands the provider to the content resolver of [context]'s application; a file added after is known at once. */
    fun install(context: Context) {
        resolver = shadowOf(context.applicationContext.contentResolver)
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
    }

    /** How many times [uri]'s stream was asked for. */
    fun opened(uri: Uri): Int = attempts[uri.toString()] ?: 0

    /** How many bytes were read of [uri]'s streams. */
    fun read(uri: Uri): Long = streams[uri.toString()]?.sumOf { it.read } ?: 0L

    /** A real file on disk, for a `file:` URI: one that exists, with [content] in it. */
    fun diskFile(context: Context, name: String, content: ByteArray): Uri =
        File(context.cacheDir, name).apply { writeBytes(content) }.let { Uri.fromFile(it) }

    companion object {
        const val AUTHORITY = "karga.test.share"
    }
}
