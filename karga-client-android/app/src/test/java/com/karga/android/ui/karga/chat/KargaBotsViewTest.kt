package com.karga.android.ui.karga.chat

import com.karga.android.net.Bot
import com.karga.android.net.BotChoices
import com.karga.android.net.BotMark
import com.karga.android.net.BotMarks
import com.karga.android.net.BotRoster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the drawer, the top bar and Settings › Bots are given (F37–F42; A1–A6). */
class KargaBotsViewTest {
    private val roster = BotRoster("karga", listOf(Bot("karga", true), Bot("ops", true), Bot("dev", true), Bot("lab", false)))

    @Test
    fun `the rail, the marks and the menu badge`() {
        val marks = BotMarks()
        marks.asked("ops", "o1", "r1")
        marks.turnStarted("dev", "d1")
        marks.asked("lab", "l1", "r2")
        val ui = KargaBotsView.of("studio", roster, BotChoices(pinned = listOf("dev"), hidden = setOf("lab")), marks.state.value, emptySet())
        assertEquals("karga", ui.active)
        assertEquals(listOf("karga", "dev", "ops"), ui.rail.map { it.name })
        assertEquals(listOf("karga", "dev", "ops", "lab"), ui.all.map { it.name })
        assertEquals(BotMark.NeedsYou, ui.all.first { it.name == "ops" }.mark)
        assertEquals(BotMark.Working, ui.all.first { it.name == "dev" }.mark)
        assertNull(ui.all.first { it.name == "lab" }.mark) // A6: a hidden bot shows no mark
        assertFalse(ui.all.first { it.name == "lab" }.running)
        assertTrue(ui.otherNeedsYou)
        assertTrue(ui.several)
    }

    @Test
    fun `A4 the chat on screen is no mark, and the drawer's rows carry the active bot's`() {
        val marks = BotMarks()
        marks.asked("karga", "k1", "r1")
        marks.turnStarted("karga", "k2")
        val ui = KargaBotsView.of("studio", roster, BotChoices(), marks.state.value, setOf("k1"), storedOf = { "stored-$it" })
        assertEquals(BotMark.Working, ui.activeRow!!.mark)
        assertEquals(mapOf("stored-k2" to BotMark.Working), ui.chatMarks)
        assertFalse(ui.otherNeedsYou)
    }

    @Test
    fun `the lines of Settings › Bots`() {
        assertEquals("Default bot", KargaBotsCopy.rowLine(KargaBotRow("karga", isDefault = true), "studio"))
        assertEquals("Pinned", KargaBotsCopy.rowLine(KargaBotRow("dev", pinned = true), "studio"))
        assertEquals("the section says it is on the rail", "", KargaBotsCopy.rowLine(KargaBotRow("dev"), "studio"))
        assertEquals("Notifications off", KargaBotsCopy.rowLine(KargaBotRow("dev", muted = true), "studio"))
        assertEquals("Pinned · not running on studio · notifications off", KargaBotsCopy.rowLine(KargaBotRow("dev", pinned = true, running = false, muted = true), "studio"))
        assertEquals("Hidden · not running on studio", KargaBotsCopy.rowLine(KargaBotRow("lab", hidden = true, running = false), "studio"))
        assertEquals("lab is hidden. Find it in Settings › Bots.", KargaBotsCopy.hiddenToast("lab"))
        assertEquals("lab is no longer on studio. You’re back in karga.", KargaBotsCopy.leftToast("lab", "studio", "karga"))
    }
}
