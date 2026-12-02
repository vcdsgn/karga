package com.karga.android.net

import android.content.Context
import com.karga.android.domain.SentImage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * V1: the bytes behind the images V sends, kept with their chat —
 * "images have to be linked to a relevant session… the image has to stay in
 * that conversation" (V, R1 answer 3).
 *
 * Files live app-private under `filesDir/sent_images/<stored session id>/`,
 * one file per image named `<message id>-<index>.jpg`, so:
 *  - no storage permission and no backup ever touches them (A0's rules
 *    exclude the whole root domain already);
 *  - clearing one chat's images is one directory delete;
 *  - a chat's images are unreachable from any other chat (the stored id is
 *    part of the path).
 *
 * References to the files ([SentImage.path]) are persisted in
 * [ChatHistoryStore] rows; a path whose file is gone (a purge ran, the row
 * came from another device) must degrade to the name-only line, never crash.
 */
interface SentImageStore {

    /** Writes the vision-ready bytes (AttachmentLoader's JPEG) and returns the reference. */
    suspend fun save(storedSessionId: String, messageId: String, index: Int, bytes: ByteArray, name: String): SentImage?

    /** The bytes for a stored reference, or null when the file is gone. */
    suspend fun read(path: String): ByteArray?

    /** Deletes one chat's images (its local history is being deleted); returns how many files went. */
    suspend fun clearSession(storedSessionId: String): Int

    /** Deletes every stored image (E1's one-time purge); returns how many files went. */
    suspend fun clearAll(): Int

    /**
     * Keeps [pictures] with the message Hermes filed as [rowId] of the chat [storedSessionId]: a reopened chat reads
     * the row's id back and draws the pill again (F19.05, issue #4). Returns how many were kept.
     */
    suspend fun keep(storedSessionId: String, rowId: Long, pictures: List<SentPicture>): Int = 0

    /**
     * Every picture kept for a chat, by the row of the message it was sent with, in the order sent.
     * A file that is gone is left out; the older `save` files are never read as kept pictures.
     */
    suspend fun kept(storedSessionId: String): Map<Long, List<SentPicture>> = emptyMap()
}

/** A picture sent with a message, as this phone keeps it for the reopened chat: the thumbnail and the two lines its pill showed. */
data class SentPicture(val name: String, val size: String, val thumbnail: ByteArray)

/** What a kept picture's file name says. */
data class KeptName(val rowId: Long, val index: Int, val name: String, val size: String)

/** Pure path rules (JVM-tested): the layout is the store's contract. */
object SentImagePaths {
    const val ROOT_DIR = "sent_images"
    const val EXTENSION = ".jpg"

    /** `sent_images/<stored id>/<message id>-<index>.jpg` — the stored reference is this relative path. */
    fun relativePath(storedSessionId: String, messageId: String, index: Int): String =
        "$storedSessionId/$messageId-$index$EXTENSION"

    /** Ids come from this app's own id minters, but never trust them into a path unchecked. */
    fun safeSegment(id: String): Boolean = id.isNotEmpty() && id.none { it == '/' || it == '\\' || it == '.' }

    /** The stored-session directory a reference belongs to (null when malformed). */
    fun sessionDir(path: String): String? = path.substringBefore('/', "").ifEmpty { null }

    /**
     * A kept picture's name: `<row id>.<index>.<name>.<size>.jpg`, the name and the size as base64 url. The dot
     * separates: a base64 url text never holds one, and the row id and the index are numbers. The older
     * `<message id>-<index>.jpg` names never parse as this, so they are left alone.
     */
    fun keptName(rowId: Long, index: Int, name: String, size: String): String =
        "$rowId.$index.${b64(name)}.${b64(size)}$EXTENSION"

    /** What a kept picture's file name says, or null when the file is not one. */
    fun parseKept(fileName: String): KeptName? = runCatching {
        val parts = fileName.removeSuffix(EXTENSION).split('.')
        require(parts.size == 4 && parts[0].isNotEmpty() && parts[1].isNotEmpty())
        KeptName(parts[0].toLong(), parts[1].toInt(), unb64(parts[2]), unb64(parts[3]))
    }.getOrNull()

