package com.karga.android.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** A running turn records where tools and steers happened, so the screen shows them in order (V, 2026-11-25). */
class TurnTimelineTest {
    @Test
    fun `text, then a tool, then two steers, then more text keep their order`() {
        var s = TypedChatState(turns = listOf(TypedChatTurn(prompt = "build it")))
        s = s.apply(TypedChatUpdate.Delta("Checking the build. "))
        s = s.apply(TypedChatUpdate.ToolStarted(ToolCall(kind = ToolCall.Kind.Terminal, title = "Shell", target = "./gradlew", running = true, id = "t1")))
        s = s.steered("no dont build").steered("no")
        s = s.apply(TypedChatUpdate.Delta("Stopping."))
        val turn = s.turns.last()
        assertEquals(
            listOf(TurnMark(20, toolId = "t1"), TurnMark(20, steer = 0), TurnMark(20, steer = 1)),
            turn.timeline,
        )
        assertEquals("Stopping.", turn.reply.substring(turn.timeline.last().at))
    }

    @Test
    fun `a tool still running when the turn ends is stopped, not spinning on`() {
        var s = TypedChatState(turns = listOf(TypedChatTurn(prompt = "find it")))
        s = s.apply(TypedChatUpdate.ToolStarted(ToolCall(kind = ToolCall.Kind.Terminal, title = "Shell", target = "find", running = true, id = "t1")))
        val interrupted = s.streamEnded().turns.last().tools.single()
        assertEquals(false, interrupted.running)
        assertEquals(true, interrupted.stopped)
        val done = s.apply(TypedChatUpdate.ToolFinished("t1", ToolDetail("Shell", "", "shell", "find", "ok"))).apply(TypedChatUpdate.Complete).turns.last().tools.single()
        assertEquals(false, done.stopped)
    }
}
