package com.karga.android.notify

/**
 * Where a notification's tap opens the app: the matching pending card, the chat a reply ended in, or the cron channel
 * where a scheduled job's result is read — never an inline answer (DG6 §23).
 */
enum class KargaNotificationTarget { PendingApproval, PendingQuestion, Chat, CronChannel }

/**
 * A generic notification (DG6 §23): one title, one action, on locked and unlocked surfaces alike. It carries no body,
 * chat title, server name, command, question or user content.
 */
data class KargaNotice(val title: String, val action: String, val opens: KargaNotificationTarget)

/**
 * The words of every notice (DG6 §23; F42.01, A10), written once: [NotificationPolicy] builds each notice from them,
 * with a bot or without. No notice shows the text or the title of a chat, a job's name or its result; what a notice
 * says is decided here and nowhere else.
 */
object KargaNotifications {
    val APPROVAL = KargaNotice(title = "Approval needed", action = "Review", opens = KargaNotificationTarget.PendingApproval)
    val QUESTION = KargaNotice(title = "Hermes has a question", action = "Answer", opens = KargaNotificationTarget.PendingQuestion)

    /** A reply that ended. */
    val REPLY = KargaNotice(title = "Reply ready", action = "Open", opens = KargaNotificationTarget.Chat)

    /** A scheduled job's result, waiting in the cron channel. */
    val SCHEDULED_JOB = KargaNotice(title = "Scheduled job finished", action = "Open", opens = KargaNotificationTarget.CronChannel)

    /** The line under an approval's title: who waits for an answer ([bot] on a server with several), never what for. */
    fun approvalLine(bot: String?): String = "${bot ?: HERMES} is waiting for your answer."

    /** A question's title: [bot]'s on a server with several, else Hermes'. */
    fun questionTitle(bot: String?): String = if (bot == null) QUESTION.title else "$bot has a question"

    /** The line under a question's title (F16.03). */
    const val QUESTION_LINE = "Open Karga to answer it."

    /** The line under a reply's title: who has finished ([bot], else Hermes), never what was said. */
    fun replyLine(bot: String?): String = "${bot ?: HERMES} has finished."

    /** The line under a scheduled job's title. */
    const val SCHEDULED_JOB_LINE = "Open Karga to read the result."

    private const val HERMES = "Hermes"
}