    private fun b64(text: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun unb64(text: String): String = String(java.util.Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
}

/** In-memory [SentImageStore] — tests and UI previews. */
class InMemorySentImageStore : SentImageStore {
    private val files = mutableMapOf<String, ByteArray>()
    /** `<stored session id>/<row id>` -> the pictures kept for that row, in the order sent. */
    private val keptFiles = mutableMapOf<String, List<SentPicture>>()

    override suspend fun save(storedSessionId: String, messageId: String, index: Int, bytes: ByteArray, name: String): SentImage? {
        if (!SentImagePaths.safeSegment(storedSessionId) || !SentImagePaths.safeSegment(messageId)) return null
        val path = SentImagePaths.relativePath(storedSessionId, messageId, index)
        files[path] = bytes
        return SentImage(name = name, path = path)
    }

    override suspend fun read(path: String): ByteArray? = files[path]

    override suspend fun keep(storedSessionId: String, rowId: Long, pictures: List<SentPicture>): Int {
        if (!SentImagePaths.safeSegment(storedSessionId)) return 0
        keptFiles["$storedSessionId/$rowId"] = pictures.toList()
        return pictures.size
    }

    override suspend fun kept(storedSessionId: String): Map<Long, List<SentPicture>> =
        keptFiles.filterKeys { it.startsWith("$storedSessionId/") }.mapKeys { (key, _) -> key.substringAfter('/').toLong() }

    override suspend fun clearSession(storedSessionId: String): Int {
        val dir = "$storedSessionId/"
        val hit = files.keys.filter { it.startsWith(dir) }
        hit.forEach { files.remove(it) }
        val keptHit = keptFiles.keys.filter { it.startsWith(dir) }
        keptHit.forEach { keptFiles.remove(it) }
        return hit.size
    }

    override suspend fun clearAll(): Int {
        val removed = files.size
        files.clear()
        keptFiles.clear()
        return removed
    }
}

/** File-backed [SentImageStore] under app-private storage (no permission, no backup). */
class FileSentImageStore(private val root: File) : SentImageStore {

    override suspend fun save(storedSessionId: String, messageId: String, index: Int, bytes: ByteArray, name: String): SentImage? =
        withContext(Dispatchers.IO) {
            if (!SentImagePaths.safeSegment(storedSessionId) || !SentImagePaths.safeSegment(messageId)) return@withContext null
            val path = SentImagePaths.relativePath(storedSessionId, messageId, index)
            runCatching {
                val file = File(root, path)
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                SentImage(name = name, path = path)
            }.getOrNull()
        }

    override suspend fun read(path: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { File(root, path).takeIf { it.isFile }?.readBytes() }.getOrNull()
    }

    override suspend fun clearSession(storedSessionId: String): Int = withContext(Dispatchers.IO) {
        if (!SentImagePaths.safeSegment(storedSessionId)) return@withContext 0
        // directory granularity; an exact file count is not worth a walk
        if (runCatching { File(root, storedSessionId).deleteRecursively() }.isSuccess) 1 else 0
    }

    override suspend fun clearAll(): Int = withContext(Dispatchers.IO) {
        if (runCatching { root.deleteRecursively() }.isSuccess) 1 else 0
    }

    override suspend fun keep(storedSessionId: String, rowId: Long, pictures: List<SentPicture>): Int = withContext(Dispatchers.IO) {
        if (!SentImagePaths.safeSegment(storedSessionId)) return@withContext 0
        pictures.mapIndexedNotNull { index, picture ->
            runCatching {
                val file = File(File(root, storedSessionId), SentImagePaths.keptName(rowId, index, picture.name, picture.size))
                file.parentFile?.mkdirs()
                file.writeBytes(picture.thumbnail)
                picture
            }.getOrNull()
        }.size
    }

    override suspend fun kept(storedSessionId: String): Map<Long, List<SentPicture>> = withContext(Dispatchers.IO) {
        if (!SentImagePaths.safeSegment(storedSessionId)) return@withContext emptyMap()
        val files = runCatching { File(root, storedSessionId).listFiles() }.getOrNull() ?: return@withContext emptyMap()
        files.mapNotNull { file ->
            val kept = SentImagePaths.parseKept(file.name) ?: return@mapNotNull null
            runCatching { SentPicture(kept.name, kept.size, file.readBytes()) }.getOrNull()?.let { kept.rowId to (kept.index to it) }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, indexed) -> indexed.sortedBy { it.first }.map { it.second } }
    }

    companion object {
        fun fromContext(context: Context): FileSentImageStore =
            FileSentImageStore(File(context.filesDir, SentImagePaths.ROOT_DIR))
    }
}
