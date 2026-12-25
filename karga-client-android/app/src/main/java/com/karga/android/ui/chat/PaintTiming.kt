package com.karga.android.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * BL-30: how long the chat took to come on screen: one content-free line per event under the tag `VxPaint`
 * (`adb logcat -s VxPaint:I`; `scripts/bench-karga-device.py` reads them). Nothing but the event, the count of turns
 * and a number from a monotonic clock is written: no id, title or text.
 *
 * The lines:
 * - `composer <ms>`: once per process, from the process's start to the first frame with the chat screen's composer;
 * - `launch <ms> turns=<n>`: once per process, from the process's start to the first frame with the restored chat's
 *   transcript, or its greeting when it has no message (`turns=0`);
 * - `open <ms> turns=<n>`: from the tap on a chat ([TypedChatController.openChat]) to the first frame with its
 *   transcript;
 * - `bot <ms> turns=<n>`: the same for a switch of bots ([TypedChatController.switchBot]);
 * - `return <ms> turns=<n>`: from the app coming back to the foreground, the process having lived on, to the first
 *   frame after the chat on screen is settled from the server, as the chat port does that on a return (karga #29) or
 *   when a connection that was parked comes back new.
 *
 * A measure ends on a frame that was drawn, not composed. When what it waits for is on screen it is given a number
 * ([wanted] moves) and the screen answers after the frame that holds it ([frame]) with the number it saw; a frame that
 * answers an older number ends nothing newer, so no measure ends on a frame drawn before its content was. Nothing asks
 * for a frame while nothing waits.
 *
 * The same frames serve the `VxConnect` line (X1-D): [painted] runs whenever a chat, its transcript or its greeting, is
 * drawn or is on screen as the app returns, and [onScreen] says whether one is now, so that a connect which has a chat
 * on screen is not logged `unpainted=true`.
 *
 * No Android type: the clock, the process's start on it and the two sinks are passed in. Any thread may call: the
 * controller, the port and the screen call on the main thread, the connect's status watcher on its own.
 */
class PaintTiming(
    private val now: () -> Long,
    private val processStart: Long,
    private val line: (String) -> Unit,
    private val painted: () -> Unit = {},
) {
    /** A stored chat coming up, as the screen measures it; [word] is what its line says. */
    enum class Kind(val word: String) { RESTORE("launch"), OPEN("open"), BOT("bot"), RETURN("return") }

    /** The chat under way, from its tap (or the process's start for a launch): it ends when the controller answers. */
    private class UnderWay(val kind: Kind, val start: Long)

    /** A measure whose content is on screen and that waits for its frame; [seen] is the number it was given. */
    private class Waiting(val kind: Kind, val start: Long, val seen: Long)

    private val lock = Any()
    private val number = MutableStateFlow(0L)

    /** The composer's line is written. */
    private var composer = false

    /** The launch's restore has not come up yet: the next [Kind.RESTORE] is it, from the process's start. */
    private var launch = true

    private var underWay: UnderWay? = null

    /** A return under way, from the foreground; it ends when the port settles the chat, or on the open's answer. */
    private var returning: Long? = null

    private val waiting = ArrayList<Waiting>()

    /** A chat, its transcript or its greeting, is drawn on the screen that is composed, and nothing is under way. */
    private var drawn = false
    private var foreground = false
    private var screen = false

    /** Counts the compositions of the chat screen: a later one is up before the one before is disposed (a recreate). */
    private var screens = 0L

    /** The foreground gains so far: the first is the launch. */
    private var returns = 0

    /** Moves whenever a measure's content is on screen, and whenever the screen should say again what is on it. */
    val wanted: StateFlow<Long> get() = number.asStateFlow()

    /** The chat screen is composed; what it gives is the screen's number, for [screenGone] when it leaves. */
    fun screenHere(): Long = synchronized(lock) {
        screen = true
        ++screens
    }

    /**
     * The chat screen that [screenHere] numbered [here] left the composition: nothing is on screen and nothing waits
     * for a frame. A screen composed since (a recreate) keeps what is under way.
     */
    fun screenGone(here: Long) = synchronized(lock) {
        if (here != screens) return
        screen = false
        drawn = false
        waiting.clear()
        underWay = null
        returning = null
    }

    /**
     * A stored chat is on its way: the launch's restore, a chat tapped in the drawer, a bot's chat. It outruns
     * whatever was under way, the launch's restore included, and from here the screen shows placeholders, not a chat.
     */
    fun started(kind: Kind) = synchronized(lock) {
        // a restore Retry asks for after its line is an open from that tap, not a second launch
        val isLaunch = kind == Kind.RESTORE && launch
        if (!isLaunch) launch = false
        underWay = UnderWay(if (kind == Kind.RESTORE && !isLaunch) Kind.OPEN else kind, if (isLaunch) processStart else now())
        drawn = false
    }

    /**
     * The chat under way answered: [turns] on screen, or null when it could not be opened, which logs nothing for it,
     * nor for a return that was left to it. An answer ends a return under way on the same frame: the port leaves the
     * chat's settling to an open under way. A chat that was not measured (its measure ended in the background) still
     * ends a return, and still has the next frame say what is on screen.
     */
    fun answered(turns: Int?) = synchronized(lock) {
        val under = underWay
        underWay = null
        if (under?.kind == Kind.RESTORE) launch = false
        val back = returning
        returning = null
        if (turns == null) {
            // the chat before is on screen again: the next frame says so
            move()
            return
        }
        val seen = move()
        if (under != null) waiting += Waiting(under.kind, under.start, seen)
        if (back != null) waiting += Waiting(Kind.RETURN, back, seen)
    }

    /** A new chat took over: nothing is logged for the chat that was on its way. The next frame shows the new one. */
    fun left() = synchronized(lock) {
        underWay = null
        launch = false
        drawn = false
        move()
    }

    /**
     * The app is back in the foreground. The first time is the launch, before the chat screen is composed or not (the
     * splash comes first); each later one starts a return, when the chat screen is composed. A chat that was drawn is on
     * screen again, which a connect waiting for its paint hears here.
     */
    fun returned() = synchronized(lock) {
        foreground = true
        if (drawn) painted()
        val launch = ++returns == 1
        if (!screen || launch) return
        returning = now()
    }

    /**
     * The app went to the background: nothing is on screen, and nothing under way is logged — its frame would hold
     * the whole stay as speed. The chat drawn is still the one on screen when the app returns, and a launch whose restore
     * has not begun is still the launch.
     */
    fun backgrounded() = synchronized(lock) {
        foreground = false
        returning = null
        waiting.clear()
        if (underWay?.kind == Kind.RESTORE) launch = false
        underWay = null
    }

    /**
     * The port settled the chat on screen from the server, or said nothing needed settling; a return under way ends on
     * the next frame. [ok] false: it could not, and that return is not logged.
     */
    fun settled(ok: Boolean) = synchronized(lock) {
        val start = returning ?: return
        returning = null
        if (ok) waiting += Waiting(Kind.RETURN, start, move())
    }

    /** Whether a chat, its transcript or its greeting, is on screen now: the `VxConnect` line's `paint`. */
    fun onScreen(): Boolean = synchronized(lock) { drawn && foreground }

    /**
     * The screen's frame, after the one that holds what the timing asked for under [seen]; [turns] and [loading] are
     * what that frame showed. The first frame of the chat screen is the composer's.
     */
    fun frame(seen: Long, turns: Int, loading: Boolean) = synchronized(lock) {
        val at = now()
        if (!composer) {
            composer = true
            line("composer ${at - processStart}")
        }
        var i = 0
        while (i < waiting.size) {
            val measure = waiting[i]
            if (measure.seen <= seen) {
                line("${measure.kind.word} ${at - measure.start} turns=$turns")
                waiting.removeAt(i)
            } else {
                i++
            }
        }
        // a chat whose placeholders are drawn is not painted, nor the greeting before a restore has begun
        drawn = !loading && underWay == null
        if (drawn) painted()
    }

    /** What the controller tells of a stored chat coming up ([TypedChatController.opensTold]). */
    internal fun told(opening: ChatOpening) {
        when (opening) {
            is ChatOpening.Started -> started(opening.kind)
            is ChatOpening.Answered -> answered(opening.turns)
            ChatOpening.Left -> left()
        }
    }

    /** Moves [wanted] and gives the number it moved to: the one the frame that ends this measure answers. */
    private fun move(): Long {
        number.value = number.value + 1
        return number.value
    }

    companion object {
        /** The tag the lines go under: `adb logcat -s VxPaint:I`. */
        const val TAG = "VxPaint"
    }
}

/** What [TypedChatController.opensTold] is told as a stored chat comes up (BL-30); [PaintTiming.told] takes it. */
internal sealed interface ChatOpening {
    /** A chat is on its way: a launch's restore, a chat tapped in the drawer, a bot's chat. */
    data class Started(val kind: PaintTiming.Kind) : ChatOpening

    /** It answered: [turns] are its rows, or it could not be opened (null); a chat without a record has none (0). */
    data class Answered(val turns: Int?) : ChatOpening

    /** A new chat took over: nothing is logged for the chat that was on its way. */
    data object Left : ChatOpening
}
