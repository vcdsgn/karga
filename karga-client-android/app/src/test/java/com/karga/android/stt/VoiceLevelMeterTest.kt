package com.karga.android.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ST4-1 contract §2: the recording meter's window is a constant 32 entries, the
 * noise floor reads flat, and a loud-then-silent take lights bars then releases
 * them. Pure — the meter is a value, so every rule is checked as a fold.
 *
 * K75: the floor follows the room and the scale follows the take (the second block).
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

    // ---- K75: the room and the take set the scale ---------------------------------------------

    /** Syllables at [speech] RMS over a [floor]-loud room: 300 ms on, 200 ms off, [seconds] long. */
    private fun syllables(meter: VoiceLevelMeter, floor: Float, speech: Float, seconds: Int): VoiceLevelMeter {
        var next = meter
        repeat(seconds * 50) { i -> next = next.push(if ((i % 25) < 15) speech else floor) }
        return next
    }

    /** A second of room, then [seconds] of syllables. */
    private fun take(floor: Float, speech: Float, seconds: Int): VoiceLevelMeter {
        val room = pushed(*FloatArray(50) { floor })
        return syllables(room, floor, speech, seconds)
    }

    @Test
    fun farFieldSpeechOverAQuietRoomFillsTheMeterInsteadOfBarelyMoving() {
        // 0.01 is speech from across the room; the old fixed x4 drew it at 4%. Before the capture
        // gain has ramped (K75), the bounded x64 draws it at 38% — and once it has, at 80%.
        val meter = take(floor = 0.002f, speech = 0.01f, seconds = 2)
        assertTrue("quiet speech must be clearly visible: ${meter.bars}", meter.bars.max()!! > 0.3f)
        assertEquals(0.002f, meter.noiseFloor, 0.0005f)
        val gained = take(floor = 0.016f, speech = 0.08f, seconds = 2)
        assertEquals("the same words after the gain: full", VoiceLevelMeter.TARGET, gained.bars.max()!!, 0.02f)
    }

    @Test
    fun theLoudestSyllableOfTheTakeIsAlwaysDrawnAtTheSameHeightLoudOrQuiet() {
        val quiet = take(floor = 0.002f, speech = 0.03f, seconds = 2)
        val loud = take(floor = 0.002f, speech = 0.3f, seconds = 2)
        assertEquals(VoiceLevelMeter.TARGET, quiet.bars.max()!!, 0.02f)
        assertEquals(VoiceLevelMeter.TARGET, loud.bars.max()!!, 0.02f)
        assertTrue("a loud take is never pinned at the top", loud.bars.all { it <= VoiceLevelMeter.TARGET })
    }

    @Test
    fun theFloorFollowsANoisierRoomAndSilenceReadsFlatAgain() {
        var meter = pushed(*FloatArray(50) { 0.002f })
        assertEquals(0.002f, meter.noiseFloor, 1e-6f)
        // the heating clicks on: 4x the old floor, above the gate, and it never lets up
        repeat(100) { meter = meter.push(0.008f) }
        assertTrue("two seconds on, the new room must be flat: ${meter.bars}", meter.bars.all { it < 0.001f })
        assertEquals("and remembered as the room", 0.008f, meter.noiseFloor, 0.001f)
        // it clicks off: the floor comes back down, and speech is heard at once either way
        repeat(100) { meter = meter.push(0.002f) }
        assertTrue(meter.bars.all { it < 0.001f })
        assertEquals(0.002f, meter.noiseFloor, 0.0005f)
        assertTrue(meter.push(0.012f).current > 0.3f)
    }

    @Test
    fun speechDoesNotDragTheFloorUpWithIt() {
        val meter = take(floor = 0.002f, speech = 0.2f, seconds = 4)
        assertEquals("four seconds of loud speech must not become the room", 0.002f, meter.noiseFloor, 0.0005f)
    }

    @Test
    fun aQuieterTalkerAfterALoudOneIsStillSeenAsTheTakeGoesOn() {
        var meter = take(floor = 0.002f, speech = 0.3f, seconds = 2)
        assertEquals(VoiceLevelMeter.TARGET, meter.bars.max()!!, 0.02f)
        meter = syllables(meter, floor = 0.002f, speech = 0.012f, seconds = 6)
        assertTrue("the scale must come down to the quieter voice: ${meter.bars}", meter.bars.max()!! > 0.4f)
    }

    @Test
    fun theFirstFrameSeedsTheFloorButNeverAboveTheOldFixedFloor() {
        // a take that opens on a hum: it is the room, and the meter is flat
        var meter = pushed(0.005f)
        assertEquals(0.005f, meter.noiseFloor, 0f)
        repeat(20) { meter = meter.push(0.005f) }
        assertTrue(meter.bars.all { it == 0f })
        // a take that opens mid-word is not mistaken for the room all the way up
        assertEquals(VoiceLevelMeter.NOISE_FLOOR, pushed(0.2f).noiseFloor, 0f)
        assertTrue(pushed(0.2f).current > 0f)
    }

    @Test
    fun theScaleIsBoundedSoNoiseJustOverTheGateIsALowBarNeverAFullOne() {
        // floor 0.002, gate 0.004: 0.0045 is 0.0005 of speech, at most x64 = a 3% bar
        val meter = pushed(0.002f, 0.002f, 0.0045f)
        assertEquals(64f, meter.gain, 1f)
        assertTrue("${meter.current}", meter.current in 0.02f..0.05f)
    }
}
