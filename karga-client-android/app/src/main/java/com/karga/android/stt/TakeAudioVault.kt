package com.karga.android.stt

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * ST4-4 (S2): the take's audio lives on the phone from `begin` until the text is
 * in the draft, so a stream death can be answered by re-transcribing the SAME
 * audio instead of losing the take. App-private storage, raw PCM16LE 16 kHz mono
 * (~32 KB/s), one file per take: `cacheDir/stt/<take_id>.pcm`.
 *
 * A success deletes the file. A failure keeps it — bounded: only the newest
 * [KEEP_FAILED] takes survive, the rest are pruned, so minutes-long takes cannot
 * fill V's cache. Everything here degrades to "no file": a vault that cannot
 * write must never be the reason a take fails.
 */
class TakeAudioVault(private val dir: File?) {

    /** Opened at `begin`, closed when the take stops. Null when there is nowhere to keep audio. */
    fun open(takeId: String): TakeWriter? {
        val dir = dir ?: return null
        return runCatching {
            dir.mkdirs()
            val file = File(dir, "$takeId$SUFFIX")
            TakeWriter(file, BufferedOutputStream(FileOutputStream(file), WRITE_BUFFER))
        }.getOrNull()
    }

    fun fileFor(takeId: String): File? =
        dir?.let { File(it, "$takeId$SUFFIX") }?.takeIf { it.exists() }

    /** Read the whole take back for a whole-file POST. Null = nothing to retry from. */
    fun readAll(takeId: String): ByteArray? = runCatching { fileFor(takeId)?.readBytes() }.getOrNull()

    fun delete(takeId: String) {
        runCatching { fileFor(takeId)?.delete() }
    }

    /**
     * Keep the newest [KEEP_FAILED] take files and drop the rest, counting
     * [keepTakeId] — the take still in flight — as one of them, so the bound holds
     * exactly and a live take is never pruned out from under its own owner.
     */
    fun prune(keepTakeId: String? = null) {
        val dir = dir ?: return
        val files = runCatching { dir.listFiles { f -> f.name.endsWith(SUFFIX) }?.toList() }.getOrNull()
            ?: return
        val live = keepTakeId?.let { "$it$SUFFIX" }
        val spend = KEEP_FAILED - if (live != null) 1 else 0
        files.filterNot { it.name == live }
            .sortedByDescending { it.lastModified() }
            .drop(spend)
            .forEach { runCatching { it.delete() } }
    }

    /** Every take file still on disk, newest first (the dictation log reads this to say so). */
    fun pending(): List<File> =
        runCatching {
            dir?.listFiles { f -> f.name.endsWith(SUFFIX) }?.sortedByDescending { it.lastModified() }
                ?: emptyList()
        }.getOrDefault(emptyList())

    /** One open take file. Every write is best-effort: a full disk must not kill a take. */
    class TakeWriter internal constructor(val file: File, private val sink: BufferedOutputStream) {
        var bytes: Long = 0L
            private set

        fun write(pcm: ByteArray) {
            runCatching {
                sink.write(pcm)
                bytes += pcm.size
            }
        }

        fun close() {
            runCatching { sink.flush() }
            runCatching { sink.close() }
        }
    }

    companion object {
        const val SUFFIX = ".pcm"

        /** ST1's bound: the last 5 failed takes' audio, no more. */
        const val KEEP_FAILED = 5

        /** 64 KB: ~2 s of audio between flushes, so the file stays live without a write per frame. */
        private const val WRITE_BUFFER = 64 * 1024

        /** Bytes per millisecond of the contract's audio: 16 kHz × 16-bit mono. */
        const val BYTES_PER_MS = 32L

        fun msOf(bytes: Long): Long = bytes / BYTES_PER_MS
    }
}
