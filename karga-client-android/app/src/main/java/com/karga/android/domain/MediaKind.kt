package com.karga.android.domain

/**
 * N11.5 (6.x) — the delivery kind of a `MEDIA:` tag path, mirroring
 * `gateway/run.py`'s partition of `MEDIA_DELIVERY_EXTS`
 * (gateway/platforms/base.py:1289): image extensions embed inline; video
 * and audio stream (Range); `.apk` gets an explicit install confirm; every
 * other deliverable extension is a document card. The claim response is the
 * authority at runtime; this is the render's pre-claim guess.
 */
enum class MediaKind {
    IMAGE,
    VIDEO,
    AUDIO,
    APK,
    DOCUMENT,
}

object MediaKindDispatch {
    private val IMAGES = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "tiff", "svg")
    private val VIDEOS = setOf("mp4", "mov", "avi", "mkv", "webm", "3gp")
    private val AUDIOS = setOf("mp3", "m2a", "wav", "ogg", "opus", "m4a", "flac")

    /** The kind by file extension (lower-cased). */
    fun of(path: String): MediaKind {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in IMAGES -> MediaKind.IMAGE
            in VIDEOS -> MediaKind.VIDEO
            in AUDIOS -> MediaKind.AUDIO
            "apk" -> MediaKind.APK
            else -> MediaKind.DOCUMENT
        }
    }

    /** The card's type chip (reference 6.2: PDF, APK, ZIP, MD…). */
    fun chip(path: String): String =
        when (of(path)) {
            MediaKind.IMAGE -> "IMG"
            MediaKind.VIDEO -> "VID"
            MediaKind.AUDIO -> "AUD"
            MediaKind.APK -> "APK"
            MediaKind.DOCUMENT -> path.substringAfterLast('.', "").uppercase().ifBlank { "FILE" }
        }
}
