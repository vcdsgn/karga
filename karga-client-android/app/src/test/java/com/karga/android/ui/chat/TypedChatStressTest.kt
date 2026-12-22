package com.karga.android.ui.chat

import com.karga.android.ui.karga.chat.chatScope
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * BL-06: the chat's state changes on one thread, under stress. Wired as the app is: the controller on the chat's one
 * scope ([chatScope], here a single thread standing for the main one), the port's pieces produced from
 * `Dispatchers.Default`, and the draft edited from that thread while every reply streams. Each round streams [PIECES]
 * pieces; nothing of a reply is lost and no turn is left running. The controller is asked whether each write is on its
 * own thread, as a debug build of the app asks.
 *
 * With the controller on the runtime's `Dispatchers.Default` scope instead, as it was, the same test lost reply text in
 * 19 of 20 rounds, and 18 stayed running for good: an edit made meanwhile overwrote the turn's end.
 *
 * `KARGA_STRESS_REPEAT=N` runs the stress N times inside the one test: a measurement for a hand-off, not the suite's
 * default.
 */
class TypedChatStressTest {
    @Test
    fun `4000 pieces over 20 rounds, with the draft edited meanwhile, lose nothing and leave no turn running`() {
        repeat(System.getenv("KARGA_STRESS_REPEAT")?.toIntOrNull() ?: 1) { stress() }
    }

    private fun stress() = runBlocking {
        val mainThread = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "karga-stress-main").also { mainThread.set(it) } }
        val main = executor.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val runtime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val chat = chatScope(runtime)
        try {
            // as ClientRuntime wires it: the controller on the chat's scope, asked for its own thread at every write
            val controller = TypedChatController(PiecesPort(), chat, onOwnThread = { Thread.currentThread() === mainThread.get() })
            val typing = CoroutineScope(SupervisorJob() + main).launch {
                var edits = 0
                while (isActive) {
                    // a burst of keystrokes, then a moment for the rest of the thread's work
                    repeat(EDITS) { controller.edit("typing ${edits++}") }
                    yield()
                }
            }
            val stuck = ArrayList<Int>()
            for (round in 1..ROUNDS) {
                withContext(main) {
                    controller.edit("prompt $round")
                    controller.send()
                }
                val settled = withTimeoutOrNull(ROUND_WAIT) { controller.state.first { it.turns.size == round && !it.busy } }
                if (settled == null) {
                    stuck += round
                    withContext(main) { controller.stop() }
                    withTimeoutOrNull(ROUND_WAIT) { controller.state.first { !it.busy } }
                }
            }
            typing.cancel()
            typing.join()
            val turns = controller.state.value.turns
            val lost = turns.count { it.reply != REPLY }
            val running = turns.count { it.status == TypedChatTurn.Status.Sending }
            assertTrue(
                "$lost of $ROUNDS rounds lost reply text, ${stuck.size} of $ROUNDS stayed running, $running of ${turns.size} turns still Sending",
                lost == 0 && stuck.isEmpty(),
            )
            assertEquals(ROUNDS, turns.size)
            turns.forEach { assertEquals(TypedChatTurn.Status.Complete, it.status) }
        } finally {
            chat.cancel()
            runtime.cancel()
            Dispatchers.resetMain()
            executor.shutdown()
        }
    }

    /** A port whose reply streams [PIECES] pieces from `Dispatchers.Default`, as the gateway client's events arrive there. */
    private class PiecesPort : TypedChatPort {
        override fun send(text: String) = flow {
            for (piece in 1..PIECES) emit(TypedChatUpdate.Delta("piece $piece "))
            emit(TypedChatUpdate.Complete)
        }.flowOn(Dispatchers.Default)
    }

    private companion object {
        const val PIECES = 4_000
        const val ROUNDS = 20
        const val EDITS = 200
        val REPLY = (1..PIECES).joinToString("") { "piece $it " }
        val ROUND_WAIT = 10.seconds
    }
}
