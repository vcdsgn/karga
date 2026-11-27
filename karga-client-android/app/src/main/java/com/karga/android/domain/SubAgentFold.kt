package com.karga.android.domain

/**
 * R2-g2D — the sub-agent fold. The gateway relays the delegate's children
 * to the PARENT chat stream as `subagent.*` events (`tui_gateway
 * tool_progress._progress_subagent`: payload = goal, task_count,
 * task_index, + the optional fields — subagent_id, status, tool_name,
 * text/tool_preview, duration_seconds). This object folds those events
 * into the delegate card's [ToolCall.subagents] rows — the ONE pure path
 * the ViewModel reducer and every fixture share (events in → rows out).
 *
 * Row identity is `task_index` (the emitter's 0-based child number; older
 * emitters that omit it fall back to matching the goal text).
 */
object SubAgentFold {

    /** One `subagent.*` event, already decoded from the wire payload. */
    data class Event(
        val kind: Kind,
        val goal: String = "",
        val taskIndex: Int? = null,
        val subagentId: String? = null,
        val toolName: String? = null,
        val text: String? = null,
        val durationS: Double? = null,
        val startedAtMs: Long? = null,
    )

    enum class Kind { START, THINKING, TOOL, COMPLETE }

    /**
     * Folds [event] into the delegate card of a turn's [tools]. Returns the
     * new tools list (the same instance when nothing matched — no delegate
     * card open, or a child the turn does not know yet and cannot place).
     * A subagent.start for an unknown child APPENDS a row (the delegate
     * card may already be open while its children announce themselves).
     */
    fun fold(tools: List<ToolCall>, event: Event): List<ToolCall> {
        val idx = tools.indexOfFirst { it.name == "delegate_task" && !it.done }
        if (idx < 0) return tools
        val card = tools[idx]
        val rows = card.subagents.toMutableList()
        // task_index is the child's 0-based number — the list position; a
        // START may append past the end, everything else must match a row
        val at = event.taskIndex
            ?.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.goal == event.goal && it.running }.takeIf { it >= 0 }
            ?: if (event.kind == Kind.START) rows.size else -1
        if (at < 0) return tools

        val updated = when (event.kind) {
            Kind.START ->
                ToolCall.SubAgentTask(
                    goal = event.goal,
                    running = true,
                    startedAtMs = event.startedAtMs,
                )
            Kind.THINKING ->
                rows.getOrNull(at)?.copy(running = true) ?: return tools
            Kind.TOOL ->
                rows.getOrNull(at)?.copy(
                    running = true,
                    currentTool = event.toolName ?: event.text ?: rows.getOrNull(at)?.currentTool,
                ) ?: return tools
            Kind.COMPLETE ->
                rows.getOrNull(at)?.copy(
                    running = false,
                    durationS = event.durationS ?: rows.getOrNull(at)?.durationS,
                    currentTool = null,
                ) ?: return tools
        }
        if (at >= rows.size) rows.add(updated) else rows[at] = updated
        return tools.toMutableList().also { it[idx] = card.copy(subagents = rows) }
    }
}
