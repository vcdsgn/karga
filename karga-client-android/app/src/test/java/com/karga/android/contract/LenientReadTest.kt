package com.karga.android.contract

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import com.karga.android.contract.generated.ApprovalChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BL-41: the models are cut from Hermes 1.1.0's contract and read both wires (the legacy `methods` and the canonical
 * one), and a reply that holds a part the app cannot read costs that part alone ([GatewayWire]'s lenient read). The
 * frames the phone sends are unchanged by it.
 */
class LenientReadTest {

    private fun response(result: String): GatewayFrame.Response =
        GatewayWire.decode("""{"jsonrpc":"2.0","id":1,"result":$result}""") as GatewayFrame.Response

    private fun params(wire: String) = GatewayJson.parseToJsonElement(wire).jsonObject.getValue("params").jsonObject

    @Test
    fun `a session list with one bad row keeps the others`() {
        val listed = Gateway.decodeSessionList(response("""{"sessions":[{"id":"one","title":"First"},{"id":7},{"id":"two"}]}"""))
        assertEquals(listOf("one", "two"), listed.sessions.map { it.id })
        assertEquals("First", listed.sessions.first().title)
    }

    /** An entry with a list of its own that none of reads is the part that cannot be read: the entry goes, its neighbours stay. */
    @Test
    fun `a resume answer with one prompt whose own list cannot be read keeps the other prompts`() {
        val (resumed, _) = Gateway.decodeSessionResume(
            response(
                """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"messages":[],""" +
                    """"prompts":[{"prompt_id":"p1","kind":"approval","execution_generation":1,"choices":["a","b"]},""" +
                    """{"prompt_id":"p2","kind":"approval","execution_generation":1,"choices":[7]}]}""",
            ),
        )
        assertEquals(listOf("p1"), resumed.prompts?.map { it.promptId })
    }

    @Test
    fun `a session list with only bad rows throws`() {
        try {
            Gateway.decodeSessionList(response("""{"sessions":[{"id":7},{"title":"no id"}]}"""))
            fail("a list that could not be read must not look like an empty one")
        } catch (unreadable: kotlinx.serialization.SerializationException) {
            // the first error, as the plain decode would have thrown it
        }
    }

    @Test
    fun `a session list that lacks its list is empty`() {
        assertTrue(Gateway.decodeSessionList(response("""{"scope":"live"}""")).sessions.isEmpty())
    }

    @Test
    fun `a resume answer with one unreadable optional part keeps its rows`() {
        val lines = CopyOnWriteArrayList<String>()
        val before = onLenientRead
        onLenientRead = lines::add
        try {
            val (resumed, ids) = Gateway.decodeSessionResume(
                response(
                    """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":2,"running":false,""" +
                        """"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"}],""" +
                        """"info":{"model":"m","provider":"p"},"todo_state":"not a todo state","pending":"not a list either"}""",
                ),
            )
            assertEquals(listOf("Hi", "Hello"), resumed.messages.map { it.text })
            assertEquals("the part that cannot be read is left out, not guessed", null, resumed.todoState)
            assertEquals("nothing is said of ids on a wire whose answer has no list of them", false, ids.listed)
            assertEquals("one line per salvage", 1, lines.size)
            val line = lines.single()
            assertTrue("names the model and the keys: $line", line.contains("SessionResumeResult") && line.contains("todo_state") && line.contains("pending"))
            assertTrue("never a value: $line", !line.contains("not a todo state") && !line.contains("not a list either"))
        } finally {
            onLenientRead = before
        }
    }

    /** A list the model says nothing of (nullable: null is "not said") is left out as that when none of its entries reads. */
    @Test
    fun `a nullable list none of whose entries reads is not said`() {
        val (resumed, ids) = Gateway.decodeSessionResume(
            response(
                """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"running":false,"messages":[],""" +
                    """"pending":[{"admission_id":"adm-1","status":"queued","input_id":"6f1c2a34","text":"Hi","execution_generation":1,"steering":false}]}""",
            ),
        )
        assertNull("the model's list of admissions is not said", resumed.pending)
        assertEquals("the hand reader of pending reads the admission as it came", true, ids.listed)
    }

    /**
     * The canonical answer of `prompt.submit` is a union (CanonicalSubmitResult: the admission's status, or the reply
     * that a stop phrase ended a voice chat). The model reads it as one object with the legacy answer: a field of
     * either, and `status` as the word it knows.
     */
    @Test
    fun `a prompt submit answer as the canonical wire words it is read`() {
        val started = Gateway.decodeAdmission(
            response(
                """{"admission_id":"adm-1","ref":{"profile_id":"default","session_id":"rt-1"},"sequence":7,"status":"started",""" +
                    """"outcome":null,"authority_epoch":1,"execution_generation":1}""",
            ),
        )
        assertEquals("started", started.word)
        assertNull("a word the status does not know is left out, as before", started.result.status)
        assertEquals("adm-1", started.result.admissionId)
        assertEquals(7L, started.result.sequence)
        assertEquals(1L, started.result.authorityEpoch)
        assertEquals("rt-1", started.result.ref?.sessionId)

        val stopped = Gateway.decodeAdmission(response("""{"voice_stopped":true}"""))
        assertEquals(null, stopped.word)
        assertEquals(true, stopped.result.voiceStopped)
    }

    /** An approval of a kind, an effect and a boundary a later Hermes declares: the card reads without them. */
    @Test
    fun `an approval of a kind this contract does not know reads its command, description and choices`() {
        val frame = GatewayWire.decode(
            """{"jsonrpc":"2.0","id":"srq-approval0001","method":"approval","params":{"request_id":"apr-1","session_id":"s1",""" +
                """"command":"rm -rf build","description":"Remove the build folder","choices":["once","deny"],"kind":"something_new",""" +
                """"effect":{"action":"teleport"},"boundary":{"host":"example.ts.net"}}}""",
        )
        val said = Gateway.decodeApproval(frame as GatewayFrame.ServerRequest)
        assertEquals("rm -rf build", said.command)
        assertEquals("Remove the build folder", said.description)
        assertEquals(listOf(ApprovalChoice.ONCE, ApprovalChoice.DENY), said.choices)
        assertNull(said.kind)
        assertNull(said.effect)
        assertNull(said.boundary)
    }

    /** Hermes 1.0's answer to `session.interrupt` (CanonicalInterruptResult) has no `status`; it must still be read. */
    @Test
    fun `a canonical session interrupt answer decodes`() {
        val interrupted = Gateway.decodeSessionInterrupt(
            response(
                """{"ref":{"session_id":"rt-1","profile_id":"default"},"instance_id":"inst-1","authority_epoch":1,""" +
                    """"revision":2,"execution_generation":3,"execution_state":"idle"}""",
            ),
        )
        assertNull("the older wire's word is not said on this one", interrupted.status)
    }

    @Test
    fun `a prompt submit carries exactly its keys on both wires`() {
        // the older wire's contract refuses a key it does not know
        assertEquals(setOf("session_id", "text"), params(Gateway.promptSubmit(3, "s1", "hello")).keys)
        // a session authority: the phone's own submission id
        assertEquals(setOf("session_id", "text", "submission_id"), params(Gateway.promptSubmit(3, "s1", "hello", submissionId = "6f1c2a34")).keys)
        // and the message's pictures, as {path, mime}
        val pictured = params(
            Gateway.promptSubmit(
                3, "s1", "hello", submissionId = "6f1c2a34",
                attachments = listOf(Gateway.Attachment("/home/user/cache/images/upload-1.jpg", "image/jpeg")),
            ),
        )
        assertEquals(setOf("session_id", "text", "submission_id", "attachments"), pictured.keys)
        // as before the cut from 1.1.0, in other words in the same order of keys
        assertEquals(
            GatewayJson.parseToJsonElement("""[{"path":"/home/user/cache/images/upload-1.jpg","mime":"image/jpeg"}]"""),
            pictured.getValue("attachments"),
        )
        assertEquals("6f1c2a34", (pictured.getValue("submission_id") as JsonPrimitive).content)
    }

    @Test
    fun `an empty list of pictures is never sent`() {
        val wire = params(Gateway.promptSubmit(3, "s1", "hello", submissionId = "6f1c2a34", attachments = emptyList()))
        assertTrue("Hermes refuses an empty list: a message without pictures carries no key", "attachments" !in wire)
    }

    @Test
    fun `events since carries its keys, and the epoch only when asked for`() {
        assertEquals(setOf("session_id", "last_seen"), params(Gateway.eventsSince(10, "s1", 42)).keys)
        assertEquals(setOf("session_id", "last_seen", "replay_epoch"), params(Gateway.eventsSince(10, "s1", 42, "p1")).keys)
        assertEquals(42L, (params(Gateway.eventsSince(10, "s1", 42))["last_seen"] as JsonPrimitive).content.toLong())
    }

    @Test
    fun `an image attach answer is read with its mime on both wires`() {
        val withMime = Gateway.decodeImageAttach(response("""{"attached":true,"path":"/home/user/cache/images/upload-1.jpg","mime":"image/jpeg"}"""))
        assertEquals(Gateway.AttachedImage(true, "/home/user/cache/images/upload-1.jpg", "image/jpeg"), withMime)
        // the older wire's answer says no mime
        assertEquals(Gateway.AttachedImage(true, "/home/user/cache/images/upload-1.jpg", null), Gateway.decodeImageAttach(response("""{"attached":true,"path":"/home/user/cache/images/upload-1.jpg"}""")))
    }

    @Test
    fun `runtime describe is a declared call`() {
        assertEquals("runtime.describe", com.karga.android.contract.generated.GatewayMethods.RUNTIME_DESCRIBE)
        assertEquals("""{"jsonrpc":"2.0","id":5,"method":"runtime.describe"}""", Gateway.runtimeDescribe(5))
    }
}
