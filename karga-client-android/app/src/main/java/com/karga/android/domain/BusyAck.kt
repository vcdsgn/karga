package com.karga.android.domain

import com.karga.android.contract.generated.PromptSubmitStatus

/**
 * N11.4 (5.3) — the mid-turn acknowledgement, composed per the busy-ack
 * contract (docs/contracts/busy-ack.md §2). The strings are Hermes' own
 * `gateway.busy.*` locale pair tails, bundled verbatim: the sidecar route
 * (`GET /v1/locale/busy-ack`) is not deployed yet, so the bundled copy IS
 * the source until the PM ships it (then this stays the 404 fallback).
 *
 * One acknowledgement per 30 s per turn — Telegram's own debounce
 * (run_busy.py:890) — the app path enforces it client-side (there is no
 * server-side debounce on tui_gateway).
 */
object BusyAck {
    const val DEBOUNCE_MS = 30_000L

    // gateway.busy.*, locales/en.yaml — head + tail pairs, verbatim.
    const val REDIRECTED = "↪ Redirected current run. I'll adjust using your correction."
    const val STEERED = "⏩ Steered into current run. Your message arrives after the next tool call."
    const val QUEUED = "⏳ Queued for the next turn. I'll respond once the current task finishes."
    const val INTERRUPTING = "⚡ Interrupting current task. I'll respond to your message shortly."

    /**
     * The contract's pair table. `modeInterrupt` is the app-known busy mode
     * (V's display.busy_input_mode = interrupt); a hard interrupt was
     * requested and performed only for a text-only mid-turn send — media
     * queues without interrupting, so it must never read as interrupting.
     */
    fun compose(
        status: PromptSubmitStatus,
        modeInterrupt: Boolean,
        hasImages: Boolean,
    ): String? =
        when (status) {
            PromptSubmitStatus.REDIRECTED -> {
                REDIRECTED
            }

            PromptSubmitStatus.STEERED -> {
                STEERED
            }

            PromptSubmitStatus.QUEUED -> {
                if (modeInterrupt && !hasImages) INTERRUPTING else QUEUED
            }

            else -> {
                null
            } // streaming: no acknowledgement line
        }

    /** True when a new line may render: none in the last 30 s of this turn. */
    fun allows(
        now: Long,
        lastAt: Long,
    ): Boolean = lastAt <= 0L || now - lastAt >= DEBOUNCE_MS
}
