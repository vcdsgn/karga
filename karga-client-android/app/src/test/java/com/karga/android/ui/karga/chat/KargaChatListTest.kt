package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The drawer's chat lists as the host keeps them (BL-25): what a read answers goes into the list it was asked for, a
 * read that is not whole drops nothing, a failure keeps what there is with the line, and the one transient line goes.
 * The search's server matches (BL-26) are kept beside them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KargaChatListTest {
    private val karga = KargaChatList.Key("studio", "karga")
    private val ops = KargaChatList.Key("studio", "ops")

    private val a = ChatSummary("a", "Chat A", 1.0)
    private val b = ChatSummary("b", "Chat B", 2.0)
    private val c = ChatSummary("c", "Chat C", 3.0)

    /** What the server answers a read, and the gate a read waits at when set; a read answers what it saw when it began. */
    private class Server {
        var answer: () -> ChatListRead = { ChatListRead.Rows(emptyList()) }
        var gate: CompletableDeferred<Unit>? = null
        var reads = 0

        /** A read cancelled while it waited comes back all the same: a port mid-request may. */
        var comesBackCancelled = false

        suspend fun chats(): ChatListRead {
            reads++
            val seen = answer
            try {
                gate?.await()
            } catch (cancelled: CancellationException) {
                if (!comesBackCancelled) throw cancelled
            }
            return seen()
        }
    }

    /** The lines that went to the chat's toast, the drawer and the search being closed. */
    private val toasts = mutableListOf<String>()

    /** BL-26: what the server answers a search, and the gate a search waits at when set; a search answers what it saw when it began. */
    private class Search {
        var answer: (String) -> ChatListRead = { ChatListRead.Failed }
        var gate: CompletableDeferred<Unit>? = null
        val asked = mutableListOf<String>()

        /** A search cancelled while it waited comes back all the same: a port mid-request may. */
        var comesBackCancelled = false

        suspend fun search(query: String): ChatListRead {
            asked += query
            val seen = answer
            try {
                gate?.await()
            } catch (cancelled: CancellationException) {
                if (!comesBackCancelled) throw cancelled
            }
            return seen(query)
        }
    }

    private fun TestScope.list() = KargaChatList(backgroundScope) { toasts += it }

    @Test
    fun `nothing is kept until a read answers, a failed read raises the line, and a whole one replaces and clears it`() = runTest {
        val list = list()
        assertNull("nothing read yet: the placeholders' case", list.rows(karga))
        assertNull(list.line(karga, offline = false))

        list.take(karga, ChatListRead.Failed)
        assertNull("a failure reads nothing", list.rows(karga))
        assertEquals("where nothing was read the line stands in place of the placeholders", KargaChatsCopy.LIST_FAILED, list.line(karga, offline = false))

        list.take(karga, ChatListRead.Rows(listOf(a, b)))
        assertEquals(listOf(a, b), list.rows(karga))
        assertNull("a whole read replaces the list and the line goes", list.line(karga, offline = false))

        list.take(karga, ChatListRead.Rows(listOf(c)))
        assertEquals("a whole read replaces the list", listOf(c), list.rows(karga))
    }

    @Test
    fun `a read that is not whole keeps the chats read before that are not among the new ones`() = runTest {
        val list = list()
        list.take(karga, ChatListRead.Rows(listOf(a, b)))
        list.take(karga, ChatListRead.Rows(listOf(c), whole = false))
        assertEquals("the new chats first, then the kept ones", listOf(c, a, b), list.rows(karga))
        assertNull("no line for a list that is not whole", list.line(karga, offline = false))

        val pinned = a.copy(pin = ChatPinState(pinned = true, revision = 1L, endpoint = "192.0.2.1"))
        list.take(karga, ChatListRead.Rows(listOf(pinned), whole = false))
        assertEquals("a chat read again is the server's row, once", listOf(pinned, c, b), list.rows(karga))
    }

    @Test
    fun `a failed read keeps what was read, with the line`() = runTest {
        val list = list()
        list.take(karga, ChatListRead.Rows(listOf(a, b)))
        list.take(karga, ChatListRead.Failed)
        assertEquals(listOf(a, b), list.rows(karga))
        assertEquals("over the chats kept, the line says they may be old", KargaChatsCopy.LIST_STALE, list.line(karga, offline = false))
    }

    @Test
    fun `2 s without a connection show the line over what was read, or where nothing was`() = runTest {
        val list = list()
        assertNull("online, nothing read: no line yet", list.line(karga, offline = false))
        assertEquals(KargaChatsCopy.LIST_FAILED, list.line(karga, offline = true))
        list.take(karga, ChatListRead.Rows(listOf(a)))
        assertEquals(KargaChatsCopy.LIST_STALE, list.line(karga, offline = true))
        assertNull("back online: the line goes with a list that was read", list.line(karga, offline = false))
    }

    @Test
    fun `each bot has its own list, and a slow read answers into the list it was asked for`() = runTest {
        val list = list()
        val slow = CompletableDeferred<Unit>()
        val server = Server().apply {
            answer = { ChatListRead.Rows(listOf(a, b)) }
            gate = slow
        }
        list.read(karga) { server.chats() }
        runCurrent()
        assertEquals(1, server.reads)
        assertNull("the first read is still under way", list.rows(karga))

        // the other bot's list is read meanwhile, and shows at once
        server.answer = { ChatListRead.Rows(listOf(c)) }
        server.gate = null
        list.read(ops) { server.chats() }
        runCurrent()
        assertEquals(listOf(c), list.rows(ops))
        assertNull(list.rows(karga))

        slow.complete(Unit)
        runCurrent()
        assertEquals("the slow answer lands in its own list", listOf(a, b), list.rows(karga))
        assertEquals("and in no other", listOf(c), list.rows(ops))
    }

    @Test
    fun `a read under way is not started again`() = runTest {
        val list = list()
        val server = Server().apply {
            answer = { ChatListRead.Failed }
            gate = CompletableDeferred()
        }
        list.read(karga) { server.chats() }
        runCurrent()
        list.read(karga) { server.chats() }
        list.read(karga) { server.chats() }
        runCurrent()
        assertEquals("one read while one is under way", 1, server.reads)

        server.gate!!.complete(Unit)
        runCurrent()
        assertEquals(KargaChatsCopy.LIST_FAILED, list.line(karga, offline = false))
        list.read(karga) { server.chats() }
        runCurrent()
        assertEquals("ended: the next read goes", 2, server.reads)
    }

    @Test
    fun `a line goes after four seconds, and the newest replaces the one before`() = runTest {
        val list = list().apply { open = true }
        list.say("one")
        assertEquals("one", list.said)
        advanceTimeBy(3_000)
        runCurrent()
        list.say("two")
        advanceTimeBy(3_999)
        runCurrent()
        assertEquals("the newest stays, its four seconds counting from itself", "two", list.said)
        advanceTimeBy(1)
        runCurrent()
        assertNull(list.said)
    }

    @Test
    fun `a pending line stays until its result replaces it, or it ends without one`() = runTest {
        val list = list().apply { open = true }
        list.say("Saving pin…", pending = true)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("Saving pin…", list.said)
        list.say("Chat pinned")
        advanceTimeBy(4_000)
        runCurrent()
        assertNull("the result's four seconds", list.said)

        list.say("Preparing export…", pending = true)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("Preparing export…", list.said)
        list.endPending()
        assertNull("gone to the Save dialog: the line ends without a result", list.said)
        advanceTimeBy(30_000)
        runCurrent()
        assertNull(list.said)
    }

    @Test
    fun `a result that comes with the drawer and the search closed goes to the chat`() = runTest {
        val list = list()
        list.open = true
        list.say("Saving pin…", pending = true)
        list.open = false
        list.say("Chat pinned")
        assertNull("nothing waits in the drawer for its next opening", list.said)
        assertEquals(listOf("Chat pinned"), toasts)

        list.say("Preparing export…", pending = true)
        assertEquals("a pending line says nothing anywhere", listOf("Chat pinned"), toasts)
        list.endPending()
        list.say("Hermes couldn’t export this chat.")
        assertEquals(listOf("Chat pinned", "Hermes couldn’t export this chat."), toasts)
        assertNull(list.said)
    }

    @Test
    fun `a change made in place changes the chats kept, and nothing where nothing was read`() = runTest {
        val list = list()
        list.take(karga, ChatListRead.Rows(listOf(a, b)))
        list.amend(karga) { rows -> rows.filterNot { it.id == "a" } }
        assertEquals(listOf(b), list.rows(karga))

        list.amend(ops) { rows -> rows + a }
        assertNull(list.rows(ops))
    }

    @Test
    fun `a list shown cancels the reads of every other list, and a cancelled read changes nothing`() = runTest {
        val list = list()
        list.take(karga, ChatListRead.Failed)
        val slow = CompletableDeferred<Unit>()
        val server = Server().apply {
            answer = { ChatListRead.Rows(listOf(a)) }
            gate = slow
        }
        list.read(karga) { server.chats() }
        list.read(ops) { server.chats() }
        runCurrent()
        assertEquals(2, server.reads)

        list.show(karga)
        slow.complete(Unit)
        runCurrent()
        assertEquals("the read of the list on screen lands", listOf(a), list.rows(karga))
        assertNull("the read of the other list is cancelled: nothing lands", list.rows(ops))

        // the other way: the read under way is karga's own, and its line stays as it was (rows kept: may be out of date)
        list.take(karga, ChatListRead.Failed)
        assertEquals(KargaChatsCopy.LIST_STALE, list.line(karga, offline = false))
        val again = CompletableDeferred<Unit>()
        server.gate = again
        list.read(karga) { server.chats() }
        runCurrent()
        list.show(ops)
        again.complete(Unit)
        runCurrent()
        assertEquals("a cancelled read leaves the line as it was", KargaChatsCopy.LIST_STALE, list.line(karga, offline = false))
        assertEquals(listOf(a), list.rows(karga))
        server.gate = null
        list.read(karga) { server.chats() }
        runCurrent()
        assertNull("and the next read goes", list.line(karga, offline = false))
    }

    @Test
    fun `a read that comes back despite its cancellation is dropped`() = runTest {
        val list = list()
        val slow = CompletableDeferred<Unit>()
        val server = Server().apply {
            answer = { ChatListRead.Rows(listOf(a)) }
            gate = slow
            comesBackCancelled = true
        }
        list.read(karga) { server.chats() }
        runCurrent()
        list.show(ops)
        slow.complete(Unit)
        runCurrent()
        assertNull("the answer of a read that was cancelled lands nowhere", list.rows(karga))
    }

    @Test
    fun `a read again after a write drops the answer of the read under way and asks once more`() = runTest {
        val list = list()
        list.take(karga, ChatListRead.Rows(listOf(a, b)))
        // a read begun before the delete: its answer is the list as it was, a in it
        val held = CompletableDeferred<Unit>()
        val server = Server().apply {
            answer = { ChatListRead.Rows(listOf(a, b)) }
            gate = held
            comesBackCancelled = true
        }
        list.read(karga) { server.chats() }
        runCurrent()
        assertEquals(1, server.reads)

        // the delete
        server.answer = { ChatListRead.Rows(listOf(b)) }
        server.gate = null
        list.amend(karga) { rows -> rows.filterNot { it.id == "a" } }
        val job = list.reread(karga) { server.chats() }
        runCurrent()
        assertEquals("asked once more", 2, server.reads)
        assertEquals("the read after the write lands", listOf(b), list.rows(karga))
        assertTrue("the read again can be joined", job.isCompleted)
        held.complete(Unit)
        runCurrent()
        assertEquals("the answer made before the write is dropped: a does not come back", listOf(b), list.rows(karga))
    }

    // BL-26: the server's matches for the search on screen

    @Test
    fun `a search is asked three hundred milliseconds after the last keystroke, never for a blank query, and its matches are the bot's on screen`() = runTest {
        val list = list()
        val server = Search().apply { answer = { ChatListRead.Rows(listOf(a, c)) } }
        list.search(karga, "") { server.search(it) }
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("a blank query asks nothing", emptyList<String>(), server.asked)
        assertNull(list.matches(karga, ""))

        list.search(karga, "  a  ") { server.search(it) }
        advanceTimeBy(299)
        runCurrent()
        assertEquals("nothing before the pause", emptyList<String>(), server.asked)
        assertNull(list.matches(karga, "a"))
        advanceTimeBy(1)
        runCurrent()
        assertEquals("the query as sent, trimmed", listOf("a"), server.asked)
        assertEquals(listOf(a, c), list.matches(karga, "a"))
        assertEquals("the query on screen is matched trimmed", listOf(a, c), list.matches(karga, " a "))
        assertNull("another bot's search shows none of them", list.matches(ops, "a"))
    }

    @Test
    fun `fast typing asks once, for the last query, and an answer to the query before changes nothing`() = runTest {
        val list = list()
        val slow = CompletableDeferred<Unit>()
        val server = Search().apply {
            answer = { q -> if (q == "a") ChatListRead.Rows(listOf(a)) else ChatListRead.Rows(listOf(b)) }
            gate = slow
            comesBackCancelled = true
        }
        list.search(karga, "a") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("a"), server.asked)

        // typed on before the answer: the ask before is cancelled
        server.gate = null
        list.search(karga, "ab") { server.search(it) }
        advanceTimeBy(299)
        runCurrent()
        list.search(karga, "abc") { server.search(it) }
        advanceTimeBy(299)
        runCurrent()
        assertEquals("the pause starts again at the last keystroke", listOf("a"), server.asked)
        assertNull("nothing shows while the pause lasts", list.matches(karga, "abc"))
        advanceTimeBy(1)
        runCurrent()
        assertEquals("one ask, for the last query", listOf("a", "abc"), server.asked)
        assertEquals(listOf(b), list.matches(karga, "abc"))

        // the first answer comes back despite its cancellation
        slow.complete(Unit)
        runCurrent()
        assertNull("the answer to the query before lands nowhere", list.matches(karga, "a"))
        assertEquals(listOf(b), list.matches(karga, "abc"))
    }

    @Test
    fun `the same query again uses the answer it has, and asks once more after a failure`() = runTest {
        val list = list()
        val server = Search().apply { answer = { q -> if (q == "x") ChatListRead.Failed else ChatListRead.Rows(listOf(a)) } }
        list.search(karga, "x") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertNull("a failure keeps nothing", list.matches(karga, "x"))
        list.search(karga, "x") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertEquals("so the next ask goes again", listOf("x", "x"), server.asked)

        list.search(karga, "y") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf(a), list.matches(karga, "y"))
        list.search(karga, "") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        list.search(karga, "y") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertEquals("blank and back: the answer it has", listOf("x", "x", "y"), server.asked)
        assertEquals(listOf(a), list.matches(karga, "y"))
    }

    @Test
    fun `the search closed forgets the matches, and the answer of an ask under way lands nowhere`() = runTest {
        val list = list()
        val slow = CompletableDeferred<Unit>()
        val server = Search().apply {
            answer = { ChatListRead.Rows(listOf(a)) }
            gate = slow
            comesBackCancelled = true
        }
        list.search(karga, "y") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("y"), server.asked)
        list.search(karga, null) { server.search(it) }
        slow.complete(Unit)
        runCurrent()
        assertNull(list.matches(karga, "y"))
        server.gate = null
        list.search(karga, "y") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        assertEquals("the search opened again asks again", listOf("y", "y"), server.asked)
    }

    @Test
    fun `a change made in place changes the server's matches with the list`() = runTest {
        val list = list()
        val server = Search().apply { answer = { ChatListRead.Rows(listOf(a, c)) } }
        list.search(karga, "c") { server.search(it) }
        advanceTimeBy(300)
        runCurrent()
        list.amend(karga) { rows -> rows.map { if (it.id == "c") it.copy(title = "Renamed") else it } }
        assertEquals(listOf(a, c.copy(title = "Renamed")), list.matches(karga, "c"))
        list.amend(karga) { rows -> rows.filterNot { it.id == "c" } }
        assertEquals(listOf(a), list.matches(karga, "c"))
        assertNull("nothing was read into the list itself", list.rows(karga))
    }
}
