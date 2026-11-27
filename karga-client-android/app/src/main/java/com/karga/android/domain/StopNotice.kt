package com.karga.android.domain

/**
 * B1: the Stop notice — Telegram's exact copy, from Hermes' own locale
 * (`locales/en.yaml` → `gateway.stop.stopped` / `gateway.stop.stopped_pending`,
 * the strings the Telegram gateway itself replies with on /stop:
 * `gateway/slash_commands.py` `_handle_stop_command`).
 *
 * The strings are served from the INSTALLED Hermes through the sidecar
 * (`GET /v1/locale/stop-notice`, like B0's stt-config) so they follow
 * Hermes updates; [BUNDLED] is the fallback copy only.
 */
object StopNotice {

    /** Locale key `gateway.stop.stopped` — the agent had started (something was streaming). */
    const val KEY_STOPPED = "gateway.stop.stopped"

    /** Locale key `gateway.stop.stopped_pending` — nothing had streamed yet (Telegram's pending sentinel). */
    const val KEY_STOPPED_PENDING = "gateway.stop.stopped_pending"

    /** Bundled fallback, byte-identical to `locales/en.yaml` at the time of B1. */
    const val BUNDLED_STOPPED = "⚡ Stopped. You can continue this session."

    /** Bundled fallback, byte-identical to `locales/en.yaml` at the time of B1. */
    const val BUNDLED_STOPPED_PENDING =
        "⚡ Stopped. The agent hadn't started yet — you can continue this session."

    /** The two server-delivered strings (or the bundled copy). */
    data class Strings(val stopped: String, val stoppedPending: String) {
        companion object {
            val BUNDLED = Strings(BUNDLED_STOPPED, BUNDLED_STOPPED_PENDING)
        }
    }

    /**
     * Telegram's selection (`_handle_stop_command`): a pending-sentinel stop
     * (the agent never started — no open streaming row at Stop time) gets
     * `stopped_pending`; a stop of a running agent gets `stopped`.
     *
     * @param started whether the turn had started when Stop was pressed —
     *   i.e. an assistant streaming row was open (message.start seen).
     */
    fun select(started: Boolean, strings: Strings = Strings.BUNDLED): String =
        if (started) strings.stopped else strings.stoppedPending

    /**
     * True when a row's text IS a stop notice — the dedup guard so a second
     * Stop with nothing new streamed never stacks a second notice row.
     * Matches both the bundled copy and whatever the installed Hermes serves
     * (a persisted bundled row stays recognized after a server update).
     */
    fun isNotice(text: String, strings: Strings = Strings.BUNDLED): Boolean =
        text == strings.stopped || text == strings.stoppedPending ||
            text == BUNDLED_STOPPED || text == BUNDLED_STOPPED_PENDING

    /**
     * R2-g2C: the DISPLAY copy — the leading pictograph stripped from every
     * stop string, bundled (`⚡ Stopped. …`) and gateway-served alike. R1
     * `2-stopped` draws the sentence alone; the glyph was the app's own
     * addition. Dedup ([isNotice]) still matches the FULL strings.
     */
    private val LEAD_PICTOGRAPH = Regex("^\\s*[^\\p{L}\\p{N}]+\\s*")

    fun display(text: String): String = text.replaceFirst(LEAD_PICTOGRAPH, "")
}
