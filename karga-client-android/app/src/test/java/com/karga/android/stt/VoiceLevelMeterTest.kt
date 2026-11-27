package com.karga.android.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ST4-1 contract §2: the recording meter's window is a constant 32 entries, the
 * noise floor reads flat, and a loud-then-silent take lights bars then releases
 * them. Pure — the meter is a value, so every rule is checked as a fold.
 */
class VoiceLevelMeterTest {

    private val idle = VoiceLevelMeter.empty()

    private fun pushed(vararg levels: Float): VoiceLevelMeter =
        levels.fold(idle) { meter, level -> meter.push(level) }

    @Test
    fun windowIsAConstantSizeAndStartsFlat() {
        assertEquals(VoiceLevelMeter.WINDOW, idle.size)
        assertEquals(VoiceLevelMeter.WINDOW, idle.bars.size)
        assertTrue(idle.bars.all { it == 0f })
    }

    @Test
    fun silenceUnderTheNoiseFloorReadsExactlyFlatNeverALowBar() {
        var meter = idle
        repeat(VoiceLevelMeter.WINDOW * 2) { meter = meter.push(0.003f) }
        assertTrue("silence must draw nothing: ${meter.bars}", meter.bars.all { it == 0f })
    }

    @Test
    fun aLoudSyllableLightsBarsAndAFadeReleasesThem() {
        var meter = idle
        repeat(6) { meter = meter.push(0.30f) }
        assertTrue("a loud syllable must fill most of the meter", meter.current > 0.5f)

        repeat(VoiceLevelMeter.WINDOW) { meter = meter.push(0f) }
        // the release is ~76 ms: a full window of silence (640 ms) must be quiet
        assertTrue("the window must fall back to flat: ${meter.bars}", meter.current < 0.01f)
    }

    @Test
    fun theWindowStaysTheSameLengthThroughATakeAndNeverExceedsOne() {
        var meter = idle
        repeat(VoiceLevelMeter.WINDOW * 3) { i ->
            meter = meter.push(if (i % 5 == 0) 0.25f else 0f)
            assertEquals(VoiceLevelMeter.WINDOW, meter.bars.size)
            assertTrue(meter.bars.max()!! <= 1f)
        }
    }

    @Test
    fun newEntriesArriveAtTheRightEndAndOldOnesDropOffTheLeft() {
        val loud = idle.push(0.5f)
        assertTrue(loud.bars.last() > 0f)
        assertEquals(0f, loud.bars.first(), 0f)
        // oldest first: after a full window of loud, the left edge is loud too
        var meter = idle
        repeat(VoiceLevelMeter.WINDOW) { meter = meter.push(0.5f) }
        assertTrue(meter.bars.first() > 0f)
    }

    @Test
    fun thePushIsAValueSoTheWindowBeforeItIsUntouched() {
        val before = idle.push(0.4f)
        before.push(0f)
        assertTrue(before.bars.last() > 0f)
        assertTrue(idle.bars.all { it == 0f })
    }
}
