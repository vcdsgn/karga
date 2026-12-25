package com.karga.android.ui.chat

import com.karga.android.ui.chat.PaintTiming.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-30: what starts a measure, what ends it and what cancels it, before any frame is involved. The screen is the test:
 * [PaintTiming.frame] is called as the screen calls it after the frame that holds the content, with the number it was
 * given ([PaintTiming.wanted]).
 */
class PaintTimingTest {
    private var clock = 0L
    private val lines = mutableListOf<String>()
    private var paints = 0
    private val timing = PaintTiming(now = { clock }, processStart = 1_000L, line = lines::add, painted = { paints++ })

    /** The screen the test composes, and its number for when it leaves. */
    private var screen = 0L

    /** The screen's frame after the one that holds what the timing last asked for. */
    private fun draw(turns: Int, loading: Boolean = false, seen: Long = timing.wanted.value) = timing.frame(seen, turns, loading)

    /**
     * A cold start, in its order: the foreground comes with the activity, the splash first; then the chat screen's first
     * frame, the composer's, while the restore is asked.
     */
    private fun launched() {
        timing.returned()
        screen = timing.screenHere()
        timing.started(Kind.RESTORE)
        clock = 1_800L
        draw(0)
    }

    /** The restore answered with [turns], and the frame with them is drawn. */
    private fun restored(turns: Int) {
        clock = 2_400L
        timing.answered(turns)
        clock = 2_500L
        draw(turns)
    }

    /** A chat on screen, the app in the background and back: the start of every return. */
    private fun backAt(start: Long, turns: Int = 50) {
        launched()
        restored(turns)
        timing.backgrounded()
        clock = start
        timing.returned()
    }

    private val composer = "composer 800"
    private val launch50 = "launch 1500 turns=50"

    @Test
    fun `a cold start logs the composer's frame and the restored chat's, each from the process's start`() {
        launched()
        assertEquals("the first frame of the chat screen", listOf(composer), lines)
        assertFalse("the greeting before the restore began is not the chat", timing.onScreen())
        assertEquals("nothing was painted before the chat was", 0, paints)

        restored(50)
        assertEquals(listOf(composer, launch50), lines)
        assertTrue(timing.onScreen())
        assertEquals("the frame with the chat is one the connect's line is told of", 1, paints)
    }

    @Test
    fun `a launch into an empty chat counts when its greeting is drawn`() {
        launched()
        restored(0)
        assertEquals("the greeting stands for the transcript, with no turns", listOf(composer, "launch 1500 turns=0"), lines)
        assertTrue(timing.onScreen())
    }

    @Test
    fun `composer and launch are written once per process`() {
        launched()
        restored(3)
        draw(3)
        // Retry on the line of a restore that did not open opens the chat again: that is an open from the tap, not a launch
        clock = 9_000L
        timing.started(Kind.RESTORE)
        clock = 9_400L
        timing.answered(3)
        draw(3)
        assertEquals(listOf(composer, "launch 1500 turns=3", "open 400 turns=3"), lines)
    }

    @Test
    fun `an open is measured from the tap to the frame with its transcript`() {
        launched()
        restored(50)
        clock = 10_000L
        timing.started(Kind.OPEN)
        clock = 10_200L
        draw(0, loading = true)
        assertEquals("the chat's placeholders are no chat", listOf(composer, launch50), lines)
        assertFalse(timing.onScreen())
        clock = 10_312L
        timing.answered(12)
        clock = 10_320L
        draw(12)
        assertEquals(listOf(composer, launch50, "open 320 turns=12"), lines)
    }

    @Test
    fun `an open that opens an empty chat says so`() {
        launched()
        restored(50)
        clock = 10_000L
        timing.started(Kind.OPEN)
        clock = 10_060L
        timing.answered(0)
        draw(0)
        assertEquals(listOf(composer, launch50, "open 60 turns=0"), lines)
    }

    @Test
    fun `an open outrun by another open logs nothing, and the second is measured from its own tap`() {
        launched()
        restored(50)
        clock = 10_000L
        timing.started(Kind.OPEN)
        clock = 10_100L
        timing.started(Kind.OPEN)
        clock = 10_400L
        timing.answered(5)
        draw(5)
        assertEquals(listOf(composer, launch50, "open 300 turns=5"), lines)
    }

