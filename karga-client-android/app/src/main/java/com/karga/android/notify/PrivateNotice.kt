package com.karga.android.notify

import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import com.karga.android.R

/**
 * BL-13 (F42; D3, A9): the one builder every notice of the app is made from, whichever path posts it. It sets what
 * every notice shares: Karga's own small icon, VISIBILITY_PRIVATE, and the lock screen's public version (A9: "Karga",
 * "New activity — open Karga", one action "Open"), whose tap is the notice's own. Nothing is answered from a notice:
 * a caller adds an action only to open the app. The foreground service's silent entry is made elsewhere.
 */
internal fun privateNotice(context: Context, channel: String, tap: PendingIntent): NotificationCompat.Builder {
    val public = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.karga_notice)
        .setContentTitle(NotificationPolicy.PUBLIC_TITLE)
        .setContentText(NotificationPolicy.PUBLIC_TEXT)
        .setContentIntent(tap)
        .addAction(0, NotificationPolicy.OPEN, tap)
        .build()
    return NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.karga_notice)
        .setContentIntent(tap)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(public)
}
