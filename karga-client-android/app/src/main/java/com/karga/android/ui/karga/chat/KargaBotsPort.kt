package com.karga.android.ui.karga.chat

import com.karga.android.net.Bot
import com.karga.android.net.BotEvent
import com.karga.android.net.BotMark
import com.karga.android.net.BotMarks
import com.karga.android.net.BotOrder
import com.karga.android.net.BotRoster
import com.karga.android.net.BotsController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the chat screens ask of the bots (Flows 37–43): the paired server's, the demo's (K58), or none. */
interface KargaBotsPort {
    /** Null until the app knows which bot it is on. */
    val ui: StateFlow<KargaBotsUi?>

    /** The bot on screen left the server (F41.02). */
    val left: Flow<BotEvent.Left> get() = emptyFlow()

    /**
     * Makes [name] the bot on screen, remembering [leavingChat] as where the bot it leaves was (A5). Returns the chat
     * the switch opens: the request that has waited longest in that bot, else the chat last open there; null is a
     * new chat.
     */
    fun switchTo(name: String, leavingChat: String?): String?

    fun setPinned(name: String, pinned: Boolean)
    fun setHidden(name: String, hidden: Boolean)
    fun setMuted(name: String, muted: Boolean)

    /** Asks the server for its bots again (the drawer opened, Try again). */
    fun refresh()

    /** K58: the demo looks, and every change opens the call-to-action sheet. */
    val demo: Boolean get() = false

    /** No bots to show: the screens stay as they were before bots. */
    object None : KargaBotsPort {
        override val ui: StateFlow<KargaBotsUi?> = MutableStateFlow(null)
        override fun switchTo(name: String, leavingChat: String?): String? = null
        override fun setPinned(name: String, pinned: Boolean) = Unit
        override fun setHidden(name: String, hidden: Boolean) = Unit
        override fun setMuted(name: String, muted: Boolean) = Unit
        override fun refresh() = Unit
    }
}

/** Builds the screens' view of the bots from the controller's roster and choices and the marks (A1–A6). */
internal object KargaBotsView {
    fun of(
        server: String,
        roster: BotRoster,
        choices: com.karga.android.net.BotChoices,
        marks: BotMarks.Snapshot,
        onScreen: Set<String>,
        storedOf: (String) -> String = { it },
        rosterKnown: Boolean = true,
    ): KargaBotsUi {
        val active = BotOrder.active(roster, choices)
        fun row(bot: Bot): KargaBotRow {
            val hidden = bot.name in choices.hidden && bot.name != roster.defaultName
            return KargaBotRow(
                name = bot.name,
                isDefault = bot.name == roster.defaultName,
                pinned = bot.name in choices.pinned,
                hidden = hidden,
                muted = bot.name in choices.muted,
                running = bot.served,
                // A6: a hidden bot shows no mark
                mark = if (hidden) null else marks.markOf(bot.name, onScreen),
            )
        }
        val all = BotOrder.ordered(roster, choices).map(::row)
        val rail = BotOrder.onRail(roster, choices, active).map { bot -> all.first { it.name == bot.name } }
        val chatMarks = HashMap<String, BotMark>()
        fun mark(session: String, bot: String, mark: BotMark) {
            if (bot != active || session in onScreen) return
            val stored = storedOf(session)
            if (stored in onScreen) return
            val before = chatMarks[stored]
            if (before == null || before.ordinal > mark.ordinal) chatMarks[stored] = mark
        }
        marks.asks.forEach { (bot, session, _) -> mark(session, bot, BotMark.NeedsYou) }
        marks.unread.forEach { (session, bot) -> mark(session, bot, BotMark.Unread) }
        marks.working.forEach { (session, bot) -> mark(session, bot, BotMark.Working) }
        return KargaBotsUi(
            server = server,
            active = active,
            rail = rail,
            all = all,
            otherNeedsYou = all.any { it.name != active && it.mark == BotMark.NeedsYou },
            chatMarks = chatMarks,
            rosterKnown = rosterKnown,
        )
    }
}

/** The paired server's bots, over the runtime's [BotsController] and [BotMarks]. */
internal class LiveBotsPort(
    scope: CoroutineScope,
    private val controller: BotsController,
    private val marks: BotMarks,
    /** The server's name as the app shows it. */
    server: StateFlow<String>,
    /** The profile stored at pairing: the one bot of a server that names none (before K68). */
    private val fallbackProfile: () -> String,
    /** The ids of the chat on screen (A4). */
    private val onScreen: () -> Set<String>,
    /** Changes when the chat on screen does. */
    openChat: StateFlow<String?>,
) : KargaBotsPort {

    private fun rosterOr(roster: BotRoster?): BotRoster =
        roster ?: fallbackProfile().let { BotRoster(it, listOf(Bot(it, true))) }

    override val ui: StateFlow<KargaBotsUi?> =
        combine(server, controller.roster, controller.choices, marks.state, openChat) { name, roster, choices, snapshot, _ ->
            KargaBotsView.of(name, rosterOr(roster), choices, snapshot, onScreen(), controller.routing::storedOf, rosterKnown = roster != null)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    override val left: Flow<BotEvent.Left> = controller.events.filterIsInstance()

    private val refreshScope = scope

    override fun switchTo(name: String, leavingChat: String?): String? {
        val roster = rosterOr(controller.roster.value)
        val current = BotOrder.active(roster, controller.choices.value)
        if (controller.roster.value != null) controller.rememberChat(current, leavingChat)
        controller.switchTo(name)
        marks.opened(name)
        val waiting = marks.state.value.oldestAsk(name, onScreen())?.let(controller.routing::storedOf)
        return waiting ?: controller.choices.value.lastChat[name]
    }

    override fun setPinned(name: String, pinned: Boolean) = controller.setPinned(name, pinned)
    override fun setHidden(name: String, hidden: Boolean) = controller.setHidden(name, hidden)
    override fun setMuted(name: String, muted: Boolean) = controller.setMuted(name, muted)

    override fun refresh() {
        refreshScope.launch { controller.refresh() }
    }
}
