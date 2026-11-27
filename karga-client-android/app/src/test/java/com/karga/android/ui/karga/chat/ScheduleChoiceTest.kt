package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ScheduleVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K35: the structured picker GENERATES a schedule string; Hermes's own `parse_schedule` judges it.
 * These strings are the ones the live Hermes checkout parsed successfully (every kind), so a change
 * here that drifts from what Hermes accepts will surface in the review rather than silently.
 */
class ScheduleChoiceTest {

    @Test
    fun `repeat generates the every-N form Hermes reads as an interval`() {
        assertEquals("every 30 minutes", ScheduleChoice(kind = ScheduleKind.REPEAT).toScheduleString())
        assertEquals("every 2 hours", ScheduleChoice(kind = ScheduleKind.REPEAT, countText = "2", unit = "hours").toScheduleString())
    }

    @Test
    fun `weekly generates every-DAY-HH-MM which Hermes reads as cron`() {
        val s = ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "monday", hourText = "9", minuteText = "0").toScheduleString()
        assertEquals("every monday 9:00", s) // live Hermes -> cron "0 9 * * 1"
        val padded = ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "sunday", hourText = "18", minuteText = "5").toScheduleString()
        assertEquals("every sunday 18:05", padded)
    }

    @Test
    fun `once generates an ISO local timestamp which Hermes reads as once`() {
        val s = ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "2026-12-01", onceTime = "09:00").toScheduleString()
        assertEquals("2026-12-01T09:00", s) // live Hermes -> kind "once"
    }

    @Test
    fun `completeness is per kind and never trusts an unfinished once`() {
        assertTrue(ScheduleChoice(kind = ScheduleKind.REPEAT, countText = "1").isComplete())
        assertFalse(ScheduleChoice(kind = ScheduleKind.REPEAT, countText = "0").isComplete())
        assertTrue(ScheduleChoice(kind = ScheduleKind.WEEKLY).isComplete())
        assertFalse(ScheduleChoice(kind = ScheduleKind.ONCE).isComplete())
        assertFalse(ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "2026-12-01", onceTime = "").isComplete())
        assertFalse(ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "tomorrow", onceTime = "09:00").isComplete())
        assertTrue(ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "2026-12-01", onceTime = "9:05").isComplete())
    }

    /**
     * Device-found bug (S9): the numeric fields used to drop any edit that wasn't a whole number, so
     * BACKSPACE on "9" was rejected, state stayed 9, and typing "17" made "917" -> coerced 23. The review
     * caught it as "0 23 * * 5". The fields now hold raw text; clearing is a valid state and only
     * completeness is judged.
     */
    @Test
    fun `numeric fields can be cleared and retyped - a cleared field is incomplete never wrong`() {
        val cleared = ScheduleChoice(kind = ScheduleKind.WEEKLY).copy(hourText = "")
        assertFalse(cleared.isComplete())                              // Review stays disabled, nothing is guessed
        val retyped = cleared.copy(hourText = "17")
        assertTrue(retyped.isComplete())
        assertEquals("every monday 17:00", retyped.toScheduleString())  // exactly what the user typed
        // out-of-range text is simply incomplete, not silently clamped to a different time
        assertFalse(retyped.copy(hourText = "25").isComplete())
        assertEquals("every monday 25:00", retyped.copy(hourText = "25").toScheduleString()) // the string never lies about the input
    }

    /** The review's one rule: Save only on Hermes's `Parsed`. Never on a guess, never while saving. */
    @Test
    fun `save is enabled only on a parsed verdict with a name and prompt`() {
        val parsed = ScheduleVerdict.Parsed("interval", "Every 30 minutes")
        assertTrue(canSaveAutomation(parsed, "Digest", "Summarize", saving = false))
        assertFalse(canSaveAutomation(null, "Digest", "Summarize", saving = false))                       // still asking Hermes
        assertFalse(canSaveAutomation(ScheduleVerdict.Unparsable("nope"), "Digest", "Summarize", saving = false))
        assertFalse(canSaveAutomation(ScheduleVerdict.Unavailable, "Digest", "Summarize", saving = false))
        assertFalse(canSaveAutomation(parsed, "  ", "Summarize", saving = false))                        // blank name
        assertFalse(canSaveAutomation(parsed, "Digest", "", saving = false))                             // blank prompt
        assertFalse(canSaveAutomation(parsed, "Digest", "Summarize", saving = true))                     // one Save at a time
    }

    @Test
    fun `the review card shows Hermes's words only, and never echoes a problem the banner already states`() {
        // a real reading: Hermes's summary, or its kind if the summary is missing — still Hermes's words
        assertEquals("Every 30 minutes", reviewScheduleLine(ScheduleVerdict.Parsed("interval", "Every 30 minutes")))
        assertEquals("Interval", reviewScheduleLine(ScheduleVerdict.Parsed("interval", "")))
        // no reading: the card has NO title (F22.10's banner carries the problem once; F22.09 has no
        // card at all while Hermes is still being asked). Never a local guess, never a duplicate.
        assertNull(reviewScheduleLine(ScheduleVerdict.Unparsable("Invalid cron expression")))
        assertNull(reviewScheduleLine(ScheduleVerdict.Unavailable))
        assertNull(reviewScheduleLine(null))
    }
}
