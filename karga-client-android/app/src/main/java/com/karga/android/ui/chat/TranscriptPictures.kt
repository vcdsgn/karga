package com.karga.android.ui.chat

import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment

/** One picture a transcript row says was sent with it; [name] when the row names the file. */
internal data class PictureRef(val name: String?)

/** A user row as the chat shows it: what was typed, and the pictures the rest of the row stands for. */
internal data class RowPrompt(val text: String, val pictures: List<PictureRef>)

/** The caption Hermes writes on the row when nothing was typed with the picture (image_routing.build_native_content_parts). */
internal const val NEUTRAL_CAPTION = "What do you see in this image?"

private val HINT = Regex("""^\[Image attached(?: at)?: (.+)\]$""")
private val MARKER = Regex("""^\[screenshot(?: detail=(?:low|high|auto))?\]$""")

/**
 * Hermes keeps the pictures of a message as text (session_rules.turns._durable_content): one `[screenshot]` line per
 * picture, an `[Image attached at: <path>]` hint naming the file, and [NEUTRAL_CAPTION] when nothing was typed. The
 * chat shows the typed words and the pictures, never that plumbing (F19.05, issue #4): the server's paths stay on the
 * server. A row with no plumbing is returned as it is.
 */
internal fun promptWithoutPictures(text: String): RowPrompt {
    val hints = mutableListOf<String>()
    var markers = 0
    val typed = text.lineSequence().filter { line ->
        when {
            HINT.matches(line) -> { hints += HINT.find(line)!!.groupValues[1]; false }
            MARKER.matches(line) -> { markers++; false }
            else -> true
        }
    }.joinToString("\n").trim()
    val count = maxOf(markers, hints.size)
    if (count == 0) return RowPrompt(text, emptyList())
    val pictures = List(count) { index -> PictureRef(hints.getOrNull(index)?.substringAfterLast('/')?.takeIf { it.isNotBlank() }) }
    // the caption Hermes wrote is not what was typed
    return RowPrompt(if (typed == NEUTRAL_CAPTION) "" else typed, pictures)
}

/**
 * The pills for a row's pictures: the picture this phone kept for each of them, or, when it kept none (another device
 * sent it, a purge ran), the photo tile with the file's name and no size. A pill never claims a picture it has not got.
 */
internal fun sentAttachments(kept: List<SentPicture>, refs: List<PictureRef>): List<KargaAttachment> =
    refs.mapIndexed { index, ref ->
        val mine = kept.getOrNull(index)
        if (mine != null) {
            KargaAttachment(mine.name, mine.size, KargaAttachKind.Image, KargaAttachState.Ready, mine.thumbnail)
        } else {
            KargaAttachment(ref.name ?: "Photo", "", KargaAttachKind.Image, KargaAttachState.Ready, null)
        }
    }
