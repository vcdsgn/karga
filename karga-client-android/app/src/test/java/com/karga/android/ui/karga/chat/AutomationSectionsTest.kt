package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.AutomationJob
import org.junit.Assert.assertEquals
import org.junit.Test

/** The automations list groups jobs as active or paused (Figma F22.01, todo #131). */
class AutomationSectionsTest {

    private fun job(name: String, paused: Boolean = false, enabled: Boolean = true) = AutomationJob(
        id = "id-$name",
        name = name,
        schedule = "every 1h",
        prompt = "check",
        enabled = enabled,
        paused = paused,
        nextRun = null,
        lastRun = null,
        lastStatus = null,
        deliver = null,
    )

    @Test
    fun `active jobs come first and paused or disabled jobs follow`() {
        val sections = automationSections(listOf(job("backup"), job("mail", paused = true), job("disk", enabled = false)))
        assertEquals(listOf("On", "Paused"), sections.map { it.label })
        assertEquals(listOf("backup"), sections[0].items.map { it.name })
        assertEquals(listOf("mail", "disk"), sections[1].items.map { it.name })
        assertEquals(KargaAutomationState.Paused, sections[1].items[1].state)
    }

    @Test
    fun `no jobs give no sections`() {
        assertEquals(emptyList<KargaAutomationSection>(), automationSections(emptyList()))
    }

    private val noon = java.time.LocalDateTime.of(2026, 3, 4, 12, 0) // a Wednesday

    @Test
    fun `a row says when it runs, then the one thing worth knowing`() {
        fun line(job: AutomationJob) = automationLine(job, noon)
        val daily = job("report").copy(schedule = "0 8 * * *")
        assertEquals("Every day at 08:00", line(daily.copy(deliver = "bot-chat")))
        assertEquals("Every day at 08:00 \u00b7 Telegram", line(daily.copy(deliver = "telegram:-100:7")))
        assertEquals("Every day at 08:00 \u00b7 reports nowhere", line(daily.copy(deliver = "local")))
        assertEquals("reaches this app as well: nothing to say", "Every day at 08:00", line(daily.copy(deliver = "origin,bot-chat")))
        assertEquals("a failure comes first", "Every day at 08:00 \u00b7 last run failed", line(daily.copy(deliver = "telegram", lastStatus = "error")))
    }

    @Test
    fun `the facts are said on this phone's clock, and never as Hermes' timestamps`() {
        val facts = automationFacts(job("report").copy(nextRun = "2026-03-05T08:00:00", lastRun = "2026-03-04T08:00:00"), noon).toMap()
        assertEquals("Tomorrow at 08:00", facts[KargaAutomationCopy.NEXT_RUN])
        assertEquals("Today at 08:00", facts[KargaAutomationCopy.LAST_RUN])
        val held = automationFacts(job("report", paused = true).copy(nextRun = "2026-03-05T08:00:00"), noon).toMap()
        assertEquals(KargaAutomationCopy.NOT_PLANNED, held[KargaAutomationCopy.NEXT_RUN])
        assertEquals(KargaAutomationCopy.NEVER_RAN, held[KargaAutomationCopy.LAST_RUN])
    }

    @Test
    fun `trouble names the run that failed, else the report that did not arrive`() {
        val job = job("report")
        assertEquals(null, automationTrouble(job.copy(lastStatus = "ok")))
        assertEquals("The last run failed: no key", automationTrouble(job.copy(lastStatus = "error", lastError = "no key", deliveryError = "x")))
        assertEquals("It ran, but the report didn\u2019t arrive: chat not found", automationTrouble(job.copy(lastStatus = "ok", deliveryError = "chat not found")))
    }
}
