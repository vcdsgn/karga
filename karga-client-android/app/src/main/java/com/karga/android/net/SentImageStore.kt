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
}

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
}

/** In-memory [SentImageStore] — tests and UI previews. */
class InMemorySentImageStore : SentImageStore {
    private val files = mutableMapOf<String, ByteArray>()

    override suspend fun save(storedSessionId: String, messageId: String, index: Int, bytes: ByteArray, name: String): SentImage? {
        if (!SentImagePaths.safeSegment(storedSessionId) || !SentImagePaths.safeSegment(messageId)) return null
        val path = SentImagePaths.relativePath(storedSessionId, messageId, index)
        files[path] = bytes
        return SentImage(name = name, path = path)
    }

    override suspend fun read(path: String): ByteArray? = files[path]

    override suspend fun clearSession(storedSessionId: String): Int {
        val dir = "$storedSessionId/"
        val hit = files.keys.filter { it.startsWith(dir) }
        hit.forEach { files.remove(it) }
        return hit.size
    }

    override suspend fun clearAll(): Int {
        val removed = files.size
        files.clear()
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

    companion object {
        fun fromContext(context: Context): FileSentImageStore =
            FileSentImageStore(File(context.filesDir, SentImagePaths.ROOT_DIR))
    }
}
