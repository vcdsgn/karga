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
        assertEquals(listOf("Active", "Paused"), sections.map { it.label })
        assertEquals(listOf("backup"), sections[0].items.map { it.name })
        assertEquals(listOf("mail", "disk"), sections[1].items.map { it.name })
        assertEquals(KargaAutomationState.Paused, sections[1].items[1].state)
    }

    @Test
    fun `no jobs give no sections`() {
        assertEquals(emptyList<KargaAutomationSection>(), automationSections(emptyList()))
    }
}