    @Test
    fun `an open that fails logs nothing, and the chat before is on screen again`() {
        launched()
        restored(2)
        paints = 0
        clock = 10_000L
        timing.started(Kind.OPEN)
        draw(2, loading = true)
        assertFalse(timing.onScreen())
        timing.answered(null)
        draw(2)
        assertEquals(listOf(composer, "launch 1500 turns=2"), lines)
        assertTrue("the chat that could not be opened left the one before on screen", timing.onScreen())
        assertEquals("which the connect's line hears of", 1, paints)
        // and a frame after it does not bring the line back
        draw(2)
        assertEquals(2, lines.size)
    }

    @Test
    fun `a new chat outruns an open, and nothing is logged for it`() {
        launched()
        restored(50)
        timing.started(Kind.OPEN)
        timing.left()
        draw(0)
        draw(0)
        assertEquals(listOf(composer, launch50), lines)
        assertTrue("a new chat's greeting is a chat on screen", timing.onScreen())
    }

    @Test
    fun `a bot switch is measured like an open, a bot's new chat included`() {
        launched()
        restored(50)
        clock = 20_000L
        timing.started(Kind.BOT)
        clock = 20_250L
        timing.answered(3)
        draw(3)
        clock = 21_000L
        timing.started(Kind.BOT)
        timing.answered(0)
        draw(0)
        assertEquals(listOf(composer, launch50, "bot 250 turns=3", "bot 0 turns=0"), lines)
    }

    @Test
    fun `a bot switch that cannot be opened logs nothing`() {
        launched()
        restored(50)
        timing.started(Kind.BOT)
        timing.answered(null)
        draw(0)
        assertEquals(listOf(composer, launch50), lines)
    }

    @Test
    fun `a return is measured from the foreground to the frame after the port settled the chat`() {
        launched()
        restored(50)
        timing.backgrounded()
        assertFalse("nothing is on screen in the background", timing.onScreen())
        clock = 30_000L
        timing.returned()
        assertTrue("the chat is on screen again", timing.onScreen())
        assertEquals("and the connect's line is told so, beside the frame's own telling", 2, paints)
        clock = 30_095L
        timing.settled(ok = true)
        assertEquals("nothing before the frame", listOf(composer, launch50), lines)
        clock = 30_102L
        draw(50)
        assertEquals(listOf(composer, launch50, "return 102 turns=50"), lines)
    }

    @Test
    fun `a return is also logged when the connection was parked and comes back new`() {
        backAt(40_000L)
        // no socket: settleOnReturn asks nothing; the re-attach of the connection that comes back settles the chat
        clock = 42_500L
        timing.settled(ok = true)
        clock = 42_510L
        draw(50)
        assertEquals(listOf(composer, launch50, "return 2510 turns=50"), lines)
    }

    @Test
    fun `the first foreground of a process is the launch, not a return`() {
        clock = 1_000L
        timing.returned()
        screen = timing.screenHere()
        timing.started(Kind.RESTORE)
        timing.answered(4)
        draw(4)
        timing.settled(ok = true)
        draw(4)
        assertEquals(listOf("composer 0", "launch 0 turns=4"), lines)
    }

    @Test
    fun `a return whose chat could not be settled logs nothing`() {
        backAt(50_000L)
        timing.settled(ok = false)
        clock = 50_500L
        draw(50)
        timing.settled(ok = true)
        draw(50)
        assertEquals(listOf(composer, launch50), lines)
    }

    @Test
    fun `a return that is over before it settled logs nothing`() {
        backAt(60_000L)
        timing.settled(ok = true)
        timing.backgrounded()
        timing.returned()
        clock = 61_000L
        draw(50)
        assertEquals(listOf(composer, launch50), lines)
    }

    @Test
    fun `a return while the chat screen is not composed logs nothing`() {
        launched()
        timing.screenGone(screen)
        timing.backgrounded()
        timing.returned()
        timing.settled(ok = true)
        timing.screenHere()
        draw(0)
        assertEquals(listOf(composer), lines)
    }

