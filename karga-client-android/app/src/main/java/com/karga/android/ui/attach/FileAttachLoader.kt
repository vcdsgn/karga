package com.karga.android.ui.attach

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.karga.android.domain.ComposerAttachment
import com.karga.android.domain.FileAttachPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * N15 — a system-picker / share-sheet URI staged into the composer as a
 * FILE attachment, or exactly why it could not be. Never silent: every
 * failure names the file.
 */
sealed interface StageFileResult {
    data class Staged(
        val attachment: ComposerAttachment,
    ) : StageFileResult

    /** Over the cap: [size] is the picker's reported size (best effort), the message names the limit. */
    data class TooLarge(
        val name: String,
        val size: Long,
    ) : StageFileResult

    /** The resolver could not read it (moved, revoked, provider died). */
    data class Unreadable(
        val name: String,
    ) : StageFileResult

    /** A human line for the composer's notice (cap reads exactly one way). */
    fun notice(): String =
        when (this) {
            is TooLarge -> {
                "$name is ${FileAttachPolicy.formatBytes(
                    size,
                )} — the limit is ${FileAttachPolicy.formatBytes(FileAttachPolicy.MAX_UPLOAD_BYTES)}"
            }

            is Unreadable -> {
                "Could not read $name"
            }

            is Staged -> {
                ""
            }
        }
}

/**
 * Reads one picked/shared file through the content resolver into memory
 * (raw bytes; no re-encode — the agent gets the file itself). The size is
 * checked BEFORE reading when the provider reports it, so a 2 GB pick
 * never loads. Cap: [FileAttachPolicy.MAX_UPLOAD_BYTES] with a clear
 * message, because the whole base64 payload must fit one WebSocket frame
 * through the sidecar (16 MiB).
 */
object FileAttachLoader {
    suspend fun stage(
        context: Context,
        uri: Uri,
    ): StageFileResult =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val name = displayName(context, uri) ?: "file"
            val declaredSize =
                runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                    }
                }.getOrNull()
            if (declaredSize != null && declaredSize > FileAttachPolicy.MAX_UPLOAD_BYTES) {
                return@withContext StageFileResult.TooLarge(name, declaredSize)
            }
            val bytes = runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            when {
                bytes == null -> {
                    StageFileResult.Unreadable(name)
                }

                bytes.size.toLong() > FileAttachPolicy.MAX_UPLOAD_BYTES -> {
                    StageFileResult.TooLarge(name, bytes.size.toLong())
                }

                else -> {
                    StageFileResult.Staged(
                        ComposerAttachment(
                            id = UUID.randomUUID().toString(),
                            name = name,
                            bytes = bytes,
                            mime = resolver.getType(uri) ?: "application/octet-stream",
                            kind = ComposerAttachment.Kind.FILE,
                        ),
                    )
                }
            }
        }

    private fun displayName(
        context: Context,
        uri: Uri,
    ): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        }.getOrNull()
}
