package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The chat's reasoning level (K74, V 2026-12-02): Hermes holds it, the phone only knows what Hermes last said. A pick
 * goes out as Hermes' own `/reasoning` (scoped to the chat) and settles on the answer; a pick that got no answer is
 * never sent again, and a read that began before a pick cannot undo it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KargaEffortStateTest {

    /** Hermes as the phone sees it: the chat's level, the picks it answers, and the reads (which may be slow). */
    private class Port : TypedChatPort {
        var level: String? = "medium"
        var fails = false
        val sets = mutableListOf<String>()
        var reads = 0
        var answer: () -> SettingResult = { SettingResult.Taken }
        /** A read waits here when set, and answers the value it saw when it began. */
        var readGate: CompletableDeferred<Unit>? = null
        /** A pick waits here when set, before Hermes answers. */
        var setGate: CompletableDeferred<Unit>? = null

        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun reasoningEffort(): String? {
            reads++
            val seen = level
            readGate?.await()
            return if (fails) null else seen
        }
        override suspend fun setReasoningEffort(effort: String): SettingResult {
            sets += effort
            val result = answer()
            setGate?.await()
            // as Hermes: a taken set is written before it answers, so a read after it sees the new value
            if (result == SettingResult.Taken) level = effort
            return result
        }
    }

    private fun state(port: Port, scope: CoroutineScope) =
        KargaEffortState(scope, TypedChatController(port, scope))

    @Test
    fun `a read sets the level, and a read that brings nothing keeps the last one`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        assertNull(state.wire)
        assertNull("nothing is labelled from a value not yet read", state.level)

        state.read()
        assertEquals("medium", state.wire)
        assertEquals(KargaEffort.Medium, state.level)

        port.level = "xhigh"
        state.read()
        assertEquals("a level the sheet has no segment for is still the chat's", "xhigh", state.wire)
        assertNull(state.level)

        port.fails = true
        state.read()
        assertEquals("xhigh", state.wire)
    }

    /** karga-dev #27: a bot's chats hold their own levels; a switch names nothing of the bot before until this bot's is read. */
    @Test
    fun `another bot on screen blanks the last level, and a pick of the bot before never settles`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        state.read()
        assertEquals("medium", state.wire)

        // a pick on its way belonged to the bot before
        port.setGate = CompletableDeferred()
        state.pick(KargaEffort.High)
        runCurrent()
        assertEquals(KargaEffort.High, state.pending)

        state.anotherChat()
        assertEquals("nothing of the bot before is named", null, state.wire)
        assertNull(state.level)
        assertEquals("and its pick is no longer on its way", null, state.pending)

        port.setGate!!.complete(Unit)
        runCurrent()
        assertEquals("the answer of the bot before does not settle here", null, state.wire)

        port.level = "high"
        state.read()
        assertEquals("high", state.wire)
    }

    @Test
    fun `a pick goes out as Hermes' own word and settles on its answer`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        state.read()

        state.pick(KargaEffort.High)
        runCurrent()
        assertEquals(listOf("high"), port.sets)
        assertEquals(null, state.pending)
        assertEquals("high", state.wire)
        assertEquals(null, state.notice)
    }

    @Test
    fun `a refusal keeps the old level and leaves the sheet a line`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        state.read()
        port.answer = { SettingResult.Refused }

        state.pick(KargaEffort.High)
        runCurrent()
        assertEquals(listOf("high"), port.sets)
        assertEquals(null, state.pending)
        assertEquals("medium", state.wire)
        assertEquals(KargaModelCopy.EFFORT_FAILED, state.notice)
    }

    @Test
    fun `no answer is not replayed, the level is read again and settles on what the server says`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        state.read()
        val readsBefore = port.reads
        port.answer = { SettingResult.Unconfirmed }
        // the frame may have landed after all
        port.level = "high"

        state.pick(KargaEffort.Max)
        runCurrent()
        assertEquals(listOf("max"), port.sets)
        assertEquals("the pick is sent once", 1, port.sets.size)
        assertEquals(null, state.pending)
        assertEquals("the server's value settles it", "high", state.wire)
        assertEquals(KargaModelCopy.EFFORT_FAILED, state.notice)
        assertEquals("read once more after the lost answer", readsBefore + 1, port.reads)
    }

    @Test
    fun `the sheet opening clears its line`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        port.answer = { SettingResult.Refused }
        state.pick(KargaEffort.Low)
        runCurrent()
        assertEquals(KargaModelCopy.EFFORT_FAILED, state.notice)

        state.opened()
        assertEquals(null, state.notice)
    }

    @Test
    fun `a read that began before a pick cannot overwrite the pick's answer`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        port.readGate = CompletableDeferred()
        val slow = async { state.read() }
        runCurrent()
        assertEquals("the read began and waits", 1, port.reads)

        state.pick(KargaEffort.High)
        runCurrent()
        assertEquals("high", state.wire)

        port.readGate!!.complete(Unit) // the slow read answers the value it saw before the pick: medium
        slow.await()
        assertEquals("high", state.wire)
    }

    @Test
    fun `a pick on its way when the chat is left does not settle on the next chat`() = runTest {
        val port = Port()
        val state = state(port, backgroundScope)
        state.read()
        port.setGate = CompletableDeferred()

        state.pick(KargaEffort.High)
        runCurrent()
        assertEquals(KargaEffort.High, state.pending)

        state.left()
        assertEquals(null, state.pending)

        port.setGate!!.complete(Unit)
        runCurrent()
        assertEquals("the answer belongs to the chat that was left", "medium", state.wire)
    }
}
