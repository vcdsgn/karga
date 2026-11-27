package com.karga.android.ui.karga.chat

/** Where a notification's tap opens the app: the matching pending card, never an inline answer (DG6 §23). */
enum class KargaNotificationTarget { PendingApproval, PendingQuestion }

/**
 * A generic notification (DG6 §23): one title, one action, on locked and unlocked surfaces alike. It carries no body,
 * chat title, server name, command, question or user content. Posting is not authorized here: the delivery transport
 * is still open (BRIEF §5).
 */
data class KargaNotice(val title: String, val action: String, val opens: KargaNotificationTarget)

object KargaNotifications {
    val APPROVAL = KargaNotice(title = "Approval needed", action = "Review", opens = KargaNotificationTarget.PendingApproval)
    val QUESTION = KargaNotice(title = "Hermes has a question", action = "Answer", opens = KargaNotificationTarget.PendingQuestion)
}
