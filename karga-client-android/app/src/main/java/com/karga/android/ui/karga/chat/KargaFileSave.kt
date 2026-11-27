package com.karga.android.ui.karga.chat

import com.karga.android.domain.MediaKind
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * K57: where the build may not install APKs, an APK Hermes sends is a file like any other. It leaves the app
 * through Android's own save dialog, as a chat export does (K34). From there the user installs it from a file
 * manager if they want, which is Android's normal route and needs nothing from Karga.
 *
 * No Compose here: the choice and the copy are plain functions, so each build's tests pin them.
 */
internal object KargaFileSave {
    const val APK_MIME = "application/vnd.android.package-archive"

    /** What a loaded file offers: the status line and the action, in that order. */
    fun loaded(kind: MediaKind, size: Long, installApks: Boolean): Pair<String, String> = when {
        kind != MediaKind.APK -> "${KargaFileCopy.READY_OPEN} · ${KargaFileCopy.size(size)}" to KargaFileCopy.OPEN
        installApks -> KargaFileCopy.READY_INSTALL to KargaFileCopy.INSTALL
        else -> "${KargaFileCopy.READY_OPEN} · ${KargaFileCopy.size(size)}" to KargaFileCopy.SAVE
    }

    /** The bytes of [file] into [out]; false when the copy fails. The caller logs one line per outcome (N18-C). */
    fun write(file: File, out: OutputStream): Boolean = try {
        file.inputStream().use { it.copyTo(out) }
        out.flush()
        true
    } catch (e: IOException) {
        false
    }
}
