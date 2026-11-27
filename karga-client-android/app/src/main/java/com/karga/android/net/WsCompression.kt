package com.karga.android.net

import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * X1-C (HQ10 R2 Fix A): the compressed chat leg, app side.
 *
 * The slow leg is the phone→sidecar path (~320 ms, ~300 Kbps measured on a
 * long-distance mobile link), and the frame that costs it is one giant `session.resume`
 * text frame — 1.77 MB for a 240-row chat, uncompressed. The app half is cheap:
 * offer the capability on the upgrade, inflate what comes back, and compress what
 * goes out.
 *
 * The wire contract (mirrored, and enforced by the cargo tests, in
 * `sidecar/src/compress.rs`): the offer is the request header
 * `X-Karga-Compress: gzip1`; a large text frame then rides as a BINARY frame
 * holding its gzip, marked by gzip's own magic bytes, and everything else —
 * small frames, honest binary frames, frames from a sidecar that never took the
 * offer — is exactly what it always was. A sidecar that does not know the header
 * ignores it and splices verbatim, which is what makes the offer safe to send
 * unconditionally: the worst case is today's behaviour, never a broken stream.
 *
 * This is not `permessage-deflate`, which the app would happily speak — OkHttp
 * implements it — but which the sidecar cannot answer: axum 0.7 performs the
 * client-leg handshake without negotiating extensions at all. Gzip per frame
 * loses the cross-frame context deflate keeps, and on a single huge frame that
 * hardly matters: the captured resume fixtures cost 13–14 % of their bytes
 * (measured, `sidecar/src/compress.rs`), which is where the seconds are.
 */
object WsCompression {

    /** The offer header, sent on every `/ws` upgrade. */
    const val HEADER = "X-Karga-Compress"

    /** The only capability we advertise. */
    const val GZIP1 = "gzip1"

    /**
     * Frames below this go over as they are. gzip's own header is 10 bytes plus a
     * trailer, a streaming chat is mostly small deltas, and the floor keeps the
     * CPU cost off the frames that would not win anyway. MUST stay in step with
     * `compress::MIN_BYTES` in the sidecar — the sidecar decides either way, so a
     * mismatch costs bytes and not correctness.
     */
    const val MIN_BYTES = 1024

    /** Never inflate past this: the same ceiling as the leg's message cap (16 MiB). */
    const val MAX_INFLATED: Long = 16L shl 20

    /** gzip magic + the DEFLATE method byte — the marker of a compressed frame. */
    fun isGzip(bytes: ByteString): Boolean =
        bytes.size >= 3 &&
            bytes[0].toInt() and 0xFF == 0x1F &&
            bytes[1].toInt() and 0xFF == 0x8B &&
            bytes[2].toInt() and 0xFF == 0x08

    /** gzip of [text] (UTF-8). */
    fun gzip(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }

    /** gzip of [text] as an OkHttp-ready frame body. */
    fun gzipByteString(text: String): ByteString = gzip(text).toByteString()

    /**
     * The text inside a gzipped frame, or null when it is not inflatable or blows
     * the ceiling. Null is the answer that keeps the session alive: the caller
     * drops the frame rather than tearing down the socket, and never throws on
     * OkHttp's callback thread.
     */
    fun gunzip(bytes: ByteString): String? = try {
        val out = ByteArrayOutputStream()
        GZIPInputStream(java.io.ByteArrayInputStream(bytes.toByteArray())).use { inp ->
            val chunk = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = inp.read(chunk)
                if (n < 0) break
                total += n
                if (total > MAX_INFLATED) return null // a bomb is not worth V's session
                out.write(chunk, 0, n)
            }
        }
        out.toByteArray().toString(Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    /** Should this outbound payload go compressed? */
    fun worthCompressing(text: String): Boolean = text.length >= MIN_BYTES
}
