package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R2-g2D — the sub-agent fold, driven the way the gateway drives it:
 * `subagent.*` events in, delegate-card rows out (events in → UI out).
 * The R2-g2D captures and the live reducer share this fold verbatim.
 */
class SubAgentFoldTest {

    private fun delegate(running: Boolean = true, vararg rows: ToolCall.SubAgentTask) =
        ToolCall(
            id = "d1",
            name = "delegate_task",
            emoji = "⛬",
            title = "Delegate",
            command = "Pairing audit",
            labelPending = "Delegating",
            labelDone = "Delegated",
            status = if (running) ToolStatus.RUNNING else ToolStatus.SUCCESS,
            done = !running,
            startedAtMs = 1_000L,
            subagents = rows.toList(),
        )

    private fun start(goal: String, index: Int, at: Long = 5_000L) =
        SubAgentFold.Event(SubAgentFold.Kind.START, goal = goal, taskIndex = index, startedAtMs = at)

    @Test
    fun `start appends a running row, complete stamps the duration and clears the tool`() {
        var tools = listOf(delegate())

        tools = SubAgentFold.fold(tools, start("Audit the pairing refresh flow", 0))
        tools = SubAgentFold.fold(tools, start("Trace the ClientGone drops", 1))
        val rows = tools.single().subagents
        assertEquals("two live children", 2, rows.size)
        assertTrue(rows.all { it.running && it.durationS == null && it.currentTool == null })
        assertEquals("the start stamp rides for the live rail", 5_000L, rows[0].startedAtMs)

        tools = SubAgentFold.fold(
            tools,
            SubAgentFold.Event(
                SubAgentFold.Kind.COMPLETE,
                goal = "Audit the pairing refresh flow",
                taskIndex = 0,
                durationS = 252.0,
            ),
        )
        val done = tools.single().subagents[0]
        assertTrue("row 0 settles", !done.running && done.durationS == 252.0 && done.currentTool == null)
        assertTrue("row 1 still live", tools.single().subagents[1].running)
    }

    @Test
    fun `thinking keeps the row running and tool carries the running tool preview`() {
        var tools = listOf(delegate())
        tools = SubAgentFold.fold(tools, start("Audit", 0))

        tools = SubAgentFold.fold(tools, SubAgentFold.Event(SubAgentFold.Kind.TOOL, goal = "Audit", taskIndex = 0, toolName = "read_file AGENTS.md"))
        assertEquals("read_file AGENTS.md", tools.single().subagents[0].currentTool)

        tools = SubAgentFold.fold(tools, SubAgentFold.Event(SubAgentFold.Kind.THINKING, goal = "Audit", taskIndex = 0))
        val row = tools.single().subagents[0]
        assertTrue("still running while thinking", row.running)
        assertEquals("the running tool stays on the row", "read_file AGENTS.md", row.currentTool)
    }

    @Test
    fun `events for children no row owns are dropped - never phantom rows`() {
        val tools = listOf(delegate()) // no rows yet
        val same = SubAgentFold.fold(
            tools,
            SubAgentFold.Event(SubAgentFold.Kind.TOOL, goal = "unknown", taskIndex = 3, toolName = "x"),
        )
        assertSame("an orphan tool event changes nothing", tools, same)
        assertEquals(0, tools.single().subagents.size)
    }

    @Test
    fun `no open delegate card - the events belong to nobody`() {
        val tools = listOf(
            ToolCall(id = "t1", name = "terminal", emoji = "$", title = "Shell", command = "x", labelPending = "Running", labelDone = "Ran", status = ToolStatus.RUNNING, done = false, startedAtMs = 1L),
        )
        assertSame(tools, SubAgentFold.fold(tools, start("Audit", 0)))
    }

    @Test
    fun `a settled delegate card is not re-opened - the fold only touches the open one`() {
        val settled = delegate(running = false)
        val tools = listOf(settled)
        assertSame(
            "no OPEN delegate exists: the settled card is not re-opened",
            tools,
            SubAgentFold.fold(tools, start("Fresh goal", 0)),
        )
        assertEquals(0, settled.subagents.size)
    }
}
