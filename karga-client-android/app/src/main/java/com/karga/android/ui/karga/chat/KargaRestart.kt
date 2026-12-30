package com.karga.android.ui.karga.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.karga.android.ui.chat.HermesRestart
import com.karga.android.ui.chat.HermesRestartStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The words of restarting Hermes from Settings (K86). */
internal object KargaRestartCopy {
    const val ROW = "Restart Hermes"
    const val DETAIL = "When it’s stuck or acting up"
    const val RUNNING = "Restarting…"
    const val TITLE = "Restart Hermes?"
    fun body(server: String): String =
        "Replies in progress stop, and every bot and channel on $server goes quiet for a moment. Your chats are safe."
    const val CONFIRM = "Restart"
    const val CANCEL = "Not now"
    const val DONE = "Hermes is back"
    fun failed(server: String): String = "Hermes didn’t restart. Its log on $server says why."
    fun oldServer(server: String): String = "Karga on $server is too old for this. Run karga update there first."
    fun lost(server: String): String = "Lost touch with $server, so it’s unclear whether Hermes is back."
}

/** How a restart ended, as far as the phone can tell. */
internal enum class RestartEnd { Back, Failed, OldServer, Lost }

/** How often the restart is asked about, and for how long: Hermes waits up to a minute for its old gateway to go. */
private const val POLL_MS = 1_500L
private const val POLLS = 80

/**
 * Restarts Hermes' gateway and follows it to its end. The dashboard that answers is not the gateway that restarts,
 * but the way to it may blink, so an answer that does not come is asked for again until the time is up. A request
 * whose own answer is lost is followed as well: Hermes may have begun, and asking again is not the phone's to decide.
 */
internal suspend fun restartHermes(
    start: suspend () -> HermesRestart,
    status: suspend () -> HermesRestartStatus?,
    wait: suspend (Long) -> Unit = { delay(it) },
): RestartEnd {
    val started = start()
    if (started == HermesRestart.OldServer) return RestartEnd.OldServer
    if (started == HermesRestart.Refused) return RestartEnd.Failed
    var seenRunning = started == HermesRestart.Started
    repeat(POLLS) {
        wait(POLL_MS)
        val now = status() ?: return@repeat
        if (now.running) {
            seenRunning = true
            return@repeat
        }
        // with the request's answer lost and nothing seen running, an exit code may be an older restart's
        if (!seenRunning) return RestartEnd.Lost
        return when (now.exitCode) { 0 -> RestartEnd.Back; null -> RestartEnd.Lost; else -> RestartEnd.Failed }
    }
    return RestartEnd.Lost
}

/** The restart as Settings shows it: one at a time, and it goes on when Settings is closed. */
internal class KargaRestart(private val scope: CoroutineScope) {
    var running by mutableStateOf(false)
        private set

    fun begin(start: suspend () -> HermesRestart, status: suspend () -> HermesRestartStatus?, onEnd: (RestartEnd) -> Unit) {
        if (running) return
        running = true
        scope.launch {
            val end = try {
                restartHermes(start, status)
            } finally {
                running = false
            }
            onEnd(end)
        }
    }
}

internal fun RestartEnd.words(server: String): String = when (this) {
    RestartEnd.Back -> KargaRestartCopy.DONE
    RestartEnd.Failed -> KargaRestartCopy.failed(server)
    RestartEnd.OldServer -> KargaRestartCopy.oldServer(server)
    RestartEnd.Lost -> KargaRestartCopy.lost(server)
}
