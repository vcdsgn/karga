package com.karga.android.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.karga.android.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Foreground service (A9) keeping the application-scoped transport alive
 * while the app is backgrounded: a silent, static 'Karga' notification (the sync channel can be turned off on Android 13+; the service stays).
 * Started and stopped by the runtime's hold ([BackgroundHold]): the backgrounding edge and every wake start it,
 * the end of the last legitimate hold and MainActivity.onStart stop it. The
 * transport itself (ClientRuntime) is process-scoped — this service
 * only holds the process at foreground priority so Doze doesn't freeze
 * the heartbeat mid-conversation. Plain Service: no lifecycle-service
 * dependency.
 */
class ConnectionForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground() // static, silent: no status chatter — messages get their own notifications
    }

    /**
     * N14 (R4c §5): a start while nothing holds the connection (a sticky
     * system restart after process death) is treated as a wake — fetch,
     * notify, then park. Starts from MainActivity.onStop (a live hold) and
     * from the wake path (doorbell / fallback tick) carry their own hold and
     * are no-ops there.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService() call REQUIRES a startForeground() for THAT start, and onCreate runs only
        // for a service's first one. When an activity recreate stops and restarts the service within milliseconds,
        // Android keeps the instance alive and delivers only this method, so nothing had called startForeground()
        // and the system killed the app ("did not then call Service.startForeground()", found on the device when
        // a theme change recreated the activity). This makes the contract hold on every start; repeating the call
        // on the first one only re-posts the same notification.
        startInForeground()
        if (delivered()) {
            // a stop came while this start was on its way: the contract is met above, so now stop cleanly
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        (application as? com.karga.android.KargaApplication)?.runtime?.onServiceStarted()
        return START_STICKY
    }

    /**
     * Android 15+ timeouts apply to dataSync / mediaProcessing / shortService only; specialUse has none, so this
     * should never fire. If a future platform caps it anyway, stop inside the allowed seconds (the system throws
     * otherwise); the transport lives in the process and reconnects on its own backoff, and the next foreground
     * transition (or boot of the activity) starts the service again.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int) {
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startInForeground() {
        ServiceCompat.startForeground(
            this,
            SYNC_NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            },
        )
    }

    private fun buildNotification(): Notification {
        val tap = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, com.karga.android.notify.NotificationChannels.CONNECTION)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(NOTIFICATION_TEXT)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(tap)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        val manager = androidx.core.app.NotificationManagerCompat.from(this)
        val channel = manager.getNotificationChannel(com.karga.android.notify.NotificationChannels.CONNECTION)
        if (ServiceNoticePolicy.immediate(Build.VERSION.SDK_INT, manager.areNotificationsEnabled(), channel?.importance)) {
            // Android 12+ otherwise holds a notice for a service started from the background for ~10 s: the entry
            // surfaced after the reply it kept alive. At once, the entry shows for exactly as long as the hold is.
            builder.setForegroundServiceBehavior(ServiceNoticePolicy.BEHAVIOR)
        }
        return builder.build()
    }

    companion object {
        private const val SYNC_NOTIFICATION_ID = 1
        const val NOTIFICATION_TEXT = "Karga"

        /** Starts asked for and not yet delivered to [onStartCommand]. */
        private val pending = java.util.concurrent.atomic.AtomicInteger(0)
        /** A stop asked for while a start was still on its way. */
        @Volatile private var stopWhenDelivered = false

        fun start(context: Context) {
            pending.incrementAndGet()
            stopWhenDelivered = false
            try {
                context.startForegroundService(Intent(context, ConnectionForegroundService::class.java))
            } catch (refused: RuntimeException) {
                pending.decrementAndGet()
                throw refused
            }
        }

        /**
         * Stops the service. A stop right after a start, before Android has delivered it, used to remove the service
         * before it could call startForeground(), and Android killed the app for the unanswered start
         * ("did not then call Service.startForeground()", seen on the S9 every 30 minutes, the background wake check
         * starting and parking at once). Such a stop now waits for the start, which answers and then stops.
         */
        fun stop(context: Context) {
            if (pending.get() > 0) {
                stopWhenDelivered = true
            } else {
                context.stopService(Intent(context, ConnectionForegroundService::class.java))
            }
        }

        /** One start delivered; true when a stop is waiting for it and no other start is on its way. */
        internal fun delivered(): Boolean {
            val left = pending.updateAndGet { (it - 1).coerceAtLeast(0) }
            if (left == 0 && stopWhenDelivered) {
                stopWhenDelivered = false
                return true
            }
            return false
        }
    }
}
