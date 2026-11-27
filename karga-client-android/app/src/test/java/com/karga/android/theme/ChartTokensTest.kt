package com.karga.android.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

/** Todo #98: the chart series tokens match Figma `Color` / Dark (chart/ocean, teal, clay, plum). The app is dark-only. */
class ChartTokensTest {

    @Test
    fun `chart series tokens match the Figma dark values`() {
        assertEquals(Color(0xFF438AFF), KargaTokenColors.chartOcean)
        assertEquals(Color(0xFF00BC9F), KargaTokenColors.chartTeal)
        assertEquals(Color(0xFFFF8251), KargaTokenColors.chartClay)
        assertEquals(Color(0xFFB385ED), KargaTokenColors.chartPlum)
    }
}
