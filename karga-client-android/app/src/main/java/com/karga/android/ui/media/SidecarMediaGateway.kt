package com.karga.android.ui.media

import com.karga.android.domain.MediaDelivery
import com.karga.android.net.MediaClaim
import com.karga.android.net.MediaClient
import java.io.File
import java.io.IOException

/**
 * N11.5 — the [MediaDelivery.Gateway] half over the existing [MediaClient]
 * (M1/M2 client). Maps the client's stable contract error codes
 * (`media error: <code> (HTTP <n>)`, contract §4) into the engine's typed
 * exceptions so the render can pick its visible state; a 404/405 **without**
 * a contract body means the sidecar does not have the media route yet
 * (production deploys it before shipping) → [MediaDelivery.RouteMissingException].
 */
class SidecarMediaGateway(
    private val client: MediaClient,
) : MediaDelivery.Gateway {
    private val codeRe = Regex("""media error: (\w+) \(HTTP (\d+)\)""")
    private val plainRe = Regex("""\(HTTP (\d+)\)$""")

    override suspend fun claim(
        sessionId: String,
        path: String,
    ): MediaClaim =
        try {
            client.claim(sessionId, path)
        } catch (e: com.karga.android.net.MediaClaimRejectedException) {
            throw MediaDelivery.ClaimRejectedException(e.message ?: "claim rejected")
        } catch (e: IOException) {
            throw map(e)
        }

    override suspend fun download(
        mediaId: String,
        dest: File,
        onProgress: (Long) -> Unit,
    ) {
        try {
            client.download(mediaId, dest, onProgress)
        } catch (e: IOException) {
            throw map(e)
        }
    }

    private fun map(e: IOException): IOException {
        val m =
            codeRe.find(e.message ?: "") ?: run {
                val status =
                    plainRe
                        .find(e.message ?: "")
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                return if (status == 404 || status == 405) {
                    MediaDelivery.RouteMissingException("media unavailable on this sidecar")
                } else {
                    e
                }
            }
        val code = m.groupValues[1]
        return when (code) {
            "not_found" -> MediaDelivery.TerminalException("file no longer on the server")
            "denied" -> MediaDelivery.TerminalException("file refused by the server")
            "too_large" -> MediaDelivery.TerminalException("file too large to deliver")
            "unsupported_media" -> MediaDelivery.TerminalException("format not supported")
            else -> e
        }
    }
}
