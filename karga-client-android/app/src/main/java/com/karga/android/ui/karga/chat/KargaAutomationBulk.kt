package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.DeliveryChange

/** The words of acting on several automations at once. */
internal object KargaAutomationBulkCopy {
    private fun jobs(n: Int) = if (n == 1) "1 automation" else "$n automations"
    fun count(n: Int): String = if (n == 0) "Choose automations" else "$n selected"
    fun deleteTitle(n: Int, name: String): String = if (n == 1) "Delete “$name”?" else "Delete $n automations?"
    fun deleteBody(n: Int): String = if (n == 1) "It won’t run again. What it already sent you stays." else "They won’t run again. What they already sent you stays."

    /** One line for what was asked: what went through, then what did not. */
    fun result(done: Int, of: Int, did: String, couldnt: String, lost: Boolean): String {
        val went = if (done > 0) "${jobs(done)} $did" else null
        val left = of - done
        val stayed = when {
            left == 0 -> null
            lost -> "Lost the connection, so check ${if (left == 1) "the last one" else "the other $left"}."
            else -> "Couldn’t $couldnt ${jobs(left)}."
        }
        return listOfNotNull(went, stayed).joinToString(". ")
    }
}

/** How one job answered: done, refused, or no answer at all, which ends the run for the rest. */
internal enum class JobAnswer { Done, Refused, Lost }

/** Asks [each] of [jobs], one after another; the first answer that does not come ends it. */
internal suspend fun eachAutomation(jobs: List<AutomationJob>, did: String, couldnt: String, each: suspend (AutomationJob) -> JobAnswer): String {
    var done = 0
    for (job in jobs) when (each(job)) {
        JobAnswer.Done -> done++
        JobAnswer.Refused -> Unit
        JobAnswer.Lost -> return KargaAutomationBulkCopy.result(done, jobs.size, did, couldnt, lost = true)
    }
    return KargaAutomationBulkCopy.result(done, jobs.size, did, couldnt, lost = false)
}

internal fun DeliveryChange.asAnswer(): JobAnswer = when (this) {
    is DeliveryChange.Saved -> JobAnswer.Done
    DeliveryChange.Refused -> JobAnswer.Refused
    DeliveryChange.Unconfirmed -> JobAnswer.Lost
}

internal fun Boolean?.asAnswer(): JobAnswer = when (this) {
    true -> JobAnswer.Done
    false -> JobAnswer.Refused
    null -> JobAnswer.Lost
}
