package com.karga.android.ui.karga.theme

import com.karga.android.theme.KargaThemeMode
import com.karga.android.theme.KargaThemeMode.DARK
import com.karga.android.theme.KargaThemeMode.LIGHT
import com.karga.android.theme.KargaThemeMode.SYSTEM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** K40: the theme choice, modelled on Hermes Desktop's `ThemeMode`. */
class KargaThemeModeTest {
    @Test
    fun `the three choices mirror Hermes Desktop on the wire, in its order`() {
        assertEquals(listOf("system", "light", "dark"), KargaThemeMode.entries.map { it.wire })
        assertEquals(listOf("System", "Light", "Dark"), KargaThemeMode.entries.map { it.label })
    }

    @Test
    fun `System defers to the phone, Light and Dark do not`() {
        assertTrue(SYSTEM.resolve(systemLight = true))
        assertFalse(SYSTEM.resolve(systemLight = false))
        assertTrue(LIGHT.resolve(systemLight = false))
        assertFalse(DARK.resolve(systemLight = true))
    }

    @Test
    fun `anything unknown, including nothing stored yet, is System`() {
        assertEquals(SYSTEM, KargaThemeMode.fromWire(null))
        assertEquals(SYSTEM, KargaThemeMode.fromWire(""))
        assertEquals(SYSTEM, KargaThemeMode.fromWire("sepia"))
        assertEquals(SYSTEM, KargaThemeMode.fromWire("LIGHT")) // case matters: never a half-matched value
        assertEquals(LIGHT, KargaThemeMode.fromWire("light"))
        assertEquals(DARK, KargaThemeMode.fromWire("dark"))
    }
}
