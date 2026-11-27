package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.net.ServerNotificationMode
import com.karga.android.net.ServerNotifications
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaTopBar

/**
 * Copy for the Notifications page (V, 2026-11-25: the mode is the server's, so its row opens a page that says what
 * is set and how to change it there, not a sheet that looks like a choice).
 */
internal object KargaNotificationsPageCopy {
    const val TITLE = "Notifications"
    const val MODE = "Mode"
    const val DELIVERY = "Delivery"
    const val THIS_PHONE = "This phone"
    const val ANDROID = "Android"
    const val MODES = "The three modes"
    const val COMMAND = "karga setup notifications"
    const val ALLOWED = "Allowed"
    const val BLOCKED = "Blocked"
    const val REGISTERED = "Registered"
    const val NOT_REGISTERED = "Not registered"
    fun changeOn(server: String): String = "The mode is set on the server. To change it, on $server run"
    const val CHANGE_BODY = "Choose Instant, Time-based or Off there. This phone picks up the new mode the next time it connects."
    const val INSTANT_LINE = "Instant: a content-free wake from Google when a reply is ready; Karga then fetches it from your server. Needs your own Firebase project."
    const val TIME_LINE = "Time-based: this phone checks your server for replies every 15, 30 or 60 minutes. No Firebase needed."
    const val OFF_LINE = "Off: no background checks. Replies arrive when you open Karga."

    fun modeName(mode: ServerNotificationMode): String = when (mode) {
        ServerNotificationMode.INSTANT -> "Instant"
        ServerNotificationMode.TIME -> "Time-based"
        ServerNotificationMode.OFF -> "Off"
    }

    fun delivery(n: ServerNotifications): String = when (n.mode) {
        ServerNotificationMode.INSTANT -> "A wake from Google when a reply is ready"
        ServerNotificationMode.TIME -> "Checks every ${n.intervalMinutes} minutes"
        ServerNotificationMode.OFF -> "When you open Karga"
    }

    fun facts(n: ServerNotifications, notificationsAllowed: Boolean): List<Pair<String, String>> = buildList {
        add(MODE to modeName(n.mode))
        add(DELIVERY to delivery(n))
        n.instant?.let { add(THIS_PHONE to if (it.registered) REGISTERED else NOT_REGISTERED) }
        if (n.mode != ServerNotificationMode.OFF) add(ANDROID to if (notificationsAllowed) ALLOWED else BLOCKED)
    }
}

/** The Notifications page: what the server's mode does for this phone, the three modes, and how to change it. */
@Composable
internal fun KargaNotificationsDetail(
    server: String,
    notifications: ServerNotifications,
    notificationsAllowed: Boolean,
    testLine: String?,
    onBack: () -> Unit,
    onCopy: () -> Unit,
    onSendTest: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaNotificationsPageCopy.TITLE, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            KargaFactsCard(
                badge = KargaNotificationsPageCopy.modeName(notifications.mode),
                rows = KargaNotificationsPageCopy.facts(notifications, notificationsAllowed) +
                    listOfNotNull(testLine?.let { "Test" to it }),
            )
            BasicText(
                KargaNotificationsPageCopy.MODES,
                style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
                modifier = Modifier.padding(start = 4.dp, top = 8.dp),
            )
            listOf(KargaNotificationsPageCopy.INSTANT_LINE, KargaNotificationsPageCopy.TIME_LINE, KargaNotificationsPageCopy.OFF_LINE).forEach {
                BasicText(it, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(horizontal = 4.dp))
            }
            BasicText(
                KargaNotificationsPageCopy.changeOn(server),
                style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
                modifier = Modifier.padding(start = 4.dp, top = 8.dp),
            )
            KargaCommandBlock(command = KargaNotificationsPageCopy.COMMAND, onCopy = onCopy, language = "shell")
            BasicText(KargaNotificationsPageCopy.CHANGE_BODY, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        if (onSendTest != null) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
                KargaButton(label = KargaNotificationsCopy.SEND_A_TEST, kind = KargaButtonKind.Secondary, onClick = onSendTest)
            }
        }
    }
}
