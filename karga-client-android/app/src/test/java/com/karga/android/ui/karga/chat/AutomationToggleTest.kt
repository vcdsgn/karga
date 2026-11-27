package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.karga.chat.KargaAutomationState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pause / resume is keyed by Hermes's job id, never by name. Found on the device: two jobs named "Disk check",
 * the toggle did nothing, because the app sent the name and Hermes refuses an ambiguous one ("Use the job ID
 * instead") — and the refusal was silent.
 */
class AutomationToggleTest {
    private fun job(id: String, schedule: String, paused: Boolean = false) = AutomationJob(
        id = id, name = "Disk check", schedule = schedule, prompt = "p", enabled = true, paused = paused,
        nextRun = null, lastRun = null, lastStatus = null, deliver = null,
    )

    @Test
    fun `two jobs with one name keep two ids in the list`() {
        val rows = automationSections(listOf(job("105bb98881b0", "every friday 17:00"), job("b8c32f09479a", "every friday 10:00")))
            .flatMap { it.items }
        assertEquals(listOf("105bb98881b0", "b8c32f09479a"), rows.map { it.id })
        assertEquals(listOf("Disk check", "Disk check"), rows.map { it.name }) // the name alone could never tell them apart
    }

    @Test
    fun `a paused job lands in the Paused section with its id`() {
        val sections = automationSections(listOf(job("a1", "daily", paused = true), job("b2", "hourly")))
        assertEquals(listOf("Active", "Paused"), sections.map { it.label })
        assertEquals("b2", sections.first { it.label == "Active" }.items.single().id)
        assertEquals("a1", sections.first { it.label == "Paused" }.items.single().id)
        assertEquals(KargaAutomationState.Paused, sections.first { it.label == "Paused" }.items.single().state)
    }
}
