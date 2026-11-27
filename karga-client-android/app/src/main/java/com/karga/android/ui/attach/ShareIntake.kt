package com.karga.android.ui.attach

import com.karga.android.domain.ComposerAttachment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * N15 — the Share-sheet handoff point. Android delivers ACTION_SEND to the
 * ACTIVITY (MainActivity, which owns the content-resolver window in which
 * the shared URI is readable), but the composer lives behind the config
 * gate. The activity stages the shared file(s) into this process-local
 * intake as soon as they arrive; a composer on screen is meant to drain it.
 *
 * Open: the Karga chat does not drain this intake yet, so a share into the
 * app is staged here and nothing picks it up.
 *
 * Staging happens at intake time on purpose: a shared URI's read grant is
 * short-lived, so the bytes are copied while they are readable and the
 * chips survive anything afterwards.
 */
object ShareIntake {
    /** Monotonic delivery counter — the drain keys on it, so the same payload can arrive twice. */
    data class Payload(
        val seq: Int,
        val attachments: List<ComposerAttachment>,
        /** Why part of the share could not be staged, when that happened (never silent). */
        val notice: String? = null,
    )

    private val _pending = MutableStateFlow<Payload?>(null)
    val pending: StateFlow<Payload?> = _pending

    private var seq = 0

    /** The activity publishes a freshly-staged share; empty with no notice is ignored (nothing to stage). */
    fun offer(attachments: List<ComposerAttachment>, notice: String? = null) {
        if (attachments.isEmpty() && notice == null) return
        _pending.value = Payload(++seq, attachments, notice)
    }

    /** The route takes the current payload (compare [Payload.seq] before trusting a drain). */
    fun take(): Payload? = _pending.value

    /** The route consumed that payload — a later drain sees nothing until a new share arrives. */
    fun consume(seq: Int) {
        if (_pending.value?.seq == seq) _pending.value = null
    }
}
