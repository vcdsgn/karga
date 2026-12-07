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

    private fun deliversTo(deliver: String?) =
        automationFacts(job("job").copy(deliver = deliver)).single { it.first == KargaAutomationCopy.DELIVERS_TO }.second

    /** F22.02's one state: a job that reports into the server's Bot Chat, which is this app's cron channel. */
    @Test
    fun `a job that reports into the server's Bot Chat delivers to this app, as F22 02 shows`() {
        assertEquals("This app", deliversTo("bot-chat"))
        assertEquals("This app", deliversTo(" Bot-Chat "))
        assertEquals("This app", deliversTo("bot-chat, bot-chat"))
    }

    /** The listing names no origin platform, so no other target is paraphrased: shown as Hermes stores it. */
    @Test
    fun `any other target is shown as Hermes stores it, and no target as a dash`() {
        assertEquals("origin", deliversTo("origin"))
        assertEquals("telegram", deliversTo("telegram"))
        assertEquals("local", deliversTo("local"))
        assertEquals("origin,bot-chat", deliversTo("origin,bot-chat"))
        assertEquals("bot-chat:work", deliversTo("bot-chat:work"))
        assertEquals("\u2014", deliversTo(null))
        assertEquals("\u2014", deliversTo(""))
        assertEquals("\u2014", deliversTo(" , "))
    }
}
