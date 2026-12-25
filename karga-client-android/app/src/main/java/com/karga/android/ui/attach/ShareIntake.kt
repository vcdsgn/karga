package com.karga.android.ui.attach

import com.karga.android.ui.karga.chat.KargaAttachKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * BL-20: one item of a share from another app, as the composer takes it.
 */
sealed interface Shared {
    /** Text (a link, a selection): it joins the draft after what is typed there. */
    data class Text(val text: String) : Shared

    /** A file read whole, with its bytes; a picture's tile shows the photo itself. */
    data class Attachment(val name: String, val size: String, val kind: KargaAttachKind, val mime: String, val bytes: ByteArray) : Shared

    /** A file that could not be read; its tile says [reason], as a refused attachment's does (F19.06). */
    data class Refused(val name: String, val size: String, val kind: KargaAttachKind, val reason: String) : Shared

    /** A share had more files than are read; the composer says so. */
    data object TooMany : Shared
}

/**
 * BL-20: the Share sheet's handoff point. Android delivers ACTION_SEND and ACTION_SEND_MULTIPLE to MainActivity,
 * which reads what the intent carries at once (a shared URI's read grant is short-lived, so the bytes are copied while
 * they are readable) and offers it here in the order shared. The chat's route takes what the composer can hold
 * ([take]); what it cannot take yet waits here, in its place. A share offered before the one before it was taken is
 * kept beside it, never in place of it.
 */
object ShareIntake {
    private val lock = Any()
    private val _pending = MutableStateFlow<List<Shared>>(emptyList())
    /** What waits, oldest first. */
    val pending: StateFlow<List<Shared>> = _pending.asStateFlow()

    /** Adds [items] to the end of what waits; nothing is ignored. */
    fun offer(items: List<Shared>) {
        if (items.isEmpty()) return
        synchronized(lock) { _pending.value = _pending.value + items }
    }

    /** Removes and returns, in one step, the items [can] take now; the others keep their place. */
    fun take(can: (Shared) -> Boolean): List<Shared> = synchronized(lock) {
        val (taken, kept) = _pending.value.partition(can)
        if (taken.isNotEmpty()) _pending.value = kept
        taken
    }

    /** Forgets what waits (tests and previews: the intake lives as long as the process). */
    internal fun clear() {
        synchronized(lock) { _pending.value = emptyList() }
    }
}
