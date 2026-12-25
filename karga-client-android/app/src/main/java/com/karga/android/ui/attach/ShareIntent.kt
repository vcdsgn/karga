package com.karga.android.ui.attach

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.karga.android.ui.chat.MAX_PICTURES
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.attachmentSizeLabel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * BL-20: what a share into Karga carries, read for [ShareIntake]: ACTION_SEND and ACTION_SEND_MULTIPLE, as the
 * system Share sheet and Android's own share sheet send them.
 *
 * The URIs come from the intent's clip, else from EXTRA_STREAM (one, or a list for SEND_MULTIPLE), each once. At most
 * [MAX_FILES] files are read, one after another; for more, one [Shared.TooMany] says so. The text is EXTRA_TEXT (a list
 * for SEND_MULTIPLE, joined by newlines), with EXTRA_SUBJECT before it on a line of its own unless it is blank or the
 * text already contains it. A subject alone is text only when the share has no file: a gallery puts a title there.
 * An intent with none of these shares nothing. Nothing is ever sent.
 */
object ShareIntent {
    /** The most files one share reads: as many pictures as one message carries ([MAX_PICTURES]). */
    const val MAX_FILES = MAX_PICTURES

    /** The URIs the intent shares, in its order and each once: from the clip, else from EXTRA_STREAM when the clip has none. */
    fun urisOf(intent: Intent): List<Uri> {
        val uris = LinkedHashSet<Uri>()
        val clip = intent.clipData
        if (clip != null) for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
        if (uris.isNotEmpty()) return uris.toList()
        when (val stream = extra(intent, Intent.EXTRA_STREAM)) {
            is Uri -> uris += stream
            is List<*> -> stream.filterIsInstance<Uri>().forEach(uris::add)
        }
        return uris.toList()
    }

    /** The text the intent shares; null when it has none that counts (see the class). EXTRA_TEXT and EXTRA_SUBJECT are read as any CharSequence. */
    fun textOf(intent: Intent, files: Boolean): String? {
        val text = text(extra(intent, Intent.EXTRA_TEXT))
        val subject = text(extra(intent, Intent.EXTRA_SUBJECT))
        return when {
            text == null -> subject?.takeUnless { files }
            subject == null || subject in text -> text
            else -> "$subject\n$text"
        }
    }

    /**
     * A value of the intent's extras, or null when there is none that can be read. The activity is exported, so any
     * app can send an intent: extras that hold a class this app has not throw as they are read
     * ([android.os.BadParcelableException]), and such an intent shares nothing.
     */
    private fun extra(intent: Intent, key: String): Any? =
        try {
            @Suppress("DEPRECATION")
            intent.extras?.get(key)
        } catch (_: Exception) {
            null
        }

    /** A shared text as it reads: a list (SEND_MULTIPLE) joined by newlines; anything else, or blank, is none. */
    private fun text(value: Any?): String? =
        when (value) {
            null -> null
            is List<*> -> value.joinToString("\n") { text(it).orEmpty() }
            is CharSequence -> value.toString()
            else -> null
        }?.takeUnless { it.isBlank() }

    /** One share is read at a time, so two shared one after the other are offered in that order too. */
    private val reading = Mutex()

    /**
     * Reads what [intent] shares into [offer], in the order shared: the text at once, then each file as it is read,
     * then [Shared.TooMany] for those past [MAX_FILES].
     */
    suspend fun read(context: Context, intent: Intent, offer: (List<Shared>) -> Unit = ShareIntake::offer) = reading.withLock {
        val uris = urisOf(intent)
        textOf(intent, files = uris.isNotEmpty())?.let { offer(listOf(Shared.Text(it))) }
        val type = intent.type
        for (uri in uris.take(MAX_FILES)) offer(listOf(file(context, uri, type)))
        if (uris.size > MAX_FILES) offer(listOf(Shared.TooMany))
    }

    private suspend fun file(context: Context, uri: Uri, type: String?): Shared =
        when (val read = FileAttachLoader.read(context, uri, type)) {
            is StageFileResult.Read -> Shared.Attachment(read.name, attachmentSizeLabel(read.bytes.size.toLong()), kindOf(read.mime), read.mime, read.bytes)
            // what a file not read would have been is the share's to say: nothing else names its type
            is StageFileResult.NotRead -> read.refused().let { Shared.Refused(it.name, it.size, kindOf(type), it.reason) }
        }

    /** F19: a picture is whatever the type says is an image; everything else is a file. */
    fun kindOf(mime: String?): KargaAttachKind = if (mime?.startsWith("image/") == true) KargaAttachKind.Image else KargaAttachKind.File
}
