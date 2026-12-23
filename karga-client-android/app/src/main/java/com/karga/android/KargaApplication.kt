package com.karga.android

import android.app.Application
import com.karga.android.notify.NotificationChannels
import com.karga.android.notify.NotificationCoordinator

/** Owns the application-scoped [ClientRuntime] (transport stack). Open so that a test's application can configure what the runtime asks of the platform as it starts. */
open class KargaApplication : Application() {

    lateinit var runtime: ClientRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.createAll(this)
        runtime = ClientRuntime(this)
        runtime.notificationCoordinator =
            NotificationCoordinator(
                this,
                runtime.clients,
                runtime.foregroundTracker,
                cronRuntimeSession = runtime.cronChannel.cronRuntimeId,
                cronStoredId = runtime.cronChannel.cronStoredId,
                bots = runtime.botNotices,
            )
        // N16 P3 (R4e C2): the client starts with the PROCESS, not the UI —
        // a sticky-restarted service process is never client-less again.
        runtime.startWhenConfigured()
    }
}
