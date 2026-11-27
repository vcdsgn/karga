package com.karga.android.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pins the Karga values to the Figma library variables read on 2026-11-18 (file 9Ah4uCUulQZCO7b2hxwNXL). */
class KargaTokensTest {

    @Test
    fun `dark colour roles match the library variables`() {
        assertEquals(Color(0xFF121212), KargaTokenColors.canvas)           // bg/canvas
        assertEquals(Color(0xFFFFFFFF), KargaTokenColors.bgInverse)        // bg/inverse
        assertEquals(Color(0xFFFAFAFA), KargaTokenColors.textPrimary)      // text/primary
        assertEquals(Color(0xFF8F8F8F), KargaTokenColors.textSecondary)    // text/secondary
        assertEquals(Color(0xFF0A0A0A), KargaTokenColors.textInverse)      // text/inverse
        assertEquals(Color(0xFFFAFAFA), KargaTokenColors.iconPrimary)      // icon/primary
    }

    @Test
    fun `layout values match the approved frames`() {
        assertEquals(52.dp, KargaTokenSpace.buttonHeight)
        assertEquals(24.dp, KargaTokenSpace.s24)
        assertEquals(12.dp, KargaTokenSpace.s12)
        assertEquals(8.dp, KargaTokenSpace.s8)
        assertEquals(20.dp, KargaTokenSpace.iconSize)
        assertEquals(96.dp, KargaTokenSpace.heroIcon)
        assertEquals(50, KargaTokenSpace.RADIUS_FULL_PERCENT)
    }

    @Test
    fun `the five text styles carry the library sizes, weights and line heights`() {
        fun check(style: androidx.compose.ui.text.TextStyle, size: Float, line: Float, weight: FontWeight) {
            assertEquals(size.sp, style.fontSize)
            assertEquals(line.sp, style.lineHeight)
            assertEquals(weight, style.fontWeight)
        }
        check(KargaTokenType.label, 14f, 20f, FontWeight.Medium)
        check(KargaTokenType.display, 30f, 36f, FontWeight.SemiBold)
        check(KargaTokenType.callout, 15f, 22f, FontWeight.Normal)
        check(KargaTokenType.bodyStrong, 16f, 24f, FontWeight.Medium)
        check(KargaTokenType.caption, 13f, 18f, FontWeight.Normal)
        check(KargaTokenType.headline, 18f, 24f, FontWeight.SemiBold)
        check(KargaTokenType.title, 22f, 28f, FontWeight.SemiBold)
        check(KargaTokenType.body, 16f, 24f, FontWeight.Normal)
        check(KargaTokenType.captionStrong, 13f, 18f, FontWeight.Medium)
        check(KargaTokenType.micro, 11f, 14f, FontWeight.Medium)
    }

    @Test
    fun `surface, border and scene colours match the library`() {
        assertEquals(Color(0xFF191919), KargaTokenColors.bgSurface)
        assertEquals(Color(0xFF212121), KargaTokenColors.bgSurfaceRaised)
        assertEquals(Color(0xFF2A2A2A), KargaTokenColors.borderDefault)
        assertEquals(Color(0xFF212121), KargaTokenColors.borderSubtle)
        assertEquals(Color(0xFF141A33), KargaTokenColors.bgBrand)
        assertEquals(Color(0x99000000), KargaTokenColors.scrim)
    }
}
