package com.karga.android.net

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.karga.android.KargaApplication
import com.karga.android.notify.WakeTrigger
import java.util.concurrent.TimeUnit

/**
 * N14 — the D fallback (R4c §5): the SAME wake-fetch path as the FCM
 * doorbell minus the trigger. Runs when push is unavailable (no Firebase
 * config in this build, no Play services, sidecar without push routes /
 * push disabled, registration rejected): the worker starts the wake
 * (FGS from the WorkManager background-start exemption) → connect →
 * replay → notify → teardown. Nothing is lost by the 15 min interval:
 * the dashboard's session history is the buffer (R4c §6).
 */
class FallbackSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // A connection the server refused is halted: the periodic wake must not reconnect it every 15 min.
        if (FallbackPolicy.skipsWake(WakeTrigger.FALLBACK, FallbackHalt.isHalted(applicationContext))) return Result.success()
        val runtime = (applicationContext as? KargaApplication)?.runtime ?: return Result.success()
        runtime.onPushWake(WakeTrigger.FALLBACK)
        return Result.success()
    }
}

/**
 * Durable "the server refused this phone" marker. Set when a connection halts, cleared when it comes
 * online. While set, the periodic fallback does nothing; opening the app still connects.
 */
object FallbackHalt {
    private const val PREFS = "karga_fallback"
    private const val KEY_HALTED = "halted"

    fun isHalted(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HALTED, false)

    fun mark(context: Context, halted: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HALTED, halted).apply()
    }
}

/** Pure fallback decisions (JVM-testable); the WorkManager glue is [FallbackSync]. */
object FallbackPolicy {
    /** The platform floor (R4c §5/§6: "interval 15 min, the documented minimum"). */
    const val INTERVAL_MINUTES: Long = 15L

    /** WorkManager refuses a shorter period (K44: a server's interval is raised to it). */
    const val MIN_INTERVAL_MINUTES: Long = 15L

    const val UNIQUE_WORK_NAME = "karga-fallback-sync"

    /**
     * The fallback runs whenever delivery is NOT confirmed push — including
     * [DeliveryMode.Checking] (scheduled at boot; cancelled by the first
     * register 200). Push confirmed → never: the doorbell owns waking.
     */
    fun shouldRun(mode: DeliveryMode): Boolean = when (mode) {
        // K44: a known server's Off, Instant and not-ready modes never run the build's fallback.
        DeliveryMode.PushInstant, DeliveryMode.Off, is DeliveryMode.NeedsAttention -> false
        else -> true
    }

    /** A halted connection (the server refused this phone) is not revived by the periodic fallback. */
    fun skipsWake(trigger: WakeTrigger, halted: Boolean): Boolean = halted && trigger == WakeTrigger.FALLBACK
}

/** WorkManager glue — unique periodic work, updated in place (a new interval does not wait for the old one). */
object FallbackSync {

    /**
     * [intervalMinutes] is the server's own for a Time-based server (K44),
     * else the platform floor; anything under the floor is raised to it.
     */
    fun schedule(context: Context, intervalMinutes: Long = FallbackPolicy.INTERVAL_MINUTES) {
        val minutes = intervalMinutes.coerceAtLeast(FallbackPolicy.MIN_INTERVAL_MINUTES)
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            FallbackPolicy.UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<FallbackSyncWorker>(minutes, TimeUnit.MINUTES).build(),
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(FallbackPolicy.UNIQUE_WORK_NAME)
    }
}
