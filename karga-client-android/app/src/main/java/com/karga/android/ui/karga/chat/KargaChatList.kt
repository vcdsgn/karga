package com.karga.android.ui.karga.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TRANSIENT_LINE_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * The drawer's chat lists (BL-25): one per server and bot, kept for as long as the route lives; the line of a list that
 * could not be read; and the one transient line of the drawer and the search. [KargaChatsHost] composes it, and it has
 * no Compose beyond its state, so its rules hold without a screen.
 *
 * - A list is shown as it was kept, on every opening and on a switch of bots, and read behind it ([read]). A read answers
 *   into the list it was asked for, never into another bot's: the reads of every other list are cancelled the moment the
 *   list on screen changes ([show]), and a read under way is not started again. After a write it is ([reread]).
 * - [ChatListRead.Rows], whole, replaces the list and the line goes. Not whole, the chats read come first and the kept
 *   ones that are not among them follow: nothing vanishes because a page failed. [ChatListRead.Failed] keeps what there
 *   is and raises the line ([line]).
 * - [say]: the newest line replaces the one before and goes after [TRANSIENT_LINE_MS]. A pending one stays until its
 *   result replaces it or [endPending] ends it without one. A result that comes when neither the drawer nor the search
 *   is open ([open]) goes to the chat's toast instead of nowhere.
 * - BL-26, the search's server matches ([search], [matches]): asked [SEARCH_ASK_MS] after the last keystroke, for a query
 *   with a non-blank character; the ask before is cancelled and its answer dropped, also one that comes back despite
 *   the cancellation. Kept beside the lists, for the bot on screen and as long as the search is open; the same query
 *   again shows the answer it has, and a failure keeps nothing.
 */
@Stable
internal class KargaChatList(private val scope: CoroutineScope, private val onToast: (String) -> Unit) {
    /** A server and the bot on screen: each bot's chats are its own (F37.04), and another server has others. */
    data class Key(val server: String?, val bot: String?)

    private class Kept {
        /** The chats read, newest first; null until anything was read. */
        var rows by mutableStateOf<List<ChatSummary>?>(null)

        /** The line: the last read failed, so what is kept may be old, or nothing could be read. */
        var stale by mutableStateOf(false)

        /** The read under way, while it is active. */
        var job: Job? = null
    }

    // a state map: the entry of a list is made by its first read, after the scopes that draw it have looked for it once
    private val lists = mutableStateMapOf<Key, Kept>()

    // BL-26: a state map too, read where the search's rows are drawn
    /** The server's matches for each query asked in the search open now, by the query as sent. */
    private val found = mutableStateMapOf<String, List<ChatSummary>>()

    /** The list the matches are the bot's of; null with no search. */
    private var foundFor by mutableStateOf<Key?>(null)
    private var asking: Job? = null

    /** Whether the drawer or the search is open, as the host last composed it. */
    var open: Boolean = false

    /** The transient line; null when none is shown. */
    var said by mutableStateOf<String?>(null)
        private set
    private var pending = false
    private var timer: Job? = null

    /** The list's chats as kept, or null where nothing was read yet: the placeholders' case. */
    fun rows(key: Key): List<ChatSummary>? = lists[key]?.rows

    /**
     * BL-25: the list's line, read where it is drawn. The last read failed, or the connection is gone ([offline]): over
     * the chats kept it says they may be old; where nothing was read it stands where the placeholders would. Null for none.
     * Read in the scope that draws it, so that scope is composed again when the list is.
     */
    fun line(key: Key, offline: Boolean): String? {
        val list = lists[key] ?: return if (offline) KargaChatsCopy.LIST_FAILED else null
        val rows = list.rows
        return when {
            list.stale || offline -> if (rows == null) KargaChatsCopy.LIST_FAILED else KargaChatsCopy.LIST_STALE
            else -> null
        }
    }

    /**
     * Reads the list behind the kept one. A read under way for the list is not started again (Retry, a reopening and a
     * return Online ask through here); the read under way is returned.
     */
    fun read(key: Key, read: suspend () -> ChatListRead): Job {
        val list = lists.getOrPut(key) { Kept() }
        val underWay = list.job
        if (underWay?.isActive == true) return underWay
        return start(list, key, read)
    }

