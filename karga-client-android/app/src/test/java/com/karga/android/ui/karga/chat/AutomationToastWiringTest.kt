package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * F22.12: the saved word is the automations list's toast. Found on the device: no toast after Save. It was raised
 * inside the review screen's own branch together with `createStep = null`, which un-rendered that branch in the
 * same update, so it was never drawn. These pins keep the word on the list, in the slot the list owns, wherever
 * the automations surface lives (KargaAutomationsHost.kt since the route was split).
 */
class AutomationToastWiringTest {
    private fun source(path: String): String {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(6) {
            val candidate = File(dir, path)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile ?: return@repeat
        }
        error("not found from ${System.getProperty("user.dir")}: $path")
    }

    @Test
    fun `the list shows the toast it is given`() {
        val list = source("karga-client-android/app/src/main/java/com/karga/android/ui/karga/chat/KargaAutomations.kt")
        assertTrue("the list has a toast slot over its button", list.contains("toast: String? = null,") && list.contains("KargaToast(message = toast"))
    }

    @Test
    fun `a saved automation raises the list's toast, not a status on the screen it is leaving`() {
        val route = source("karga-client-android/app/src/main/java/com/karga/android/ui/karga/chat/KargaAutomationsHost.kt")
        assertTrue("the list is given the automations surface's own toast", route.contains("toast = automationToast.takeIf { openJob == null },"))
        assertTrue("Save raises the saved word in the list's slot", route.contains("automationToast = KargaAutomationCopy.SAVED"))
        assertFalse(
            "a status raised together with `createStep = null` is never seen: the branch that draws it is the one closing",
            route.contains("createStatus = KargaCreateCopy.CREATED"),
        )
    }

    @Test
    fun `a refused pause or resume is said in the list too, which is on top of the chat's toast`() {
        val route = source("karga-client-android/app/src/main/java/com/karga/android/ui/karga/chat/KargaAutomationsHost.kt")
        assertTrue(route.contains("automationToast = if (pause) KargaAutomationCopy.PAUSE_FAILED else KargaAutomationCopy.RESUME_FAILED"))
    }

    @Test
    fun `the words exist once`() {
        val automations = source("karga-client-android/app/src/main/java/com/karga/android/ui/karga/chat/KargaAutomations.kt")
        assertEquals(1, Regex("const val SAVED\\b").findAll(automations).count())
        assertTrue(automations.contains("const val PAUSE_FAILED") && automations.contains("const val RESUME_FAILED"))
    }
}
