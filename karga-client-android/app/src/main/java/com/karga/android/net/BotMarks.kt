package com.karga.android.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A mark on a bot's picture or a chat row (F37.02, F38, F39): one at a time, Needs you over Unread over Working. */
enum class BotMark { NeedsYou, Unread, Working }

/**
 * Attention across bots (F38–F39; A4–A6). Fed with what reaches the socket: turns starting and ending, requests
 * asked and withdrawn, each with its session and bot. A bot's marks count only what waits outside the chat on
 * screen (A4): opening a bot clears its Unread, and Needs you clears when the request is answered or withdrawn.
 */
class BotMarks(private val now: () -> Long = System::currentTimeMillis) {
    private data class Ask(val bot: String, val session: String, val at: Long)

    private val working = HashMap<String, String>() // session -> bot
    private val unread = HashMap<String, String>() // session -> bot
    private val unreadBots = HashSet<String>() // bots with a reply the wake found (no session known)
    private val asks = LinkedHashMap<String, Ask>() // request id -> ask

    /** Snapshot for the screens; bumped on every change. */
    data class Snapshot(
        val working: Map<String, String> = emptyMap(),
        val unread: Map<String, String> = emptyMap(),
        val unreadBots: Set<String> = emptySet(),
        val asks: List<Triple<String, String, Long>> = emptyList(), // (bot, session, at), oldest first
    ) {
        /** The mark on [bot]'s picture, leaving out [onScreen]'s sessions (A4). */
        fun markOf(bot: String, onScreen: Set<String>): BotMark? = when {
            asks.any { it.first == bot && it.second !in onScreen } -> BotMark.NeedsYou
            bot in unreadBots || unread.any { (s, b) -> b == bot && s !in onScreen } -> BotMark.Unread
            working.any { (s, b) -> b == bot && s !in onScreen } -> BotMark.Working
            else -> null
        }

        /** The mark on one chat row of the drawer, by any of its ids (runtime or stored). */
        fun markOfChat(ids: Set<String>): BotMark? = when {
            asks.any { it.second in ids } -> BotMark.NeedsYou
            unread.keys.any { it in ids } -> BotMark.Unread
            working.keys.any { it in ids } -> BotMark.Working
            else -> null
        }

        /** The session of [bot] whose request has waited longest (A5), outside [onScreen]. */
        fun oldestAsk(bot: String, onScreen: Set<String>): String? =
            asks.firstOrNull { it.first == bot && it.second !in onScreen }?.second
    }

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    @Synchronized private fun publish() {
        _state.value = Snapshot(
            working.toMap(), unread.toMap(), unreadBots.toSet(),
            asks.values.sortedBy { it.at }.map { Triple(it.bot, it.session, it.at) },
        )
    }

    @Synchronized fun turnStarted(bot: String, session: String) {
        working[session] = bot
        publish()
    }

    /** A turn ended; a reply that ended outside the chat on screen is unread there. */
    @Synchronized fun turnEnded(bot: String, session: String, onScreen: Boolean) {
        working.remove(session)
        asks.entries.removeAll { it.value.session == session }
        if (!onScreen) unread[session] = bot
        publish()
    }

    @Synchronized fun asked(bot: String, session: String, requestId: String) {
        asks[requestId] = Ask(bot, session, now())
        publish()
    }

    @Synchronized fun answered(requestId: String) {
        if (asks.remove(requestId) != null) publish()
    }

    /** The wake found a reply in [bot] that the phone has not opened. */
    @Synchronized fun unreadIn(bot: String) {
        unreadBots += bot
        publish()
    }

    /** [bot] is opened: its Unread mark clears. */
    @Synchronized fun opened(bot: String) {
        unreadBots -= bot
        unread.entries.removeAll { it.value == bot }
        publish()
    }

    /** A chat is on screen: its own unread clears. */
    @Synchronized fun chatOpened(ids: Set<String>) {
        if (unread.keys.removeAll(ids)) publish()
    }

    /** A new connection: what the old socket said of running turns no longer holds. */
    @Synchronized fun reset() {
        working.clear()
        asks.clear()
        publish()
    }
}
