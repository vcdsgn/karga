package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboundMessage
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import java.util.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-11: every order the server allows for the messages of a scenario, through the real port and controller over a
 * scripted socket. The chat has turns of the SAME text as the messages, so nothing may be matched by text. For every
 * order, at the end: each message once, each with its whole reply once, every turn complete, none without a prompt,
 * the outbox empty, and one submit per message on the wire besides the repeats of the scenario. Whatever is still
 * asked when the steps are over is answered after everything. A failure names its order (and the seed that drew it).
 *
 * Two servers. Hermes 1.0.8 ([Hermes], the wire of ids): every `session.resume` answer carries `pending`, the
 * admissions not over yet, in order; a user's row carries the id its message went out under; a complete says whose
 * turn ended; a start names no turn. A prompt's row is filed some time after its turn starts, not while it waits; the
 * reply's row is filed before the end is sent, while the turn still runs. A first submit is answered `queued`, also
 * when its turn starts at once; a repeat is answered as its admission stands. The older wire ([OlderWire]): no ids,
 * no `pending`; `inflight` and `queued` say what runs and what waits, a start names its turn, and a prompt's row is
 * filed as its turn starts; there nothing goes again under an id, and the scenarios that exist there are kept.
 *
 * The steps: A the answer to the oldest submit not answered yet; S the turn of the message that waits longest starts;
 * 1, 2 two pieces of its reply; U the user's row is filed; R the reply's row is filed; C the turn ends. s another
 * device's turn starts (its row is filed, a piece streams); c it ends. J the re-attach's answer, and whatever it asks
 * next; r the answers to the questions about the chat that wait. The chat is opened with the re-attach's answer still
 * pending, so that the turn's events may be held behind it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatOrderTest {

    /** The chat port over a scripted socket, as a session authority answers ([ids]) or as the older wire does. */
    private class Harness(val scope: TestScope, val outbox: MessageOutbox = InMemoryMessageOutbox(), val ids: Boolean = true) {
        val transport = ScriptedTransport()
        /** BL-11 r7: the seqs the client kept, as a reconnect replays from them. */
        val watermarks = InMemoryWatermarks()
        val client = GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0, rpcTimeoutMs = 60_000L),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val clients = kotlinx.coroutines.flow.MutableStateFlow<GatewayClient?>(client)
        val sessions = InMemorySessionStore()
        /** The submits the server took already: each frame is taken once, as it arrives. */
        val taken = HashSet<String>()
        /** The answers the phone gave to what the bot asked, as they reached the server: each frame is taken once. */
        val took = HashSet<String>()
        /** karga #29: the app back in the foreground, as MainActivity.onStart says it through the runtime. */
        val returns = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        /** The screen: the controller on the chat, replaced as a return to the app replaces it ([Step.Watch]). */
        var screen: TypedChatController? = null
        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, outbox = outbox, server = { "192.0.2.10" }, profile = { "default" }, returns = returns)

        /** The requests answered so far, by id: the rest are pending. */
        val answered = mutableSetOf<String>()

        /** The re-attach's question about the chat: left pending until its step (J). */
        var held: String? = null

        private fun ready() =
            if (ids) TestFrames.gatewayReady("e2").replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else TestFrames.gatewayReady("e2")

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(ready())
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
        }

        /** The socket drops with a code the client retries, and nothing is answered until the test lets it. */
        fun drop() {
            transport.close(1001, "idle timeout")
            scope.runCurrent()
            assertTrue("waiting to retry", client.status.value is TransportStatus.WaitingToRetry)
        }

        /** The backoff runs out and the socket is up again, under the same epoch: the client replays what it missed (asked, not answered here). */
        fun back() {
            scope.advanceTimeBy(500)
            scope.runCurrent()
            transport.frame(ready())
            scope.runCurrent()
            assertTrue(transport.sent.any { it.contains("\"client.capabilities\"") })
            transport.answerLatest("client.capabilities", """{"server_requests":[]}""")
            scope.runCurrent()
        }

        /** The chat a `session.resume` request asks about. */
        fun sessionOf(request: String): String? = Json.parseToJsonElement(request).jsonObject["params"]!!.jsonObject["session_id"]?.jsonPrimitive?.content

        /** The `last_seen` a `session.events.since` request asks from. */
        fun lastSeen(request: String): Long = Json.parseToJsonElement(request).jsonObject.getValue("params").jsonObject.getValue("last_seen").jsonPrimitive.content.toLong()

        fun frames(method: String): List<String> = transport.sent.filter { it.contains("\"$method\"") }

        /** The request frames of [method] not answered yet, oldest first; the held one is left out unless [withHeld]. */
        fun pending(method: String, withHeld: Boolean = false): List<String> =
            frames(method).filter { idOf(it) !in answered && (withHeld || idOf(it) != held) }

        fun answer(request: String, result: String) {
            answered += idOf(request)
            transport.frame(TestFrames.respondTo(request, result))
        }

        /** The answer the phone gave to the bot's question [srq], on the wire: a response to its request. */
        fun answersOf(srq: String): List<String> = transport.sent.filter { it.contains("\"id\":\"$srq\"") && it.contains("\"result\"") }

        private fun idOf(request: String): String = Json.parseToJsonElement(request).jsonObject.getValue("id").jsonPrimitive.content

        fun stop() {
            client.stop()
            scope.runCurrent()
        }
    }

    /** One message of a scenario: the id it goes out under, its text, and the two pieces its reply comes in. */
    private class Message(val id: String, val text: String, val pieces: List<String>)

    /** What a step of an order does is the server's; both servers take the same steps. */
    private interface ChatServer {
        /** `session.resume`'s answer, in the server's shape, as it holds the chat now. */
        fun resume(): String

        /** A submit [frame] reaches the server: it is admitted as it arrives. */
        fun take(frame: String)

        /** An answer the phone gave to what the bot asked reaches the server; [frame] is its response. Nothing is asked there, by default. */
        fun took(frame: String) {}

        /** The bot calls a tool in the running turn, done at once; no event where the server's scenarios have no tool. */
        fun toolCall(): List<String> = emptyList()

        /** The bot asks in the running turn; null where the server's scenarios ask nothing. */
        fun ask(): String? = null

        /** The catch-up's replay from [since] once the socket is up again; null where no replay is a scenario. */
        fun replay(since: Long, truncated: Boolean, events: Boolean): String? = null

        /** The same answer asked without the rows (`omit_messages`); the rows are left out. */
        fun resume(omit: Boolean): String = resume()

        /** Another chat of the bot's ([OTHER_CHAT]), opened in between while the scenario's turn runs in its own: nothing runs there; [omit] as [resume]'s. */
        fun otherResume(omit: Boolean): String {
            val rows = if (omit) "[]" else OTHER_ROWS.joinToString(",") { (role, text) -> "{\"role\":\"$role\",\"text\":\"$text\"}" }
            return """{"session_id":"$OTHER_RUNTIME","stored_session_id":"$OTHER_CHAT","message_count":${OTHER_ROWS.size},"messages":[$rows],"running":false,"pending":[],"info":{}}"""
        }

        /** `session.create`'s answer: the new chat a message starts; the chat itself, where the server's scenarios open a stored one. */
        fun created(): String = """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"messages":[],"info":{}}"""

        /** The answer to the submit [frame], as the server words that admission now. */
        fun admission(frame: String): String

        /** The message that waits longest starts its turn: the event frames, none when no message waits. */
        fun start(): List<String>

        /** A piece of the running turn's reply: the event frames. */
        fun delta(index: Int, text: String): List<String>

        /** The user's row of the running turn is filed. */
        fun fileUser()

        /** The reply's row of the running turn is filed. */
        fun fileReply()

        /** The running turn ends: the event frames. */
        fun complete(): List<String>

        /** Another device's turn, waiting before the phone's message, starts: its row is filed and a piece streams. */
        fun otherStarts(): List<String>

        /** The other device's turn ends: its reply's row is filed. */
        fun otherComplete(): List<String>

        /** The turn that waits longest or runs streams the rest of its reply and ends, as its steps would: for what the order left. */
        fun finishTurn(): List<String>
    }

    /**
     * The older wire: no ids, no `pending`. Every answer is built from the chat as the server holds it at the moment
     * it is given. A prompt's row is filed as its turn starts, not while it waits; a submit is answered queued while
     * another turn runs, and started when its turn can begin; the message waiting behind a turn starts as that ends.
     */
    private class OlderWire(private val messages: List<Message>, first: Pair<String, String>) : ChatServer {
        private var rows: List<Pair<String, String>> = listOf("user" to first.first, "assistant" to first.second)

        /** The turn that runs: its message's text, its reply so far, the id its start names. */
        private var running: Triple<String, String, String>? = null

        /** The messages whose turn did not start yet, in order; how many of them the server took; whether one waits behind a turn of another device's. */
        private var next = 0
        private var taken = 0
        private var queued = false

        /** The turns that ended. */
        private val ended = HashSet<String>()

        /** The turn of another device's. */
        private var other: Triple<String, String, String>? = null

        override fun take(frame: String) {
            taken++
            // a submit that reaches the server while another turn runs is held behind it
            if (other != null || running != null) queued = true
        }

        override fun admission(frame: String): String {
            val text = textOf(frame)
            return when {
                text in ended -> """{"status":"queued","admission":"terminal"}"""
                other != null -> """{"status":"queued","admission":"queued"}"""
                else -> """{"status":"streaming","admission":"started","user_row_id":5}"""
            }
        }

        override fun start(): List<String> {
            val message = messages.getOrNull(next)?.takeIf { next < taken } ?: return emptyList()
            // one that waited behind a turn started as that ended: this start is its event
            if (running?.first != message.text) running = Triple(message.text, "", "t${next + 20}")
            next++
            queued = false
            return listOf(event("message.start", """{"turn_id":"${running!!.third}"}"""))
        }

        /** The running message's own piece: each message is answered with its reply, as its steps come or at the end. */
        override fun delta(index: Int, text: String): List<String> {
            val turn = running ?: return emptyList()
            val piece = messages.firstOrNull { it.text == turn.first }?.pieces?.getOrNull(index) ?: return emptyList()
            running = Triple(turn.first, turn.second + piece, turn.third)
            return listOf(event("message.delta", """{"text":"$piece"}"""))
        }

        override fun fileUser() {}

        override fun fileReply() {}

        override fun complete(): List<String> {
            val turn = other ?: running ?: return emptyList()
            rows = rows + listOf("user" to turn.first, "assistant" to turn.second)
            // the message that waited behind a turn of another device's starts as that ends; its start event is its own step
            if (other != null) {
                other = null
                if (queued) running = Triple(messages[next].text, "", "t${next + 20}")
            } else {
                ended += turn.first
                running = null
            }
            return listOf(event("message.complete", """{"text":"done","status":"complete"}"""))
        }

        override fun finishTurn(): List<String> {
            if (running == null) start()
            val turn = running ?: return emptyList()
            val message = messages.firstOrNull { it.text == turn.first } ?: return complete()
            val frames = ArrayList<String>()
            message.pieces.forEachIndexed { index, _ ->
                if (message.pieces.take(index + 1).joinToString("").length <= turn.second.length) return@forEachIndexed
                frames += delta(index, "")
            }
            return frames + complete()
        }

        private fun event(type: String, payload: String): String =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt-1","seq":${seq++},"payload":$payload}}"""

        private var seq = 20L

        override fun otherStarts(): List<String> {
            other = Triple("From the Mac", "Looking", "t10")
            return listOf(event("message.start", """{"turn_id":"t10"}"""), event("message.delta", """{"text":"Looking"}"""))
        }

        override fun otherComplete(): List<String> = complete()

        override fun resume(): String {
            val list = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
            val turn = other ?: running
            val inflight = turn?.let { ""","inflight":{"user":"${it.first}","assistant":"${it.second}","streaming":true}""" } ?: ""
            val queue = if (queued && messages.getOrNull(next) != null) ""","queued":{"user":"${messages[next].text}"}""" else ""
            return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$list],"running":${turn != null},"info":{}$inflight$queue}"""
        }
    }

    /** A row of Hermes' transcript; [ids] are the submissions a user's row was sent under: one, or several when they were joined into it; [extra] its other fields, as it carries them. */
    private class Row(val role: String, val text: String, val ids: List<String> = emptyList(), val extra: String = "")

    /** An admission: the message under [id], waiting, or the turn that runs. [pieces] is the reply its turn streams, as its steps come. */
    private class Admission(val id: String, val text: String, val pieces: List<String>, var status: String = "queued")

    /**
     * The chat as Hermes 1.0.8 holds it. A submit is admitted as its frame arrives, behind whatever waits, and gets the
     * next of [replies]; a repeat of an admission it has changes nothing. The first answer to a message says `queued`
     * (also when its turn starts at once); a repeat is answered as the admission stands. A prompt's row is filed as its
     * own step after its start; the reply's row before the end, while the turn still runs. Nothing is said of the
     * running turn but in `pending`. [other] is another device's message, admitted before the scenario and waiting: the
     * phone's queues behind it. BL-11: a restart finds the chat as it was left, with [waiting] admissions (id, text,
     * status) and the turns that [ran] (id, text, reply).
     */
    private class Hermes(
        private val replies: List<List<String>>,
        /** The chat's first turn, as a stored chat holds it; null for the new chat a message starts. */
        first: Pair<String, String>?,
        private val other: String? = null,
        waiting: List<Triple<String, String, String>> = emptyList(),
        ran: List<Triple<String, String, String>> = emptyList(),
        /** The chat as the server names it: its runtime id and its stored id. */
        private val session: Pair<String, String> = "rt-1" to "stored-1",
    ) : ChatServer {
        private val rows = ArrayList<Row>()
        private val pending = ArrayList<Admission>()

        /** The ids whose submit reached the server before: a submit under one is a repeat. */
        private val seen = HashSet<String>()

        /** The ids whose first answer is still owed: it says queued, whatever the turn did meanwhile. */
        private val owed = HashSet<String>()

        /** The admission whose turn runs. */
        private var running: Admission? = null

        /** The running turn's text so far, as the server streamed it. */
        private var reply = ""
        private var replyFiled = false

        /** The running turn's user's row is filed: by its step, or by its end, which names it (`persisted_turn.user_row_id`). */
        private var userFiled = false
        private var seq = 20L

        /** How many of [replies] were given to messages already. */
        private var given = 0

        /** BL-11 r7: the question the bot asked in the running turn, and whether the phone's answer reached the server. */
        private var asked = false
        private var answered = false

        /** BL-11 r7: every event the server sent, by its seq, as its ring holds them for a catch-up's replay. */
        private val ring = ArrayList<Pair<Long, String>>()

        init {
            if (first != null) {
                rows += Row("user", first.first, listOf("old-0"))
                rows += Row("assistant", first.second)
            }
            other?.let { pending += Admission(OTHER, it, listOf("Looking")) }
            waiting.forEach { (id, text, status) ->
                seen += id
                pending += Admission(id, text, replyFor(), status)
                if (status == STARTED) running = pending.last()
            }
            ran.forEach { (id, text, text2) ->
                seen += id
                rows += Row("user", text, listOf(id))
                rows += Row("assistant", text2)
            }
        }

        private fun replyFor(): List<String> = replies.getOrNull(given++).orEmpty()

        /** The turn a restart finds running had streamed [pieces] of its reply, and filed its user's row or not. */
        fun streamed(pieces: Int, rowFiled: Boolean) {
            reply = running!!.pieces.take(pieces).joinToString("")
            if (rowFiled) fileUser()
        }

        override fun take(frame: String) {
            val id = submissionOf(frame) ?: return
            if (!seen.add(id)) return
            pending += Admission(id, textOf(frame), replyFor())
            owed += id
        }

        override fun admission(frame: String): String {
            val id = submissionOf(frame) ?: return """{"status":"streaming"}"""
            val admission = pending.firstOrNull { it.id == id }
            val word = when {
                owed.remove(id) -> QUEUED
                admission == null -> "terminal"
                admission.status == STARTED -> STARTED
                else -> QUEUED
            }
            return """{"status":"${if (word == STARTED) "streaming" else "queued"}","admission":"$word"}"""
        }

        override fun start(): List<String> {
            val next = pending.firstOrNull { it.status == QUEUED } ?: return emptyList()
            next.status = STARTED
            running = next
            reply = ""
            replyFiled = false
            userFiled = false
            return listOf(event("message.start", "{}"))
        }

        /** The running admission's own piece: each message is answered with its reply, as the steps come or at the end. */
        override fun delta(index: Int, text: String): List<String> {
            val piece = running?.pieces?.getOrNull(index) ?: return emptyList()
            reply += piece
            return listOf(event("message.delta", """{"text":"$piece"}"""))
        }

        override fun fileUser() {
            val admission = running ?: return
            if (userFiled) return
            rows += Row("user", admission.text, listOf(admission.id))
            userFiled = true
        }

        override fun fileReply() {
            if (running == null) return
            rows += Row("assistant", reply)
            replyFiled = true
        }

        override fun complete(): List<String> {
            val admission = running ?: return emptyList()
            fileUser()
            if (!replyFiled) fileReply()
            pending.remove(admission)
            running = null
            return listOf(
                event(
                    "message.complete",
                    """{"text":"$reply","status":"complete","persisted_turn":{"complete":true,"row_ids":[${rows.size - 2},${rows.size - 1}],"user_row_id":${rows.size - 2},"final_assistant_row_id":${rows.size - 1},"submission_id":"${admission.id}"}}""",
                ),
            )
        }

        override fun otherStarts(): List<String> {
            val admission = pending.first { it.id == OTHER }
            admission.status = STARTED
            running = admission
            reply = "Looking"
            replyFiled = false
            userFiled = false
            fileUser()
            return listOf(event("message.start", "{}"), event("message.delta", """{"text":"Looking"}"""))
        }

        override fun otherComplete(): List<String> = complete()

        override fun finishTurn(): List<String> {
            if (running == null) start()
            val admission = running ?: return emptyList()
            val frames = ArrayList<String>()
            admission.pieces.forEachIndexed { index, piece ->
                if (admission.pieces.take(index + 1).joinToString("").length <= reply.length) return@forEachIndexed
                frames += delta(index, piece)
            }
            return frames + complete()
        }

        override fun took(frame: String) {
            if (frame.contains("\"id\":\"$QUESTION\"") && frame.contains("\"answers\"")) answered = true
        }

        /** BL-11 r7: the bot calls a tool in the running turn, and it is done at once: the row of the call and the tool's row are filed as it ends. */
        override fun toolCall(): List<String> {
            val call = event("tool.start", """{"tool_id":"tc1","name":"bash","context":"df -h","args_text":null}""")
            val done = event("tool.complete", """{"tool_id":"tc1","name":"bash","duration_s":1.5,"result":"ok"}""")
            if (running != null) {
                rows += Row("assistant", "")
                rows += Row("tool", "", extra = ""","name":"bash","tool_call_id":"tc1","content":"ok"""")
            }
            return listOf(call, done)
        }

        /** `session.create`'s answer: the new chat a message starts, empty, as the server names it. */
        override fun created(): String = """{"session_id":"${session.first}","stored_session_id":"${session.second}","message_count":0,"messages":[],"info":{}}"""

        /** BL-11 r7: the bot asks in the running turn; a server request, no event. */
        override fun ask(): String {
            asked = true
            return """{"jsonrpc":"2.0","id":"$QUESTION","method":"clarify","params":{"session_id":"${session.first}","questions":[{"qid":"q1","question":"Which colour?","choices":["Blue","Green"]}]}}"""
        }

        /** The request the server lists as still open, beside any others; nothing when none is. */
        private fun openRequests(): String =
            if (asked && !answered) ""","open_requests":[{"id":"$QUESTION","method":"clarify","params":{"session_id":"${session.first}","questions":[{"qid":"q1","question":"Which colour?","choices":["Blue","Green"]}]}}]""" else ""

        /** The catch-up's replay from [since]: the events the ring holds after it, or none; the open request is listed. */
        override fun replay(since: Long, truncated: Boolean, events: Boolean): String {
            val held = if (events) ring.filter { it.first > since }.map { it.second } else emptyList()
            return TestFrames.eventsSinceResult("e2", latestSeq = seq - 1, truncated = truncated, eventsJson = held.joinToString(",", "[", "]")).removeSuffix("}") + openRequests() + "}"
        }

        override fun resume(): String = resume(omit = false)

        /** `session.resume`'s answer; without its rows when [omit] (`omit_messages`): what runs and what is asked is said all the same. */
        override fun resume(omit: Boolean): String {
            val list = rows.joinToString(",") { row ->
                val metadata = if (row.ids.isEmpty()) "" else ""","display_metadata":{${if (row.ids.size == 1) "\"submission_id\":\"${row.ids[0]}\"" else "\"submission_id\":\"${row.ids[0]}\",\"submission_ids\":[${row.ids.joinToString(",") { "\"$it\"" }}]}"}}"""
                """{"role":"${row.role}","text":"${row.text}"$metadata${row.extra}}"""
            }
            val admissions = pending.joinToString(",") { """{"admission_id":"adm-${it.id}","status":"${it.status}","input_id":"${it.id}","text":"${it.text}","execution_generation":1,"steering":false}""" }
            // karga-core (wire.rs, from_admissions) makes the older apps' `inflight` and `queued` of the first started and
            // the first queued admission, with no reply text; the phone gets them beside `pending`
            val started = pending.firstOrNull { it.status == STARTED }
            val inflight = if (started != null) ""","inflight":{"user":"${started.text}","assistant":"","streaming":true}""" else ""
            val queue = pending.firstOrNull { it.status == QUEUED }?.let { ""","queued":{"user":"${it.text}"}""" }.orEmpty()
            return """{"session_id":"${session.first}","stored_session_id":"${session.second}","message_count":${rows.size},"messages":${if (omit) "[]" else "[$list]"},"running":${started != null},"pending":[$admissions]$inflight$queue,"info":{}${openRequests()}}"""
        }

        private fun event(type: String, payload: String): String {
            val frame = """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"${session.first}","seq":$seq,"payload":$payload}}"""
            ring += seq to frame
            seq++
            return frame
        }

        private companion object {
            const val QUEUED = "queued"
            const val STARTED = "started"
            const val OTHER = "mac-1"

            /** BL-11 r7: the request id of the bot's question. */
            const val QUESTION = "srq-91"
        }
    }

    /**
     * One step of an order. Each is an object of its own, so that two steps of one kind are two: an order is a list of
     * them, compared as they are placed.
     */
    private sealed interface Step {
        val letter: String

        /** A: the answer to the oldest submit not answered yet. */
        class Answer : Step { override val letter = "A" }

        /** S: the turn of the message that waits longest starts. */
        class Start : Step { override val letter = "S" }

        /** 1, 2: a piece of the running turn's reply. */
        class Piece(val index: Int) : Step { override val letter = (index + 1).toString() }

        /** U: the user's row of the running turn is filed. */
        class FileUser : Step { override val letter = "U" }

        /** R: the reply's row of the running turn is filed. */
        class FileReply : Step { override val letter = "R" }

        /** C: the running turn ends. */
        class Complete : Step { override val letter = "C" }

        /** s: another device's turn starts. */
        class OtherStarts : Step { override val letter = "s" }

        /** c: another device's turn ends. */
        class OtherComplete : Step { override val letter = "c" }

        /** J: the re-attach's answer, and whatever it asks next. */
        class Reattach : Step { override val letter = "J" }

        /** T: the bot calls a tool in the running turn, done at once. */
        class ToolCall : Step { override val letter = "T" }

        /** Q: the bot asks in the running turn: the card is up. */
        class Ask : Step { override val letter = "Q" }

        /** D: the socket drops; nothing is answered until it is up again. */
        class Drop : Step { override val letter = "D" }

        /** B: the socket is up again, and the catch-up's replay answers as [replay] says. */
        class Back(val replay: Replay) : Step { override val letter = "B" }

        /** L: the person answers the card. */
        class Give : Step { override val letter = "L" }

        /** R!: the app is back in the foreground, past the moment a re-attach asked: the chat is asked what the server holds. */
        class Return : Step { override val letter = "R!" }

        /** W: the screen comes back as a new one (a return to the app that rebuilt it): its chat is read and followed again. */
        class Watch : Step { override val letter = "W" }

        /** r: the answers to the questions about the chat that wait. */
        class Rows : Step { override val letter = "r" }

        /** N, n, X: the screen leaves the chat while its turn runs on the server, by [way]; the chat that replaces it on screen is read and joined. */
        class Leave(val way: Left) : Step { override val letter = way.letter }

        /** O, o, x: the chat is on screen again, by [way]: its rows are read, its follower joins, and whatever is asked meanwhile is answered. */
        class OpenedAgain(val way: Left) : Step { override val letter = way.back }
    }

    /** How the screen left the chat, and comes back to it; [other] is what the screen shows meanwhile, when it is not a new chat. */
    private enum class Left(val letter: String, val back: String, val word: String, val other: List<Pair<String, String>>) {
        /** New chat; the chat is opened again over what runs elsewhere, as the drawer opens it. */
        NEW_CHAT("N", "O", "New chat", emptyList()),

        /** Another chat opened in between, over the reply (a tap in the drawer, a tapped notice of that chat); and back the same way. */
        OTHER_CHAT("n", "o", "another chat opened in between", OTHER_SCREEN),

        /** A switch of bot, which opens that bot's chat; and a switch back. */
        BOT("X", "x", "a switch of bot", OTHER_SCREEN),
    }

    /** One order of one scenario; its name is in every failure. */
    private class Order(val scenario: String, val steps: List<Step>) {
        override fun toString() = "$scenario [${steps.joinToString(" ") { it.letter }}]"
    }

    /** The steps of the turn of one message, and the orders of them the server keeps. */
    private class Turn(val start: Step, val user: Step, val pieces: List<Step>, val reply: Step, val complete: Step) {
        val all: List<Step> get() = listOf(start, user, pieces[0], pieces[1], reply, complete)

        /** The start before all; the user's row after it and before the reply's row; the pieces in theirs; the reply's row after the last piece and before the end. */
        val keeps: List<Pair<Step, Step>> get() = listOf(
            start to pieces[0], pieces[0] to pieces[1], pieces[1] to reply, reply to complete, start to user, user to reply,
        )
    }

    private fun turn() = Turn(Step.Start(), Step.FileUser(), listOf(Step.Piece(0), Step.Piece(1)), Step.FileReply(), Step.Complete())

    /** The turn's steps in one fixed order of the server's, the user's row filed at [at] (1: at once, 2: after the first piece, 3: after the second). */
    private fun turnSteps(at: Int): List<Step> =
        mutableListOf<Step>(Step.Start(), Step.Piece(0), Step.Piece(1), Step.FileReply(), Step.Complete()).apply { add(at, Step.FileUser()) }

    private fun TestScope.settle() = repeat(4) { runCurrent() }

    /** Every submit that left the phone and the server has not taken yet is admitted, as it arrives; and the answers the phone gave the bot reach it, as they leave. */
    private fun TestScope.handOver(h: Harness, server: ChatServer) {
        h.frames("prompt.submit").filterNot { it in h.taken }.forEach { h.taken += it; server.take(it) }
        h.transport.sent.filter { it.contains("\"id\":\"srq-") && it.contains("\"result\"") }.filterNot { it in h.took }.forEach { h.took += it; server.took(it) }
    }

    /** Lets the chat's work run, hands the server what left the phone meanwhile, and names the new chat a message starts. */
    private fun TestScope.settle(h: Harness, server: ChatServer) {
        settle()
        handOver(h, server)
        // the new chat a message starts, as the server names it
        h.pending("session.create").firstOrNull()?.let { h.answer(it, server.created()) }
        settle()
    }

    /**
     * Runs [order] over [server]. A question about the chat is answered as the server holds it at the moment of its
     * step: the re-attach's at J (with whatever it asks next), the rows' at r, the oldest pending one first. Whatever
     * is still pending when the steps are over is answered after everything.
     */
    private suspend fun TestScope.run(h: Harness, server: ChatServer, order: Order, give: (() -> Unit)? = null, afterStep: (TypedChatController, Step, Order) -> Unit = { _, _, _ -> }) {
        fun answerRows(all: Boolean) {
            while (true) {
                val pending = h.pending("session.resume", withHeld = all)
                if (pending.isEmpty()) break
                // BL-11 r7: an ask without the rows (`omit_messages`) is answered without them; another chat's as that chat is
                val ask = pending.first()
                val omit = ask.contains("\"omit_messages\":true")
                h.answer(ask, if (h.sessionOf(ask) == OTHER_CHAT) server.otherResume(omit) else server.resume(omit = omit))
                if (all) h.held = null
                settle(h, server)
            }
            // BL-04's read of a running turn's events: nothing of it is held here, so the rows say what the turn holds
            h.pending("session.events.since").forEach { h.answer(it, TestFrames.eventsSinceResult("p1", latestSeq = 0, truncated = true)) }
            settle(h, server)
        }
        // what left the phone before the first step reached the server before it
        settle(h, server)
        for (step in order.steps) {
            when (step) {
                // the server has every submit that left the phone before it answers one: in the new chat a message starts,
                // the submit leaves as the chat is created, after the settle that answered its creation
                is Step.Answer -> {
                    handOver(h, server)
                    h.pending("prompt.submit").firstOrNull()?.let { h.answer(it, server.admission(it)) }
                }
                // the server has every submit that left the phone before a turn can start (in the new chat a message starts,
                // the submit leaves as the chat is created)
                is Step.Start -> {
                    handOver(h, server)
                    server.start().forEach(h.transport::frame)
                }
                is Step.Piece -> server.delta(step.index, "").forEach(h.transport::frame)
                is Step.FileUser -> server.fileUser()
                is Step.FileReply -> server.fileReply()
                is Step.Complete -> server.complete().forEach(h.transport::frame)
                is Step.OtherStarts -> server.otherStarts().forEach(h.transport::frame)
                is Step.OtherComplete -> server.otherComplete().forEach(h.transport::frame)
                is Step.Reattach -> answerRows(all = true)
                is Step.Rows -> answerRows(all = false)
                is Step.ToolCall -> server.toolCall().forEach(h.transport::frame)
                is Step.Ask -> server.ask()?.let(h.transport::frame)
                is Step.Drop -> h.drop()
                is Step.Back -> {
                    h.back()
                    // the catch-up's replay of the open chat, as the server's ring holds it
                    h.pending("session.events.since").forEach { h.answer(it, server.replay(h.lastSeen(it), step.replay.truncated, step.replay.events) ?: TestFrames.eventsSinceResult("p1", latestSeq = 0, truncated = true)) }
                }
                is Step.Give -> give?.invoke()
                is Step.Return -> {
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
                    h.returns.emit(Unit)
                }
                is Step.Watch -> h.screen = TypedChatController(h.port, h.scope.backgroundScope).also { it.loadHistory() }
                is Step.Leave -> {
                    val chat = h.screen!!
                    when (step.way) {
                        Left.NEW_CHAT -> chat.newChat()
                        // a tap in the drawer opens the other chat over the reply that runs here (BL-24), as a tapped notice does
                        Left.OTHER_CHAT -> assertTrue("$order at ${step.letter}: the other chat opens over the reply", chat.openChat(OTHER_CHAT))
                        Left.BOT -> chat.switchBot(OTHER_CHAT, "")
                    }
                    settle(h, server)
                    // the chat that replaced it on screen is read, and joined
                    if (step.way != Left.NEW_CHAT) answerRows(all = true)
                }
                is Step.OpenedAgain -> {
                    val chat = h.screen!!
                    // the drawer or a tapped notice opens the chat over what runs elsewhere; a switch back opens it as a switch does
                    if (step.way == Left.BOT) chat.switchBot(THE_CHAT, "") else assertTrue("$order at ${step.letter}: the chat opens again", chat.openChat(THE_CHAT))
                    settle(h, server)
                    // the open's answer, its follower's join, and whatever that asks next
                    answerRows(all = true)
                }
            }
            settle(h, server)
            val chat = h.screen!!
            afterStep(chat, step, order)
        }
        // whatever is still asked when the steps are over is answered after everything, and a turn the order left
        // (the second message's, sent as the first's ended on screen) streams its rest and ends: the end is the server's
        repeat(3) {
            answerRows(all = true)
            h.pending("prompt.submit").forEach { h.answer(it, server.admission(it)) }
            settle(h, server)
            server.finishTurn().forEach(h.transport::frame)
            settle(h, server)
        }
        repeat(3) { answerRows(all = true) }
    }


    private suspend fun check(order: Order, h: Harness, turns: List<TypedChatTurn>, expected: List<Pair<String, String>>, wire: (List<String>) -> String?, extra: ((List<TypedChatTurn>) -> String?)? = null) {
        val problems = mutableListOf<String>()
        if (turns.map { it.prompt to it.reply } != expected) problems += "turns ${turns.map { it.prompt to it.reply }}"
        turns.filter { it.status == TypedChatTurn.Status.Sending }.takeIf { it.isNotEmpty() }?.let { problems += "still sending ${it.map { t -> t.prompt }}" }
        turns.filter { it.status == TypedChatTurn.Status.Interrupted }.takeIf { it.isNotEmpty() }?.let { problems += "interrupted ${it.map { t -> t.prompt }}" }
        turns.filter { it.prompt.isBlank() }.takeIf { it.isNotEmpty() }?.let { problems += "without a prompt: ${it.size}" }
        if (h.outbox.all().isNotEmpty()) problems += "outbox ${h.outbox.all().map { "${it.id.take(4)}:${it.state}" }}; submits ${h.frames("prompt.submit").map { submissionOf(it)?.take(4) }}"
        wire(h.frames("prompt.submit"))?.let { problems += it }
        extra?.invoke(turns)?.let { problems += it }
        if (problems.isNotEmpty()) fail("$order: ${problems.joinToString("; ")}")
    }

    /** One submit of the one message of the scenario. */
    private val oneSubmit: (List<String>) -> String? = { frames -> if (frames.size == 1) null else "submits ${frames.size}" }

    /** The submit of the scenario's message went again under its id, and nothing else went: the id is on every frame, and at least one went. */
    private fun goesAgain(id: String): (List<String>) -> String? = { frames ->
        val ids = frames.map { submissionOf(it) ?: id }
        if (ids.isNotEmpty() && ids.all { it == id }) null else "submits $ids"
    }

    /** The orders of [items]. */
    private fun permutations(items: List<Step>): List<List<Step>> =
        if (items.size <= 1) listOf(items) else items.indices.flatMap { i -> permutations(items.filterIndexed { j, _ -> j != i }).map { listOf(items[i]) + it } }

    /**
     * [happens] in every gap around [events], in every order: each in a gap of its own, or several in one. The events
     * themselves keep their order.
     */
    private fun ordersWith(events: List<Step>, vararg happens: Step): List<List<Step>> {
        val out = mutableListOf<List<Step>>()
        fun build(order: List<Step>, gaps: List<Int>): List<Step> {
            val steps = mutableListOf<Step>()
            for (gap in 0..events.size) {
                order.indices.filter { gaps[it] == gap }.forEach { steps += order[it] }
                if (gap < events.size) steps += events[gap]
            }
            return steps
        }
        for (order in permutations(happens.toList())) {
            val gaps = IntArray(happens.size)
            fun at(i: Int) {
                if (i == happens.size) {
                    out += build(order, gaps.toList())
                    return
                }
                for (gap in 0..events.size) {
                    gaps[i] = gap
                    at(i + 1)
                }
            }
            at(0)
        }
        return out.distinct()
    }

    /**
     * [count] orders of [steps] that keep every order in [keeps], drawn with [seed] from the whole space: where that is
     * too many to run every order of it. The seed is in the name of every order drawn, so it is in a failure's message.
     */
    private fun randomOrders(scenario: String, seed: Long, count: Int, steps: List<Step>, keeps: List<Pair<Step, Step>>): List<Order> {
        val before = HashMap<Step, MutableSet<Step>>()
        keeps.forEach { (a, b) -> before.getOrPut(b) { mutableSetOf() } += a }
        val random = Random(seed)
        return List(count) {
            val left = steps.toMutableList()
            val order = ArrayList<Step>(steps.size)
            while (left.isNotEmpty()) {
                val ready = left.filter { next -> before[next].orEmpty().none { asked -> left.any { it === asked } } }
                val pick = ready[random.nextInt(ready.size)]
                left.remove(pick)
                order += pick
            }
            Order("$scenario seed=$seed", order)
        }
    }

    /**
     * The chat is opened as [server] holds it, and the re-attach's question about it left pending for its step (J):
     * the chat's own question (the one without `defer_history`) is answered, and the screen shows the chat's first turn.
     */
    private suspend fun TestScope.openChat(h: Harness, server: ChatServer, first: Pair<String, String> = "Hi" to "Hello"): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        settle()
        h.held = h.pending("session.resume").first { it.contains("defer_history") }.let { request -> Json.parseToJsonElement(request).jsonObject.getValue("id").jsonPrimitive.content }
        h.pending("session.resume").firstOrNull()?.let { h.answer(it, server.resume()) }
        repeat(8) { settle(h, server) }
        assertTrue("the chat's turn is on the screen", controller.state.value.turns.firstOrNull()?.let { it.prompt to it.reply } == first)
        return controller
    }

    /** The draft [text] goes. */
    private fun TestScope.send(controller: TypedChatController, text: String) {
        controller.edit(text)
        controller.send()
        settle()
    }

    private fun entry(id: String, state: OutboundMessage.State, created: Long) =
        OutboundMessage(id = id, chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "Hi", shown = "Hi", state = state, created = created)

    /** Runs every order; the failures, each naming its order. */
    private suspend fun TestScope.runOrders(
        orders: List<Order>,
        server: () -> ChatServer,
        expected: List<Pair<String, String>>,
        ids: Boolean,
        wire: (List<String>) -> String?,
        setup: suspend (Harness, ChatServer) -> TypedChatController,
        extra: ((Harness, List<TypedChatTurn>) -> String?)? = null,
        give: ((TypedChatController) -> Unit)? = null,
        afterStep: (TypedChatController, Step, Order) -> Unit = { _, _, _ -> },
    ): List<String> {
        val failed = ArrayList<String>()
        for (order in orders) {
            val h = Harness(this, ids = ids)
            h.start()
            try {
                val chat = server()
                h.screen = setup(h, chat)
                run(h, chat, order, give?.let { { it(h.screen!!) } }, afterStep)
                check(order, h, h.screen!!.state.value.turns, expected, wire, extra?.let { { turns -> it(h, turns) } })
            } catch (failure: AssertionError) {
                failed += failure.message!!
            } catch (failure: Exception) {
                failed += "$order: ${failure.javaClass.simpleName}: ${failure.message}"
            } catch (failure: Throwable) {
                failed += "$order: ${failure.javaClass.simpleName}: ${failure.message}"
            } finally {
                h.stop()
            }
        }
        return failed
    }

    private suspend fun TestScope.everyOrder(
        orders: List<Order>,
        server: () -> ChatServer,
        expected: List<Pair<String, String>>,
        ids: Boolean,
        wire: (List<String>) -> String?,
        setup: suspend (Harness, ChatServer) -> TypedChatController,
    ) {
        val failed = runOrders(orders, server, expected, ids, wire, setup)
        assertTrue("${failed.size} of ${orders.size} orders failed:\n" + failed.joinToString("\n"), failed.isEmpty())
    }

    // ── Hermes 1.0.8, the wire of ids ───────────────────────────────────

    /** Every message says what the chat's last turn said; the first reply comes in two pieces, the second's in two others. */
    private val firstReply = listOf("Hi ", "there")
    private val secondReply = listOf("Second ", "reply")
    private val twoTurns = listOf("Hi" to "Hello", "Hi" to "Hi there")
    private val threeTurns = twoTurns + ("Hi" to "Second reply")

    /** The turn of one message in every order the server allows, with the answer, the re-attach's answer and the rows' answers in every gap. */
    private fun everyOrderOf(turn: List<Step>, name: String): List<Order> =
        ordersWith(turn, Step.Answer(), Step.Reattach(), Step.Rows()).map { Order(name, it) }

    @Test
    fun `a first send, in every order Hermes allows`() = runTest {
        val orders = (1..3).flatMap { everyOrderOf(turnSteps(it), "first send") }
        assertTrue("${orders.size} orders", orders.size == 1_512)
        everyOrder(orders, { Hermes(listOf(firstReply), "Hi" to "Hello") }, twoTurns, ids = true, wire = oneSubmit) { h, server ->
            openChat(h, server).also { send(it, "Hi") }
        }
    }

    @Test
    fun `a first send behind a turn of another device's, in every order Hermes allows`() = runTest {
        // the other device's message was admitted before the phone's, so the phone's waits behind its turn
        val orders = (1..3).flatMap { everyOrderOf(listOf(Step.OtherStarts(), Step.OtherComplete()) + turnSteps(it), "behind another device's") }
        assertTrue("${orders.size} orders", orders.size == 2_970)
        everyOrder(orders, { Hermes(listOf(firstReply), "Hi" to "Hello", other = "From the Mac") }, listOf("Hi" to "Hello", "From the Mac" to "Looking", "Hi" to "Hi there"), ids = true, wire = oneSubmit) { h, server ->
            openChat(h, server).also { send(it, "Hi") }
        }
    }

    @Test
    fun `a repeat after a restart, in every order Hermes allows`() = runTest {
        // a run before: the message left the phone, and the app stopped before any answer. Hermes has no word of it: it
        // is in no row and in no list of `pending`, so it goes again under its id, once
        val orders = (1..3).flatMap { everyOrderOf(turnSteps(it), "repeat after a restart") }
        everyOrder(orders, { Hermes(listOf(firstReply), "Hi" to "Hello") }, twoTurns, ids = true, wire = goesAgain("sub-1")) { h, server ->
            h.outbox.put(entry("sub-1", OutboundMessage.State.Sent, 1L))
            openChat(h, server).also { controller ->
                assertTrue("the message that was kept goes again under its id", h.frames("prompt.submit").isNotEmpty())
                controller
            }
        }
    }

    @Test
    fun `a message Hermes holds is not sent again after a restart, in every order Hermes allows`() = runTest {
        // the same run before, and Hermes lists the message as waiting: its turn is shown from the server's word, its
        // entry leaves the outbox, and nothing goes out for it again
        val orders = (1..3).flatMap { everyOrderOf(turnSteps(it), "held after a restart") }
        everyOrder(orders, { Hermes(listOf(firstReply), "Hi" to "Hello", waiting = listOf(Triple("sub-1", "Hi", "queued"))) }, twoTurns, ids = true, wire = { frames -> if (frames.isEmpty()) null else "submits ${frames.size}" }) { h, server ->
            h.outbox.put(entry("sub-1", OutboundMessage.State.Sent, 1L))
            openChat(h, server).also { settle(h, server) }
        }
    }

    @Test
    fun `a second message waiting behind the first, in orders drawn from every order Hermes allows`() = runTest {
        // The second is typed while the first's reply runs, and goes when that turn ended on screen: its turn cannot
        // start before. Left out of the run: every order of the whole space (several tens of thousands)
        val one = turn()
        val two = turn()
        val orders = randomOrders("second message", 6_1102L, 1_200, one.all + two.all + answers(2), one.keeps + two.keeps + (one.complete to two.start))
        everyOrder(orders, { Hermes(listOf(firstReply, secondReply), "Hi" to "Hello") }, threeTurns, ids = true, wire = { frames ->
            val ids = frames.map { submissionOf(it) }
            if (ids.size == 2 && ids[0] != ids[1]) null else "submits $ids"
        }) { h, server ->
            openChat(h, server).also { send(it, "Hi"); send(it, "Hi") }
        }
    }

    @Test
    fun `a restart with one message Sent and one Waiting, both the text of the chat's last turn`() = runTest {
        // The app stopped after the first left and before its answer, the second waiting behind it. As the phone comes
        // back, Hermes holds the first still (waiting; started with no row yet; streaming with its row filed) or ran it
        // already; the second goes when the first's turn ends on screen. Hermes had each message once and in order in
        // every run: the screen must show exactly that. Left out of the run: every order of the whole space
        val one = turn()
        val two = turn()
        val keeps = one.keeps + two.keeps + (one.complete to two.start)
        val wire: (List<String>) -> String? = { frames ->
            val ids = frames.map { submissionOf(it) }
            if (ids.isNotEmpty() && ids.all { it == "sub-1" || it == "sub-2" } && ids.count { it == "sub-2" } == 1) null else "submits $ids"
        }
        val started = listOf(Triple("sub-1", "Hi", "started"))
        val finds = listOf(
            "waiting" to { Hermes(listOf(firstReply, secondReply), "Hi" to "Hello", waiting = listOf(Triple("sub-1", "Hi", "queued"))) },
            "started with no row" to { Hermes(listOf(firstReply, secondReply), "Hi" to "Hello", waiting = started) },
            "streaming, its row filed" to { Hermes(listOf(firstReply, secondReply), "Hi" to "Hello", waiting = started).also { it.streamed(1, rowFiled = true) } },
            "ran" to { Hermes(listOf(firstReply, secondReply), "Hi" to "Hello", ran = listOf(Triple("sub-1", "Hi", "Hi there"))) },
        )
        // what of the first's turn did not run yet when the phone came back
        val left = listOf(one.all, one.all.drop(1), one.all.drop(3), emptyList())
        val failed = ArrayList<String>()
        finds.forEachIndexed { index, (found, make) ->
            val orders = randomOrders("the chat as the restart finds it: $found", 6_1103L + index, 500, left[index] + two.all + answers(2), keeps)
            // the second message is the first the server answers: the first reply is its
            failed += runOrders(orders, make, if (found == "ran") twoTurns + ("Hi" to "Hi there") else threeTurns, ids = true, wire = wire, setup = { h, server ->
                h.outbox.put(entry("sub-1", OutboundMessage.State.Sent, 1L))
                h.outbox.put(entry("sub-2", OutboundMessage.State.Waiting, 2L))
                openChat(h, server)
            })
        }
        assertTrue("${failed.size} orders failed:\n" + failed.joinToString("\n"), failed.isEmpty())
    }

    /** The answers to the submits of [messages] messages, the re-attach's and the rows': the free steps of a drawn order. */
    private fun answers(messages: Int): List<Step> = List(messages) { Step.Answer() } + listOf(Step.Reattach(), Step.Rows())

    // ── left and back: the chat left while its turn ran, and on screen again ──

    /** The chat opened as [openChat] does and joined: the follower's question about it is answered too, so the chat is followed whole before the scenario. */
    private suspend fun TestScope.openJoined(h: Harness, server: ChatServer): TypedChatController {
        val controller = openChat(h, server)
        h.pending("session.resume", withHeld = true).forEach { h.answer(it, server.resume(omit = it.contains("\"omit_messages\":true"))) }
        h.held = null
        repeat(4) { settle(h, server) }
        return controller
    }

    /**
     * The chat is left while the turn of its message runs, and is on screen again later: by New chat, by another chat
     * opened over the reply, or by a switch of bot; and back by a tapped notice, or by the switch. The leave comes at
     * any point after the submit (before its answer too), the return at any later point, and the turn's events and the
     * answers in every order around both; half the runs have the bot's question, answered after the return. In a
     * stored chat, and in the chat the message starts. At the end: the turn once with its whole reply, nothing Sending,
     * one submit; with a question, one card answered once, the answer once on the wire; and from the leave to the return
     * nothing of the chat on the screen that replaced it.
     *
     * Before, New chat cancelled the send's flow, whose end cleared the channel but left the port naming the turn the
     * phone's own: on the way back the join found the router following that turn already and joined nothing, and from
     * then on every piece and the end went to a channel that was gone, and no rows were read at the end.
     */
    @Test
    fun `left and back, in orders drawn from every order Hermes allows`() = runTest {
        val one = turn()
        val ask = Step.Ask()
        val give = Step.Give()
        val failed = ArrayList<String>()
        var count = 0
        for (fresh in listOf(false, true)) for (way in Left.values()) for (asked in listOf(false, true)) {
            val name = "left and back, ${if (fresh) "the chat the message started" else "a stored chat"}, by ${way.word}${if (asked) ", a question answered after the return" else ""}"
            val leave = Step.Leave(way)
            val back = Step.OpenedAgain(way)
            val steps = one.all + listOf(Step.Answer(), Step.Rows(), leave, back) + if (asked) listOf(ask, give) else emptyList()
            val keeps = one.keeps + listOfNotNull(
                // the return after the leave
                leave to back,
                // the question is asked in the running turn, and answered once the chat is on screen again, before the turn ends
                one.start to ask, ask to one.complete, back to give, ask to give, give to one.complete,
            )
            val drawn = randomOrders(name, 6_1201L + way.ordinal * 2 + (if (asked) 1 else 0) + (if (fresh) 10 else 0), 300, steps, keeps)
            // the person answers a card that is up: the turn is named once the server answered the question its start asked,
            // and a step that answers comes between the start and the answer
            val orders = if (!asked) drawn else drawn.filter { order ->
                val started = order.steps.indexOf(one.start)
                order.steps.subList(started, order.steps.indexOf(give)).any { it is Step.Rows || it is Step.OpenedAgain }
            }
            count += orders.size
            failed += runOrders(orders, { Hermes(listOf(firstReply), if (fresh) null else "Hi" to "Hello") }, if (fresh) listOf("Hi" to "Hi there") else twoTurns, ids = true, wire = oneSubmit,
                extra = { h, turns ->
                    if (!asked) null else listOfNotNull(
                        "cards ${turns.count { it.question != null }}".takeIf { turns.count { it.question != null } != 1 },
                        "the card's answer ${turns.last().question?.answer}".takeIf { turns.last().question?.answer != "Blue" },
                        "answers on the wire ${h.answersOf("srq-91").size}".takeIf { h.answersOf("srq-91").size != 1 },
                    ).joinToString("; ").takeIf { it.isNotEmpty() }
                },
                give = { it.answerQuestion("Blue") },
                afterStep = { chat, step, order ->
                    val at = order.steps.indexOf(step)
                    val left = order.steps.indexOfFirst { it is Step.Leave }
                    val back = order.steps.indexOfFirst { it is Step.OpenedAgain }
                    val onTheChat = at < left || at >= back
                    when (step) {
                        // the card comes with the turn's naming: a question asked while the start is still asked about waits behind it
                        is Step.Ask -> if (onTheChat && chat.state.value.runningTurnId != null) assertTrue("$order at Q: the card is up", chat.state.value.turns.lastOrNull()?.question?.question == "Which colour?")
                        is Step.Give -> assertTrue("$order at L: the answer is delivered: the card shows it", chat.state.value.turns.lastOrNull()?.question?.answer == "Blue")
                        // on the chat, the turn running, the question asked and not yet answered: the card is up
                        else -> if (asked && onTheChat && at > order.steps.indexOf(ask) && at < order.steps.indexOf(give) && chat.state.value.runningTurnId != null) {
                            assertTrue("$order at ${step.letter}: the card is up", chat.state.value.turns.lastOrNull()?.question?.question == "Which colour?")
                        }
                    }
                    // from the leave to the return, the screen is another chat's: nothing of the one left may land on it
                    if (at >= left && at < back) assertTrue("$order at ${step.letter}: something of the chat left is on the screen that replaced it: ${chat.state.value.turns.map { it.prompt to it.reply }}", chat.state.value.turns.map { it.prompt to it.reply } == way.other)
                },
                setup = { h, server ->
                    if (fresh) TypedChatController(h.port, h.scope.backgroundScope).also { it.loadHistory(); send(it, "Hi") } else openJoined(h, server).also { send(it, "Hi") }
                })
        }
        assertTrue("$count orders, ${failed.size} failed:\n" + failed.joinToString("\n"), failed.isEmpty())
    }

    // ── BL-11 r7: a question that waited through a lost connection ───────

    /** How the catch-up's replay answers as the socket is back again. */
    private enum class Replay(val word: String, val truncated: Boolean, val events: Boolean) {
        /** The events since the watermark, whole. */
        WHOLE("a whole replay", truncated = false, events = true),

        /** The ring no longer holds all of them: truncated, with no event. */
        TRUNCATED("a truncated replay", truncated = true, events = false),

        /** Whole, with nothing to show: the watermark is the newest. */
        NONE("no event to replay", truncated = false, events = false),
    }

    /**
     * BL-11 r7: the phone's own turn, the bot's tool call done and its question up, waits through a lost connection.
     * The socket drops and is up again: the catch-up's replay answers as the ring holds it, then the re-attach's answers
     * come (without the rows when the replay was whole, the transcript otherwise), the open request listed in each;
     * the person answers, the bot writes on, the turn ends. Whatever the order: one turn, with its tool and its one
     * card answered; the answer on the wire once; the reply once. In a stored chat, and in the new chat the message
     * started (which the re-attach names as the open chat for the first time, and the screen's follower then joins).
     */
    @Test
    fun `a question that waited through a lost connection, in every order Hermes allows`() = runTest {
        val events = listOf<Step>(Step.Give(), Step.Piece(0), Step.Piece(1), Step.FileReply(), Step.Complete())
        val failed = ArrayList<String>()
        var count = 0
        for (fresh in listOf(false, true)) {
            val name = if (fresh) "the new chat" else "the stored chat"
            // the message's turn as the phone follows it from its start: answered, started, its rows read, its user's row
            // filed, the tool, the question. Before it, in a stored chat, the follower's join. The socket drops, and is
            // back at once
            val prefix = listOf<Step>(Step.Answer(), Step.Start(), Step.Rows(), Step.FileUser(), Step.ToolCall(), Step.Ask(), Step.Drop())
            val open: List<Step> = if (fresh) emptyList() else listOf(Step.Reattach())
            for (replay in Replay.values()) {
                val orders = ordersWith(events, Step.Reattach(), Step.Return(), Step.Rows())
                    .map { Order("a question through a lost connection, $name, ${replay.word}", open + prefix + Step.Back(replay) + it) }
                count += orders.size
                failed += runOrders(orders, { Hermes(listOf(firstReply), if (fresh) null else "Hi" to "Hello", session = if (fresh) "rt-9" to "stored-9" else "rt-1" to "stored-1") }, if (fresh) listOf("Hi" to "Hi there") else twoTurns, ids = true, wire = oneSubmit,
                    extra = { h, turns ->
                        val turn = turns.last()
                        listOfNotNull(
                            "tools on the turn ${turn.tools.size}".takeIf { turn.tools.size != 1 },
                            "cards ${turns.count { it.question != null }}".takeIf { turns.count { it.question != null } != 1 },
                            "the card's answer ${turn.question?.answer}".takeIf { turn.question?.answer != "Blue" },
                            "answers on the wire ${h.answersOf("srq-91").size}".takeIf { h.answersOf("srq-91").size != 1 },
                        ).joinToString("; ").takeIf { it.isNotEmpty() }
                    },
                    give = { it.answerQuestion("Blue") },
                    afterStep = { chat, step, order ->
                        when (step) {
                            is Step.Ask -> assertTrue("$order at Q: the card is up", chat.state.value.turns.last().question?.question == "Which colour?")
                            is Step.Give -> assertTrue("$order at L: the answer is delivered: the card shows it", chat.state.value.turns.last().question?.answer == "Blue")
                            else -> Unit
                        }
                    },
                    setup = { h, server ->
                        if (fresh) TypedChatController(h.port, h.scope.backgroundScope).also { it.loadHistory(); send(it, "Hi") } else openChat(h, server).also { send(it, "Hi") }
                    })
            }
        }
        assertTrue("$count orders, ${failed.size} failed:\n" + failed.joinToString("\n"), failed.isEmpty())
    }

    // ── the older wire: the scenarios that exist there, as they were ─────

    private val events = listOf<Step>(Step.Start(), Step.Piece(0), Step.Piece(1), Step.Complete())
    private val reply = listOf("Hi ", "there")

    /**
     * The orders of the older wire that wire's screen draws right; the wire of ids runs all the steps. The server's
     * answer to the submit comes before the turn's start, as Hermes sends them (answered at 0.030 s, started at 0.035 s).
     * Behind a turn of another device's, the re-attach's answer comes after that turn started, the phone's message is
     * answered after that turn ended, and the rows are read between that answer and the phone's start: no question of
     * the phone's is waiting when its turn starts. Left out, the older wire tells no turn by its id and never says a
     * message is had: its screen keeps the bubble beside the row of the same message, the bubble sending on.
     */
    private fun answeredFirst(orders: List<Order>, behind: Boolean = false): List<Order> = orders.filter { order ->
        val answered = order.steps.indexOfFirst { it is Step.Answer }
        val started = order.steps.indexOfFirst { it is Step.Start }
        if (answered !in 0 until started) return@filter false
        if (!behind) return@filter true
        val otherStarted = order.steps.indexOfFirst { it is Step.OtherStarts }
        val otherEnded = order.steps.indexOfFirst { it is Step.OtherComplete }
        val reattached = order.steps.indexOfFirst { it is Step.Reattach }
        val rowsRead = order.steps.indexOfFirst { it is Step.Rows && order.steps.indexOf(it) in (answered + 1) until started }
        reattached > otherStarted && answered > otherEnded && rowsRead > answered
    }

    @Test
    fun `a first send, in every order, on the older wire`() = runTest {
        val orders = answeredFirst(ordersWith(events, Step.Answer(), Step.Reattach(), Step.Rows()).map { Order("first send", it) })
        assertTrue("${orders.size} orders", orders.size == 42)
        everyOrder(orders, { OlderWire(listOf(Message("sub-1", "Hi", reply)), "Hi" to "Hello") }, twoTurns, ids = false, wire = oneSubmit) { h, server ->
            openChat(h, server).also { send(it, "Hi") }
        }
    }

    @Test
    fun `a first send behind a turn of another device's, in every order, on the older wire`() = runTest {
        // the answer after the other device's start (never before it: the phone's prompt waits for its turn)
        val all = ordersWith(listOf(Step.OtherStarts(), Step.OtherComplete()) + events, Step.Reattach(), Step.Rows())
            .flatMap { order -> (1..order.size).map { at -> order.take(at) + Step.Answer() + order.drop(at) } }
        val orders = answeredFirst(all.map { Order("behind another device's", it) }, behind = true)
        assertTrue("${orders.size} orders", orders.size == 8)
        everyOrder(orders, { OlderWire(listOf(Message("sub-1", "Hi", reply)), "Hi" to "Hello") }, listOf("Hi" to "Hello", "From the Mac" to "Looking", "Hi" to "Hi there"), ids = false, wire = oneSubmit) { h, server ->
            openChat(h, server).also { send(it, "Hi") }
        }
    }

    @Test
    fun `a second message after the first, in every order, on the older wire`() = runTest {
        // the first message's turn, answered and complete, before the re-attach's answer and everything else; then the
        // second goes, as a message of its own. (Nothing goes again under an id there, so a repeat is no scenario of that wire)
        val orders = answeredFirst(ordersWith(events, Step.Answer(), Step.Reattach(), Step.Rows()).map { Order("second message", it) })
        assertTrue("${orders.size} orders", orders.size == 42)
        everyOrder(orders, { OlderWire(listOf(Message("sub-1", "Hi", reply), Message("sub-2", "second", secondReply)), "Hi" to "Hello") }, listOf("Hi" to "Hello", "Hi" to "Hi there", "second" to "Second reply"), ids = false, wire = { frames -> if (frames.size == 2) null else "submits ${frames.size}" }) { h, server ->
            openChat(h, server).also { controller ->
                send(controller, "Hi")
                // the first message's turn, answered and complete, before the re-attach's answer and everything else
                h.screen = controller
                run(h, server, Order("first message", listOf(Step.Answer()) + events))
                send(controller, "second")
            }
        }
    }
}