    /**
     * Reads again after a write (a delete, a branch). A read under way began before the write, so its answer is not good
     * enough: that read is dropped, its answer too if it comes back all the same, and one is asked once more. The read
     * is returned, to be joined where what it brought decides something.
     */
    fun reread(key: Key, read: suspend () -> ChatListRead): Job {
        val list = lists.getOrPut(key) { Kept() }
        list.job?.cancel()
        return start(list, key, read)
    }

    /**
     * [key] is the list on screen. Each request of a listing is asked for the bot on screen at that moment, so a read
     * of another list must not go on past a switch of bots: the reads of every other list are cancelled. A cancelled
     * read changes nothing: the list and its line stay as they were.
     */
    fun show(key: Key) {
        for ((other, list) in lists) {
            if (other != key) list.job?.cancel()
        }
    }

    private fun start(list: Kept, key: Key, read: suspend () -> ChatListRead): Job {
        val job = scope.launch {
            val answer = read()
            // a read mid-request may come back despite its cancellation: its answer is dropped all the same
            ensureActive()
            take(key, answer)
        }
        list.job = job
        return job
    }

    /** What a read answered, into the list it was asked for. */
    fun take(key: Key, read: ChatListRead) {
        val list = lists.getOrPut(key) { Kept() }
        when (read) {
            is ChatListRead.Rows -> {
                list.rows = if (read.whole) {
                    read.rows
                } else {
                    read.rows + list.rows.orEmpty().filter { old -> read.rows.none { it.id == old.id } }
                }
                list.stale = false
            }
            ChatListRead.Failed -> list.stale = true
        }
    }

    /** Changes the chats kept in place (a pin, a title, a delete the server confirmed); nothing is read. */
    fun amend(key: Key, change: (List<ChatSummary>) -> List<ChatSummary>) {
        lists[key]?.let { kept -> kept.rows?.let { kept.rows = change(it) } }
        // BL-26: the server's matches kept for the same list are the same chats
        if (foundFor == key) for ((query, rows) in found.toMap()) found[query] = change(rows)
    }

    /**
     * BL-26: [query] is the one on screen in the search, or null with the search closed. The server is asked
     * [SEARCH_ASK_MS] after the last keystroke, through [ask] with the query trimmed, for a query with a non-blank
     * character; the ask before is cancelled and an answer to it is dropped, also one that comes back despite the
     * cancellation. An answer is kept for the list on screen ([key]) and as long as the search is open: the same query
     * again shows it at once, and a failure keeps nothing, so the next ask goes again.
     */
    fun search(key: Key, query: String?, ask: suspend (String) -> ChatListRead) {
        asking?.cancel()
        asking = null
        if (query == null) {
            found.clear()
            foundFor = null
            return
        }
        if (foundFor != key) {
            found.clear()
            foundFor = key
        }
        val needle = query.trim()
        if (needle.isEmpty() || found.containsKey(needle)) return
        asking = scope.launch {
            delay(SEARCH_ASK_MS)
            val answer = ask(needle)
            // an ask cancelled mid-request may come back all the same: its answer is dropped all the same
            ensureActive()
            if (answer is ChatListRead.Rows) found[needle] = answer.rows
        }
    }

    /**
     * BL-26: the server's matches for [query] as the search shows them, or null where the query is blank, nothing was
     * asked for it yet or what was failed. Read where the search's rows are drawn.
     */
    fun matches(key: Key, query: String): List<ChatSummary>? {
        if (foundFor != key) return null
        return found[query.trim()]
    }

    /**
     * Says a line. The newest replaces the one before and goes after [TRANSIENT_LINE_MS]; a [pending] one stays until
     * its result replaces it or [endPending] ends it. With the drawer and the search closed, a result goes to the chat.
     */
    fun say(text: String, pending: Boolean = false) {
        timer?.cancel()
        this.pending = pending
        if (!open) {
            said = null
            if (!pending) onToast(text)
            return
        }
        said = text
        if (!pending) timer = scope.launch { delay(TRANSIENT_LINE_MS); said = null }
    }

    /** Ends a pending line that had no result: an export gone to the Save dialog, a call that was cancelled. */
    fun endPending() {
        if (!pending) return
        timer?.cancel()
        pending = false
        said = null
    }
}

/** BL-26: how long after the last keystroke the server is asked for a search's query. */
private const val SEARCH_ASK_MS = 300L
