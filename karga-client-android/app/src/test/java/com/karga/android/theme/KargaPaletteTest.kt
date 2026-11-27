package com.karga.android.theme

import androidx.compose.ui.graphics.Color
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Todo #45: the Light and Dark palettes. Values come from Figma's Color collection (resolved through Primitives).
 * The dark values were checked against the same collection; the light values are the resolved Light values.
 * Tokens that stay the same in both palettes are listed as fixed.
 */
class KargaPaletteTest {

    @After
    fun resetToDark() {
        KargaTokenColors.select(light = false)
    }

    @Test
    fun `dark is the default palette and matches the Figma dark values`() {
        assertEquals(Color(0xFF121212), KargaTokenColors.canvas)
        assertEquals(Color(0xFFFAFAFA), KargaTokenColors.textPrimary)
        assertEquals(Color(0xFF8F8F8F), KargaTokenColors.textSecondary)
        assertEquals(Color(0xFF6B6B6B), KargaTokenColors.textMuted)
        assertEquals(Color(0xFF2A2A2A), KargaTokenColors.borderDefault)
        assertEquals(Color(0xFFB4A7FF), KargaTokenColors.bgAccent)
        assertEquals(Color(0xB8212121), KargaTokenColors.bgGlass)
        assertEquals(Color(0x14000000), KargaTokenColors.shadowComposer)
        assertEquals(Color(0xFF438AFF), KargaTokenColors.chartOcean)
    }

    @Test
    fun `light palette uses the resolved Figma light values`() {
        KargaTokenColors.select(light = true)
        assertEquals(Color(0xFFFFFFFF), KargaTokenColors.canvas)
        assertEquals(Color(0xFF0A0A0A), KargaTokenColors.textPrimary)
        assertEquals(Color(0xFF6B6B6B), KargaTokenColors.textSecondary)
        assertEquals(Color(0xFF8F8F8F), KargaTokenColors.textMuted)
        assertEquals(Color(0xFFE3E3E3), KargaTokenColors.borderDefault)
        assertEquals(Color(0xFF6650DB), KargaTokenColors.bgAccent)
        assertEquals(Color(0xB8FFFFFF), KargaTokenColors.bgGlass)
        assertEquals(Color(0x21000000), KargaTokenColors.shadowComposer)
        assertEquals(Color(0x52000000), KargaTokenColors.scrim)
        assertEquals(Color(0xFF1259BE), KargaTokenColors.chartOcean)
        assertEquals(Color(0xFF218358), KargaTokenColors.statusOk)
    }

    @Test
    fun `fixed tokens stay the same in both palettes`() {
        val darkBrand = KargaTokenColors.bgBrand
        val darkGray0 = KargaTokenColors.gray0
        KargaTokenColors.select(light = true)
        assertEquals(darkBrand, KargaTokenColors.bgBrand)
        assertEquals(darkGray0, KargaTokenColors.gray0)
    }

    @Test
    fun `selecting light changes the colours and selecting dark restores them`() {
        val dark = KargaTokenColors.canvas
        KargaTokenColors.select(light = true)
        assertNotEquals(dark, KargaTokenColors.canvas)
        KargaTokenColors.select(light = false)
        assertEquals(dark, KargaTokenColors.canvas)
    }

    @Test
    fun `text and icon pairs keep contrast in both palettes`() {
        // inverse pairs swap: the primary pill is white on dark and dark on light, with its label opposite
        assertEquals(Color(0xFFFFFFFF), KargaTokenColors.bgInverse)
        assertEquals(Color(0xFF0A0A0A), KargaTokenColors.textInverse)
        KargaTokenColors.select(light = true)
        assertEquals(Color(0xFF0A0A0A), KargaTokenColors.bgInverse)
        assertEquals(Color(0xFFFFFFFF), KargaTokenColors.textInverse)
    }
}
