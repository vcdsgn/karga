package com.karga.android.service

import android.app.Notification
import android.app.NotificationManager
import android.os.Build

/**
 * When the foreground service's notice is shown at once.
 *
 * Android 12+ (API 31) holds back the notice of a foreground service that an app started from the background for
 * about ten seconds — the platform default for targetSdk 31+, so a short service finishes without ever showing one.
 * On the release recording the entry therefore surfaced at 0:20, after the reply it was keeping alive had notified
 * at 0:18, and read as a late extra. [BEHAVIOR] shows it at once instead, so the entry is visible for exactly as long
 * as the hold is: from the backgrounding edge to the teardown ([BackgroundHold]).
 *
 * Eligibility: the flag only removes a delay for a notice Android would show anyway. It never stands in for the
 * app's notification permission, a channel the user turned off, or a channel that does not exist — those keep the
 * platform default, and the service runs regardless (the user's settings are the system's to honour). Below API 31
 * the flag does not exist and the compat call is a no-op.
 */
object ServiceNoticePolicy {

    /** The platform's "show it now" flag; [androidx.core.app.NotificationCompat.Builder.setForegroundServiceBehavior] applies it from API 31. */
    const val BEHAVIOR: Int = Notification.FOREGROUND_SERVICE_IMMEDIATE

    fun immediate(sdkInt: Int, notificationsEnabled: Boolean, channelImportance: Int?): Boolean =
        sdkInt >= Build.VERSION_CODES.S && notificationsEnabled &&
            channelImportance != null && channelImportance != NotificationManager.IMPORTANCE_NONE
}
