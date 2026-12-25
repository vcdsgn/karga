package com.karga.android.ui.karga.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.karga.android.notify.NoticeOpen
import com.karga.android.ui.attach.ShareIntent
import com.karga.android.ui.attach.ShareIntake
import com.karga.android.ui.attach.Shared
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest

/** BL-20: the composer's lines for a share from another app. */
internal object KargaShareCopy {
    /** Whatever is kept waits for the connection. */
    const val WHEN_CONNECTED = "What you shared is added when you're connected."
    /** A file waits behind a reply, or behind a message that waits. */
    const val WHEN_REPLY_ENDED = "The shared file is added when the reply has ended."
    /** [count] is the most files one share reads. */
    fun tooMany(count: Int): String = "Only the first $count shared files were added."

    /**
     * How long what was shared must have waited for the connection before the line says so: an app back from the
     * background reconnects in a second or two on every share, and a line that flashes each time is noise.
     */
    const val CONNECTED_LINE_AFTER_MS = 2_000L
}

/** Why what was shared is still kept, as the composer says it; [None] when nothing is kept, or it is a moment. */
internal enum class Kept { None, ForConnection, ForReply }

/** One stretch of a reason: since when, and whether its line was said. A line is said once per share; a new reason is a new line. */
private class Stretch(val reason: Kept, val since: Long, val said: Boolean)

/**
 * BL-20: what another app shared stands in the composer ([ShareIntake]). [KargaChatRoute] composes it for a paired
 * server alone, so a share waits through the splash, the welcome, pairing and the demo.
 *
 * The intake, the chat's state, its connection and the notice a tap asked for are followed together, and what the chat
 * can hold now is taken, once: text, pictures, a refused tile and the line for the files a share had too many, once no
 * chat loads; a file besides that only while the connection is Online, no reply runs and no message waits, for a file
 * goes up to the server as it is added, where a picture keeps its bytes until its message goes
 * ([TypedChatController.addAttachment]). What is kept back stays in the intake, in its place, and the composer says why,
 * as [keptReason] reads it: whatever is kept while the connection is down, after [KargaShareCopy.CONNECTED_LINE_AFTER_MS];
 * a file kept behind a reply, at once; nothing while a chat loads or a tapped notice waits (BL-14), which are moments.
 * While a notice waits nothing is taken either: the chat it opens is a state of its own, which keeps the draft and
 * nothing staged.
 *
 * [onTaken] closes what lies over the chat, as a tapped notice does, whenever anything is taken.
 */
@Composable
internal fun KargaShare(chat: TypedChatController, notice: StateFlow<NoticeOpen?>? = null, onTaken: () -> Unit) {
    // the stretch of the reason what is kept is kept for; nothing kept and nothing said so far
    val stretch = remember { mutableStateOf(Stretch(Kept.None, 0L, said = true)) }
    LaunchedEffect(chat, notice) {
        // the stored chat a launch restores is on its way from here (idempotent: the route asks first): a share waits for it
        chat.loadHistory()
        combine(ShareIntake.pending, chat.state, chat.connection(), notice ?: NO_NOTICE) { _, _, connection, _ -> connection }
            .collectLatest { connection ->
                // decided as things are when it takes, on this thread: a value a flow handed over can be a step behind
                if (notice?.value != null) return@collectLatest
                val state = chat.state.value
                val taken = ShareIntake.take { it.canTakeNow(state, connection) }
                if (taken.isNotEmpty()) onTaken()
                taken.forEach { chat.stage(it) }
                val reason = keptReason(ShareIntake.pending.value, chat.state.value, connection)
                val current = stretch.value
                if (reason == Kept.None) {
                    stretch.value = Stretch(Kept.None, 0L, said = true)
                    return@collectLatest
                }
                val begun = if (current.reason == reason) current else Stretch(reason, System.nanoTime(), said = false).also { stretch.value = it }
                if (begun.said) return@collectLatest
                if (reason == Kept.ForConnection) {
                    // a newer change starts this block over, with the time that is left of the wait
                    val waited = (System.nanoTime() - begun.since) / 1_000_000
                    delay((KargaShareCopy.CONNECTED_LINE_AFTER_MS - waited).coerceAtLeast(0))
                }
                chat.note(if (reason == Kept.ForConnection) KargaShareCopy.WHEN_CONNECTED else KargaShareCopy.WHEN_REPLY_ENDED)
                stretch.value = Stretch(reason, begun.since, said = true)
            }
    }
}

/**
 * Why what is kept is kept: the connection is down, whatever it is (a chat that loads with no connection keeps it
 * all); else, while a chat loads, nothing (a moment); else a file, behind a reply or a message that waits.
 */
internal fun keptReason(kept: List<Shared>, state: TypedChatState, connection: ConnectionNote): Kept = when {
    kept.isEmpty() -> Kept.None
    connection != ConnectionNote.Online -> Kept.ForConnection
    state.loadingChat -> Kept.None
    else -> Kept.ForReply
}

/** Whether the composer holds [this] now: see [KargaShare]. */
private fun Shared.canTakeNow(state: TypedChatState, connection: ConnectionNote): Boolean =
    !state.loadingChat && (this !is Shared.Attachment || kind == KargaAttachKind.Image ||
        (connection == ConnectionNote.Online && !state.busy && state.waiting.isEmpty()))

/** BL-20: one shared item goes into the composer; nothing is sent. */
private fun TypedChatController.stage(item: Shared) {
    when (item) {
        is Shared.Text -> share(item.text)
        is Shared.Attachment -> addAttachment(item.name, item.size, item.kind, item.mime, item.bytes)
        is Shared.Refused -> refuseAttachment(item.name, item.size, item.kind, item.reason)
        Shared.TooMany -> note(KargaShareCopy.tooMany(ShareIntent.MAX_FILES))
    }
}

/** No notice waiting: for a route that was given none. */
private val NO_NOTICE = MutableStateFlow<NoticeOpen?>(null)