/** Answers the newest request of [method], as the server would. */
private fun ScriptedTransport.answerLatest(method: String, result: String) {
    val wire = sent.last { it.contains("\"$method\"") }
    frame(TestFrames.respondTo(wire, result))
}

/** The scenario's chat, as the server names it: the stored chat the screen opened, or the one its message starts. */
private const val THE_CHAT = "stored-1"

/** Another chat of the bot's, opened in between ([GatewayChatOrderTest.Step.Leave]): its stored id, its runtime id, its one turn's rows, and that turn as the screen shows it. */
private const val OTHER_CHAT = "stored-2"
private const val OTHER_RUNTIME = "rt-2"
private val OTHER_ROWS = listOf("user" to "Other", "assistant" to "Over")
private val OTHER_SCREEN = listOf("Other" to "Over")

/** The id of the message a submit [frame] carries, on a wire of ids; null on the older wire. */
private fun submissionOf(frame: String): String? =
    Json.parseToJsonElement(frame).jsonObject["params"]?.jsonObject?.get("submission_id")?.jsonPrimitive?.content

/** The text a submit [frame] carries. */
private fun textOf(frame: String): String =
    Json.parseToJsonElement(frame).jsonObject.getValue("params").jsonObject.getValue("text").jsonPrimitive.content

