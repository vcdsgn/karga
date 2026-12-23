package com.karga.android.notify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.karga.android.MainActivity

/**
 * BL-14: what a tapped notice opens — the bot it names (none: the default bot's) at the stored chat it announces,
 * when it knows it. One request lives in the runtime until the chat can be opened; the newest tap wins, and a
 * request nothing takes is dropped when the person opens a chat themselves.
 */
data class NoticeOpen(val bot: String?, val storedId: String?)

/** BL-14: the bot a notice's intent names; absent, the default bot's. */
const val EXTRA_OPEN_BOT = "com.karga.android.open_bot"

/** BL-14: the stored chat a notice's intent opens, when the notice knows it. The value is the installed version's, so its notices still open their chat. */
const val EXTRA_OPEN_STORED_ID = "com.karga.android.open_wake_session"

/** The installed version's scheduled-job tap asked for the Bot Chat with this flag; it is read once more after an update. */
const val EXTRA_OPEN_CRON_CHANNEL_LEGACY = "com.karga.android.open_cron_channel"

/**
 * What [intent] asks to open. Null when it carries nothing to open: the notice only brought the app forward, and
 * the chat that was on screen stays. The installed version's cron flag opens the Bot Chat, [cronStoredId] once it
 * is bound.
 */
fun noticeOpenOf(intent: Intent, cronStoredId: String?): NoticeOpen? {
    val bot = intent.getStringExtra(EXTRA_OPEN_BOT)
    val storedId = intent.getStringExtra(EXTRA_OPEN_STORED_ID)
    if (bot == null && storedId == null) {
        if (!intent.getBooleanExtra(EXTRA_OPEN_CRON_CHANNEL_LEGACY, false)) return null
        return NoticeOpen(bot = null, storedId = cronStoredId)
    }
    return NoticeOpen(bot = bot, storedId = storedId)
}

/**
 * The tap of the notice [key]: an intent to [MainActivity] carrying [open], under a request code of the notice's
 * own. Two notices never share a PendingIntent: extras are no part of an intent's identity, so under one request
 * code the last notice's extras would stand for every notice's tap.
 */
internal fun noticeTap(context: Context, key: String, open: NoticeOpen?): PendingIntent =
    PendingIntent.getActivity(
        context,
        key.hashCode(),
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                open?.bot?.let { putExtra(EXTRA_OPEN_BOT, it) }
                open?.storedId?.let { putExtra(EXTRA_OPEN_STORED_ID, it) }
            },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
