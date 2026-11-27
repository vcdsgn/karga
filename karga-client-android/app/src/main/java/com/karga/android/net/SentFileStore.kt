package com.karga.android.net

import android.content.Context
import com.karga.android.domain.FileAttachPolicy
import com.karga.android.domain.SentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * N15: the bytes behind the files V sends, kept with their chat — the V1
 * sent-image design applied to non-image files. Files live app-private
 * under `filesDir/sent_files/<stored session id>/`, one directory per
 * message (`<message id>-<index>`) holding the file under its (sanitized)
 * display name, so:
 *  - no storage permission and no backup ever touches them;
 *  - clearing one chat's files is one directory delete;
 *  - a chat's files are unreachable from any other chat (the stored id is
 *    part of the path).
 *
 * References ([SentFile.path]) persist in [ChatHistoryStore] rows; the
 * display name + size ride in the ref, so the 6.2 card renders even when
 * the bytes are gone. Never crash on a missing file.
 */
interface SentFileStore {
    /** Writes the sent bytes under their display name and returns the reference. */
    suspend fun save(
        storedSessionId: String,
        messageId: String,
        index: Int,
        bytes: ByteArray,
        name: String,
    ): SentFile?

    /** The bytes for a stored reference, or null when the file is gone. */
    suspend fun read(path: String): ByteArray?

    /** Deletes one chat's files (its local history is being deleted); returns how many files went. */
    suspend fun clearSession(storedSessionId: String): Int

    /** Deletes every stored file; returns how many files went. */
    suspend fun clearAll(): Int
}

/** Pure path rules (JVM-tested): the layout is the store's contract. */
object SentFilePaths {
    const val ROOT_DIR = "sent_files"

    /** `sent_files/<stored id>/<message id>-<index>/<safe name>` — the stored reference is this relative path. */
    fun relativePath(
        storedSessionId: String,
        messageId: String,
        index: Int,
        name: String,
    ): String = "$storedSessionId/$messageId-$index/${FileAttachPolicy.safeName(name)}"

    /** Ids come from this app's own id minters, but never trust them into a path unchecked. */
    fun safeSegment(id: String): Boolean = id.isNotEmpty() && id.none { it == '/' || it == '\\' || it == '.' }

    /** The stored-session directory a reference belongs to (null when malformed). */
    fun sessionDir(path: String): String? = path.substringBefore('/', "").ifEmpty { null }
}

/** Filesystem [SentFileStore] over the app's private files dir. */
class FileSentFileStore(
    private val root: File,
) : SentFileStore {
    override suspend fun save(
        storedSessionId: String,
        messageId: String,
        index: Int,
        bytes: ByteArray,
        name: String,
    ): SentFile? =
        withContext(Dispatchers.IO) {
            runCatching {
                require(SentFilePaths.safeSegment(storedSessionId) && SentFilePaths.safeSegment("$messageId-$index"))
                val rel = SentFilePaths.relativePath(storedSessionId, messageId, index, name)
                val target = File(root, rel)
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
                SentFile(name = name, path = rel, sizeBytes = bytes.size.toLong())
            }.getOrNull()
        }

    override suspend fun read(path: String): ByteArray? =
        withContext(Dispatchers.IO) {
            runCatching {
                val f = File(root, path)
                // a reference must stay inside its chat's own directory
                if (!f.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) null else f.readBytes()
            }.getOrNull()
        }

    override suspend fun clearSession(storedSessionId: String): Int =
        withContext(Dispatchers.IO) {
            val dir = File(root, storedSessionId)
            val n = dir.walkBottomUp().count { it.isFile }
            dir.deleteRecursively()
            n
        }

    override suspend fun clearAll(): Int =
        withContext(Dispatchers.IO) {
            val n = root.walkBottomUp().count { it.isFile }
            root.deleteRecursively()
            n
        }

    companion object {
        fun fromContext(context: Context): FileSentFileStore = FileSentFileStore(File(context.filesDir, SentFilePaths.ROOT_DIR))
    }
}

/** In-memory [SentFileStore] — tests and UI previews. */
class InMemorySentFileStore : SentFileStore {
    private val files = mutableMapOf<String, ByteArray>()

    override suspend fun save(
        storedSessionId: String,
        messageId: String,
        index: Int,
        bytes: ByteArray,
        name: String,
    ): SentFile? {
        val rel = SentFilePaths.relativePath(storedSessionId, messageId, index, name)
        files[rel] = bytes
        return SentFile(name = name, path = rel, sizeBytes = bytes.size.toLong())
    }

    override suspend fun read(path: String): ByteArray? = files[path]

    override suspend fun clearSession(storedSessionId: String): Int {
        val doomed = files.keys.filter { it.startsWith("$storedSessionId/") }
        doomed.forEach { files.remove(it) }
        return doomed.size
    }

    override suspend fun clearAll(): Int {
        val n = files.size
        files.clear()
        return n
    }
}