    @Test
    fun `foregrounds are counted while no chat screen is composed, so the first return after a launch is a return`() {
        // the app left from the pairing screen and came back before the chat screen was ever composed
        timing.returned()
        timing.backgrounded()
        timing.returned()
        screen = timing.screenHere()
        timing.started(Kind.RESTORE)
        timing.answered(50)
        clock = 2_500L
        draw(50)
        timing.backgrounded()
        clock = 3_000L
        timing.returned()
        clock = 3_040L
        timing.settled(ok = true)
        draw(50)
        assertEquals(listOf("composer 1500", "launch 1500 turns=50", "return 40 turns=50"), lines)
    }

    @Test
    fun `a restore that answers while the app is away logs no launch`() {
        launched()
        timing.backgrounded()
        timing.answered(50)
        timing.returned()
        clock = 2_500L
        draw(50)
        assertEquals(listOf(composer), lines)
    }

    @Test
    fun `nothing under way spans a stay in the background`() {
        launched()
        restored(50)
        timing.backgrounded()
        timing.returned()
        clock = 90_000L
        timing.started(Kind.OPEN)
        timing.backgrounded()
        // the answer came while away; the chat is on screen when the app returns
        timing.answered(5)
        timing.returned()
        clock = 90_500L
        draw(5)
        assertEquals(listOf(composer, launch50), lines)
        assertTrue("the answered chat is on screen, which a connect waiting for its paint hears of", timing.onScreen())
    }

    @Test
    fun `a recreated screen keeps what is under way, as the one before is disposed after the new one is up`() {
        launched()
        val before = screen
        clock = 10_000L
        timing.started(Kind.OPEN)
        // the new composition comes first, then the old one's disposal
        timing.screenHere()
        timing.screenGone(before)
        clock = 10_300L
        timing.answered(4)
        draw(4)
        assertEquals(listOf(composer, "open 300 turns=4"), lines)
        assertTrue(timing.onScreen())
    }

    @Test
    fun `an open and a return end on the same frame, each with its own start`() {
        backAt(70_000L)
        // a chat tapped at once: the port leaves the return to the open under way
        clock = 70_050L
        timing.started(Kind.OPEN)
        clock = 70_200L
        timing.answered(7)
        clock = 70_210L
        draw(7)
        assertEquals(listOf(composer, launch50, "open 160 turns=7", "return 210 turns=7"), lines)
    }

    @Test
    fun `a reconnect with the chat on screen is told of it at once, and again on each frame with a chat`() {
        launched()
        timing.answered(50)
        assertEquals("nothing is painted while the restore is under way", 0, paints)
        draw(50)
        assertEquals(1, paints)
        assertTrue("the runtime reads this when a connect comes online", timing.onScreen())
        // a frame while an open is under way paints nothing
        timing.started(Kind.OPEN)
        draw(50, loading = true)
        assertEquals(1, paints)
        assertFalse(timing.onScreen())
        // back from the background with the open still under way: still nothing
        timing.backgrounded()
        timing.returned()
        assertFalse(timing.onScreen())
        timing.answered(50)
        draw(50)
        assertEquals(2, paints)
    }

    @Test
    fun `the frame that answers an older number ends nothing newer`() {
        backAt(80_000L)
        timing.settled(ok = true)
        val seen = timing.wanted.value
        // the open's answer came after the frame the screen was about to answer for the return
        timing.started(Kind.OPEN)
        timing.answered(4)
        draw(50, seen = seen)
        assertEquals("only the return ends on that frame", listOf(composer, launch50, "return 0 turns=50"), lines)
        draw(4)
        assertEquals(listOf(composer, launch50, "return 0 turns=50", "open 0 turns=4"), lines)
    }

    @Test
    fun `a return the port settled while an open is under way ends on the frame the open answers`() {
        // the return's own ask was answered (nothing runs) only after a chat was tapped
        launched()
        timing.backgrounded()
        timing.returned()
        timing.started(Kind.OPEN)
        timing.settled(ok = true)
        assertEquals("nothing before the frame", listOf(composer), lines)
        timing.answered(9)
        draw(9)
        assertEquals(listOf(composer, "return 0 turns=9", "open 0 turns=9"), lines)
    }
}
