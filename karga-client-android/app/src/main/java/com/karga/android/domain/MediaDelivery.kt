package com.karga.android.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.karga.android.net.MediaClaim
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * N11.5 (6.x) — the delivery engine behind the media blocks: lazy claims by
 * visibility, cache keyed (session, path), one visible state per entry, and
 * the M2 concurrency cap (the sidecar allows 6 concurrent GETs per device —
 * the app holds itself to fewer). Pure Kotlin + coroutines; the real
 * [Gateway] adapter wraps `net/MediaClient.kt`, tests wrap a fake.
 *
 * A missing sidecar route (the production sidecar does not have the media
 * routes yet — the PM deploys it before shipping) surfaces as
 * [MediaEntry.Unavailable]: a visible line, never a blank.
 */
class MediaDelivery(
    private val gateway: Gateway,
    private val cacheFile: (key: String) -> File,
    private val maxConcurrentDownloads: Int = 4,
) {

    /** The sidecar half, typed: adapters map `IOException("media error: code…")` into these. */
    interface Gateway {
        suspend fun claim(sessionId: String, path: String): MediaClaim

        suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit)
    }

    /** Claim rejected — not this session's media; never retried as-is. */
    class ClaimRejectedException(message: String) : IOException(message)

    /** The route is missing on this sidecar (404/405 without a contract error body). */
    class RouteMissingException(message: String) : IOException(message)

    /** A terminal contract answer (not_found / denied / too_large / unsupported_media) — not retried as-is. */
    class TerminalException(message: String) : IOException(message)

    data class Key(val sessionId: String, val path: String)

    sealed interface MediaEntry {
        data object Claiming : MediaEntry

        /** Metadata known; bytes not local yet. */
        data class Ready(val claim: MediaClaim) : MediaEntry

        data class Downloading(val claim: MediaClaim, val bytes: Long) : MediaEntry

        data class Loaded(val claim: MediaClaim, val file: File) : MediaEntry

        data class Failed(val reason: String, val retryable: Boolean) : MediaEntry

        /** The sidecar has no media route — visible, never a blank. */
        data class Unavailable(val reason: String) : MediaEntry
    }

    private val _entries = MutableStateFlow<Map<Key, MediaEntry>>(emptyMap())
    val entries: StateFlow<Map<Key, MediaEntry>> = _entries.asStateFlow()

    private val downloadSlots = Semaphore(maxConcurrentDownloads)

    private val claiming = HashSet<Key>()

    fun entry(sessionId: String, path: String): MediaEntry? = _entries.value[Key(sessionId, path)]

    /**
     * A media block became visible: claim its path (lazily — exactly once;
     * images also start their download since they render inline).
     */
    suspend fun onVisible(sessionId: String, path: String) {
        val key = Key(sessionId, path)
        when (_entries.value[key]) {
            null -> {
                claim(key)
                if (needsBytesOnSight(path)) download(key)
            }
            is MediaEntry.Ready -> if (needsBytesOnSight(path)) download(key)
            else -> Unit
        }
    }

    /**
     * A tap: load bytes for images/video posters, (re)start after failure.
     */
    suspend fun onLoad(sessionId: String, path: String) {
        val key = Key(sessionId, path)
        when (val e = _entries.value[key]) {
            null -> {
                claim(key)
                if (needsBytesOnSight(path)) download(key)
            }
            is MediaEntry.Ready -> download(key)
            is MediaEntry.Failed -> {
                claim(key)
                download(key)
            }
            is MediaEntry.Loaded -> {
                // Flow 36: Retry under a picture that could not be decoded asks for the bytes again. A cached file the
                // system has evicted since, or one that came short, is fetched again; one that is whole is left alone.
                if (!e.file.isFile || e.file.length() != e.claim.size) {
                    _entries.update { it + (key to MediaEntry.Ready(e.claim)) }
                    download(key)
                }
            }
            else -> Unit
        }
    }

    private suspend fun claim(key: Key) {
        synchronized(claiming) {
            if (key in claiming) return
            claiming += key
        }
        _entries.update { it + (key to MediaEntry.Claiming) }
        try {
            val claim = gateway.claim(key.sessionId, key.path)
            val cached = cacheFile(cacheKey(key))
            if (cached.isFile && cached.length() == claim.size) {
                _entries.update { it + (key to MediaEntry.Loaded(claim, cached)) }
            } else {
                _entries.update { it + (key to MediaEntry.Ready(claim)) }
            }
            MediaLog.outcome(MediaLog.KIND_CLAIM, "ok")
        } catch (e: ClaimRejectedException) {
            _entries.update { it + (key to MediaEntry.Failed("not this chat's media", retryable = false)) }
            MediaLog.outcome(MediaLog.KIND_CLAIM, "rejected", "not this chat's media")
        } catch (e: RouteMissingException) {
            _entries.update { it + (key to MediaEntry.Unavailable(e.message ?: "media unavailable on this sidecar")) }
            MediaLog.outcome(MediaLog.KIND_CLAIM, "unavailable", e.message ?: "media unavailable on this sidecar")
        } catch (e: TerminalException) {
            _entries.update { it + (key to MediaEntry.Failed(e.message ?: "not deliverable", retryable = false)) }
            MediaLog.outcome(MediaLog.KIND_CLAIM, "refused", e.message ?: "not deliverable")
        } catch (e: IOException) {
            _entries.update { it + (key to MediaEntry.Failed("claim failed", retryable = true)) }
            MediaLog.outcome(MediaLog.KIND_CLAIM, "failed")
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            // N18-B: nothing may escape a coroutine started from composition —
            // a first-use failure of the lazy media graph (device key, config)
            // or any unexpected runtime error is a visible, retryable card
            _entries.update { it + (key to MediaEntry.Failed("claim failed", retryable = true)) }
            MediaLog.outcome(MediaLog.KIND_CLAIM, "failed")
        } finally {
            synchronized(claiming) { claiming -= key }
        }
    }

    private suspend fun download(key: Key) {
        val ready = _entries.value[key] as? MediaEntry.Ready ?: return
        val dest = cacheFile(cacheKey(key))
        downloadSlots.withPermit {
            _entries.update { it + (key to MediaEntry.Downloading(ready.claim, 0)) }
            try {
                gateway.download(ready.claim.mediaId, dest) { bytes ->
                    _entries.update { s ->
                        val cur = s[key] as? MediaEntry.Downloading ?: return@update s
                        s + (key to cur.copy(bytes = bytes))
                    }
                }
                _entries.update { it + (key to MediaEntry.Loaded(ready.claim, dest)) }
                MediaLog.outcome(MediaLog.KIND_FETCH, "ok", "${dest.length()} bytes")
            } catch (e: RouteMissingException) {
                _entries.update { it + (key to MediaEntry.Unavailable(e.message ?: "media unavailable on this sidecar")) }
                MediaLog.outcome(MediaLog.KIND_FETCH, "unavailable", e.message ?: "media unavailable on this sidecar")
            } catch (e: TerminalException) {
                dest.delete()
                _entries.update { it + (key to MediaEntry.Failed(e.message ?: "not deliverable", retryable = false)) }
                MediaLog.outcome(MediaLog.KIND_FETCH, "refused", e.message ?: "not deliverable")
            } catch (e: IOException) {
                dest.delete()
                _entries.update { it + (key to MediaEntry.Failed("download failed", retryable = true)) }
                MediaLog.outcome(MediaLog.KIND_FETCH, "failed")
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                // a stopped download is never left "downloading" for ever: it can be started again
                dest.delete()
                _entries.update { it + (key to MediaEntry.Ready(ready.claim)) }
                throw e
            } catch (e: Exception) {
                // N18-B: e.g. a malformed media_id from a 200 claim — a
                // visible retryable card, never a process kill
                dest.delete()
                _entries.update { it + (key to MediaEntry.Failed("download failed", retryable = true)) }
                MediaLog.outcome(MediaLog.KIND_FETCH, "failed")
            }
        }
    }

    /** Images render inline (the bytes are the render); everything else waits for a tap. */
    private fun needsBytesOnSight(path: String) = MediaKindDispatch.of(path) == MediaKind.IMAGE

    private fun cacheKey(key: Key): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("${key.sessionId}\n${key.path}".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
