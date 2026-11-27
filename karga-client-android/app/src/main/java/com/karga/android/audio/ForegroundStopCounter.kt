package com.karga.android.audio

import java.util.concurrent.atomic.AtomicInteger

/**
 * ST4-3: the ON_STOP edge — "the app left the foreground" (which is also what
 * screen-off looks like). V's answer on the decisions page: a take that is live
 * when he leaves the app stops cleanly and keeps the words heard so far; there
 * is no background capture and no `microphone` foreground-service type.
 *
 * The app registers its watcher when a take starts, with no way to know how many
 * activities are already started — so the counter starts at a neutral zero and a
 * stop that would drive it negative IS the edge (the activity that was already
 * running stopped, and nothing else is running). One activity (MainActivity)
 * makes that exactly right; extra activities (the scanner) only ever add starts.
 */
class ForegroundStopCounter {

    private val started = AtomicInteger(0)

    fun onStarted() {
        started.incrementAndGet()
    }

    /** true = this stop took the app out of the foreground. */
    fun onStopped(): Boolean {
        if (started.decrementAndGet() < 0) {
            started.set(0)
            return true
        }
        return false
    }

    fun reset() {
        started.set(0)
    }
}
