package com.karga.android.domain

import java.io.IOException

/**
 * `/update` and `/restart` the way the Hermes Desktop command center does them
 * (`apps/desktop/src/app/command-center/index.tsx` `runSystemAction`): start through a REST action,
 * then poll that action's status until it stops running. The CLI `slash.exec` path is never used —
 * its handler opens a terminal modal that hangs headless.
 *
 *   update:  POST /api/hermes/update        → action "hermes-update"
 *   restart: POST /api/gateway/restart      → action "gateway-restart"
 *   status:  GET  /api/actions/{name}/status?lines=180
 */
enum class HermesActionKind(val actionName: String) {
    UPDATE("hermes-update"),
    RESTART("gateway-restart"),
}

data class HermesActionStart(
    val ok: Boolean,
    val name: String,
    /** The backend's own refusal text (`message`) when [ok] is false. */
    val message: String? = null,
)

data class HermesActionStatus(
    val running: Boolean,
    val exitCode: Int?,
    val lines: List<String>,
)

/** Transport-agnostic view of the four dashboard endpoints; the OkHttp/sidecar impl lives in `net`. */
interface HermesActionsApi {
    suspend fun start(kind: HermesActionKind): HermesActionStart
    suspend fun status(kind: HermesActionKind, lines: Int): HermesActionStatus
}

/**
 * User-facing copy. Every string is Hermes' own — none is invented here:
 *  - [UPDATE_STARTING], [UPDATE_START_FAILED], [RESTARTING]: gateway locale `locales/en.yaml`
 *    (`update.starting`, `update.start_failed`, `restart.restarting`), the strings Telegram shows.
 *  - [DONE], [FAILED], [RESTART_FAILED], [BACKEND_RESTARTING], [BACKEND_NO_RETURN]: Desktop `i18n/en.ts`
 *    (`commandCenter.actionDone` / `actionFailed` / `gatewayRestartFailed`, `…applyStatus.restarting` / `noReturn`).
 */
object HermesActionStrings {
    const val UPDATE_STARTING = "☤ Starting Hermes update… I'll stream progress here."
    fun updateStartFailed(error: String) = "✗ Failed to start update: $error"
    const val RESTARTING =
        "♻ Restarting gateway. If you aren't notified within 60 seconds, restart from the console with `hermes gateway restart`."
    const val DONE = "done"
    const val FAILED = "failed"
    const val RESTART_FAILED = "Gateway restart failed."
    const val BACKEND_RESTARTING = "Backend restarting to load the update…"
    const val BACKEND_NO_RETURN =
        "Backend didn’t come back online. The update may not have completed — check the backend host."
}

/**
 * The state machine: start → poll → (backend may drop mid-way: say so, keep polling until it is back, which
 * is the resync) → one terminal note. Emits transcript notes only at transitions, never per poll.
 */
class HermesActionFlow(
    private val api: HermesActionsApi,
    private val pause: suspend (Long) -> Unit,
    private val pollMs: Long = POLL_MS,
    private val maxPolls: Int = MAX_POLLS,
) {
    /** Terminal states, for tests and the VM. */
    sealed interface Result {
        data object Done : Result
        data object Failed : Result
        data object NoReturn : Result
        data object Refused : Result
    }

    suspend fun run(kind: HermesActionKind, emit: (String) -> Unit): Result {
        emit(if (kind == HermesActionKind.UPDATE) HermesActionStrings.UPDATE_STARTING else HermesActionStrings.RESTARTING)
        val started = try {
            api.start(kind)
        } catch (e: IOException) {
            emit(startFailure(kind, e.message ?: e.javaClass.simpleName))
            return Result.Refused
        }
        if (!started.ok) {
            emit(startFailure(kind, started.message.orEmpty()))
            return Result.Refused
        }
        var dropped = false
        repeat(maxPolls) {
            pause(pollMs)
            val status = try {
                api.status(kind, STATUS_LINES)
            } catch (e: IOException) {
                // the backend is restarting under us (update pulls, then restarts the dashboard)
                if (!dropped) {
                    dropped = true
                    emit(HermesActionStrings.BACKEND_RESTARTING)
                }
                return@repeat
            }
            if (!status.running) return finish(kind, status, emit)
        }
        emit(HermesActionStrings.BACKEND_NO_RETURN)
        return Result.NoReturn
    }

    private fun startFailure(kind: HermesActionKind, error: String): String =
        if (kind == HermesActionKind.UPDATE) HermesActionStrings.updateStartFailed(error)
        else error.ifBlank { HermesActionStrings.RESTART_FAILED }

    private fun finish(kind: HermesActionKind, status: HermesActionStatus, emit: (String) -> Unit): Result {
        // Desktop: `(exit_code ?? 0) === 0` is success (a restarted backend reports no exit code).
        val ok = (status.exitCode ?: 0) == 0
        val head = when {
            ok -> HermesActionStrings.DONE
            kind == HermesActionKind.RESTART -> HermesActionStrings.RESTART_FAILED
            else -> HermesActionStrings.FAILED
        }
        val tail = status.lines.map { it.trim() }.filter { it.isNotEmpty() }.takeLast(TAIL_LINES)
        emit((listOf(head) + tail).joinToString("\n"))
        return if (ok) Result.Done else Result.Failed
    }

    companion object {
        /** Desktop polls every 1.2 s; 100 polls ≈ 2 min tolerates an update's backend restart. */
        const val POLL_MS = 1200L
        const val MAX_POLLS = 100
        const val STATUS_LINES = 180
        const val TAIL_LINES = 6
    }
}
