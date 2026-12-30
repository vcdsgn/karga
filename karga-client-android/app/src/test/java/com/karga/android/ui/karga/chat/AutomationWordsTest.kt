package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.DeliveryTarget
import com.karga.android.ui.chat.HermesRestart
import com.karga.android.ui.chat.HermesRestartStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Schedules, moments and places in words, the changes asked for in one go, and a restart followed to its end. */
class AutomationWordsTest {
    private val now = LocalDateTime.of(2026, 3, 4, 12, 0) // a Wednesday

    @Test
    fun `a schedule is said as a person would`() {
        mapOf(
            "0 8 * * *" to "Every day at 08:00",
            "30 7,19 * * *" to "Every day at 07:30 and 19:30",
            "0 18 * * 1-5" to "Weekdays at 18:00",
            "0 9 * * 0" to "Sundays at 09:00",
            "0 9 * * 7" to "Sundays at 09:00",
            "0 9 * * sat,sun" to "Weekends at 09:00",
            "0 9 * * 1,3,5" to "Mondays, Wednesdays and Fridays at 09:00",
            "0 9 * * 5-1" to "Mondays, Fridays, Saturdays and Sundays at 09:00",
            "0 6 1 * *" to "Every month on the 1st at 06:00",
            "0 6 12 * *" to "Every month on the 12th at 06:00",
            "*/15 * * * *" to "Every 15 minutes",
            "0 * * * *" to "Every hour",
            "5 * * * *" to "Every hour at 05 past",
            "0 */6 * * *" to "Every 6 hours",
            "every 30m" to "Every 30 minutes",
            "every 360m" to "Every 6 hours",
            "every 1440m" to "Once a day",
            "once at 2026-03-06 17:00" to "Once, Friday at 17:00",
            "once at 2026-03-05T17:00:00" to "Once, tomorrow at 17:00",
        ).forEach { (raw, words) -> assertEquals(raw, words, scheduleWords(raw, now)) }
    }

    @Test
    fun `what has no short sentence stays as Hermes wrote it`() {
        for (raw in listOf("*/7 * * * *", "0 */5 * * *", "0 8 1 * 1", "0 8 * 2 *", "0 8 * * 1#2", "61 8 * * *", "0 8-17 * * *", "@daily", "?", ""))
            assertEquals(raw, scheduleWords(raw, now))
    }

    @Test
    fun `a moment is near or a date`() {
        fun said(day: Int, month: Int = 3, year: Int = 2026) = momentWords(LocalDateTime.of(year, month, day, 7, 5), now)
        assertEquals("Today at 07:05", said(4))
        assertEquals("Tomorrow at 07:05", said(5))
        assertEquals("Yesterday at 07:05", said(3))
        assertEquals("Monday at 07:05", said(9))
        assertEquals("Last Friday at 07:05", said(27, month = 2))
        assertEquals("20 Mar at 07:05", said(20))
        assertEquals("1 Jan 2027 at 07:05", said(1, 1, 2027))
        assertEquals(LocalDateTime.of(2026, 3, 4, 10, 0), localMoment("2026-03-04T08:00:00+00:00", ZoneId.of("+02:00")))
        assertEquals(null, localMoment("soon"))
    }

    private val telegram = DeliveryTarget("telegram", "Telegram", ready = true)
    private val targets = listOf(DeliveryTarget("local", "Local", ready = true), telegram, DeliveryTarget("discord", "Discord", ready = false))

    @Test
    fun `where a job reports is named, and never as Hermes' own token`() {
        assertEquals("This app", deliversToLabel(" Bot-Chat , bot-chat"))
        assertEquals("ops in this app", deliversToLabel("bot-chat:ops"))
        assertEquals("Telegram", deliversToLabel("telegram:-100:7"))
        assertEquals("Where it was set up and This app", deliversToLabel("origin,bot-chat"))
        for (nowhere in listOf(null, "", " , ", "local")) assertEquals("Nowhere", deliversToLabel(nowhere))
        assertTrue(reportsHere("origin,Bot-Chat"))
        assertFalse("another bot's chat is not this one's", reportsHere("bot-chat:ops"))
    }

    @Test
    fun `the places keep what the job has word for word, and offer only channels that are set up`() {
        val choices = deliveryChoices("telegram:-100:7", targets, "ops")
        assertEquals(listOf("bot-chat", "telegram:-100:7"), choices.map { it.token })
        assertEquals("telegram:-100:7", deliverOf(choices, setOf("telegram:-100:7")))
        assertEquals("bot-chat,telegram:-100:7", deliverOf(choices, setOf("telegram:-100:7", "bot-chat")))
        assertEquals("local", deliverOf(choices, emptySet()))
        assertEquals(listOf("bot-chat", "telegram"), deliveryChoices("bot-chat", targets, "ops").map { it.token })
    }

    private fun job(id: String) = AutomationJob(id, id, "", "", enabled = true, paused = false, nextRun = null, lastRun = null, lastStatus = null, deliver = null)

    @Test
    fun `several are asked one after another, past a refusal and not past a lost answer`() = runTest {
        val jobs = listOf("a", "b", "c").map(::job)
        assertEquals("3 automations moved", eachAutomation(jobs, "moved", "move") { JobAnswer.Done })
        assertEquals("2 automations moved. Couldn\u2019t move 1 automation.", eachAutomation(jobs, "moved", "move") { if (it.id == "b") JobAnswer.Refused else JobAnswer.Done })
        val asked = mutableListOf<String>()
        val line = eachAutomation(jobs, "deleted", "delete") { asked += it.id; if (it.id == "a") JobAnswer.Done else JobAnswer.Lost }
        assertEquals("1 automation deleted. Lost the connection, so check the other 2.", line)
        assertEquals(listOf("a", "b"), asked)
    }

    private suspend fun ends(started: HermesRestart, vararg answers: HermesRestartStatus?): RestartEnd {
        val left = answers.toMutableList()
        return restartHermes({ started }, { if (left.size > 1) left.removeAt(0) else left.single() }, wait = {})
    }

    @Test
    fun `a restart is followed to its exit code, over answers that do not come`() = runTest {
        val running = HermesRestartStatus(running = true, exitCode = null)
        val good = HermesRestartStatus(running = false, exitCode = 0)
        assertEquals(RestartEnd.Back, ends(HermesRestart.Started, running, null, null, running, good))
        assertEquals(RestartEnd.Failed, ends(HermesRestart.Started, running, good.copy(exitCode = 1)))
        assertEquals("no exit code is no word", RestartEnd.Lost, ends(HermesRestart.Started, good.copy(exitCode = null)))
        assertEquals("never an answer", RestartEnd.Lost, ends(HermesRestart.Started, null))
        assertEquals(RestartEnd.OldServer, ends(HermesRestart.OldServer, good))
        assertEquals(RestartEnd.Failed, ends(HermesRestart.Refused, good))
    }

    @Test
    fun `a restart whose own answer was lost is not called done by an older one's exit code`() = runTest {
        val good = HermesRestartStatus(running = false, exitCode = 0)
        assertEquals(RestartEnd.Lost, ends(HermesRestart.Unconfirmed, good))
        assertEquals(RestartEnd.Back, ends(HermesRestart.Unconfirmed, good.copy(running = true, exitCode = null), good))
    }
}
