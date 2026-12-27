package com.karga.android.domain

import androidx.compose.runtime.Immutable

/**
 * One tool call shown as a card in an agent turn (conversation examples
 * 5-10: black card, pink left rule, "💻 terminal" header with a copy
 * button, pink "Shell" label, the command in Operator SSm). Built from the
 * gateway's `tool.start` / `tool.complete` events; pure Kotlin.
 */
/** PF2-3 (HQ4-10): immutable value type — card rows skip on reference equality. */
@Immutable
data class ToolCall(
    val id: String,
    /** Gateway tool name, e.g. "terminal" — the header text. */
    val name: String,
    val emoji: String,
    /** The pink label under the header ("Shell"). */
    val title: String,
    /** The command / argument preview; copied by the card's copy button. */
    val command: String,
    val done: Boolean = false,
    /** N7: the text-segment index this card renders BEFORE — the number of
     *  [ChatMessage.orderedTextSegments] entries that had arrived when the
     *  tool started (Desktop's part order, `response-parts.ts`). 0 = above
     *  all text (a one-step turn renders exactly as before); a card never
     *  sits above the text that was written before its tool ran. Legacy
     *  persisted cards default to 0, the shape they were written with. */
    val beforeSegment: Int = 0,
    // ── N11.1: the reference card data (docs/design/message-types.html §3) ──
    /** Desktop's tool tone — which registry style the card renders with. */
    val tone: ToolTone = ToolTone.DEFAULT,
    /** Desktop's pending/done titles (empty on pre-N11 rows → renderer falls back to [title]). */
    val labelPending: String = "",
    val labelDone: String = "",
    /** The card's lifecycle state (reference §7); [done] stays as its legacy boolean. */
    val status: ToolStatus = ToolStatus.RUNNING,
    /** `tool.complete.duration_s`, seconds — the header's timing slot. */
    val durationS: Double? = null,
    /** The gateway's own one-line `summary` (tool_progress._tool_summary). */
    val summary: String? = null,
    /** Desktop `countLabel`: "3 results" / "2 files" from the result extraction. */
    val countLabel: String? = null,
    /** `inline_diff` (write/edit/patch) — chrome stripped, ANSI stripped. */
    val inlineDiff: String? = null,
    /** terminal/execute_code split streams + exit code (the `$` transcript body). */
    val stdout: String? = null,
    val stderr: String? = null,
    val exitCode: Long? = null,
    /** The real command argument (Desktop `shellCommand`) — the `$` transcript line. */
    val terminalCommand: String? = null,
    /** web_search: the query + up to 6 hit rows. */
    val searchQuery: String? = null,
    val searchHits: List<ToolMeta.SearchHit> = emptyList(),
    val fileHits: List<String> = emptyList(),
    /** Image ref (vision_analyze input, image_generate result) — viewer target. */
    val imageUrl: String? = null,
    /** `todo.updated` / todo tools: the full snapshot, newest wins (revision-monotonic upstream). */
    val todoSnapshot: List<TodoItem> = emptyList(),
    /** `tool.output_risk`: the warning line that attaches to this card. */
    val riskNote: String? = null,
    /** Desktop `toolErrorText`: the error line, empty when the call succeeded. */
    val errorText: String = "",
    // ── N11.2 (3.19 run summary): the two arg slots the grey line names ──
    /** The path-ish argument (path/file/filepath) — basenames into the run clause. */
    val argPath: String? = null,
    /** web_extract's url list — one call can fetch several pages. */
    val argUrls: List<String> = emptyList(),
    /** read_file's window (gateway arg names) — 'L100–140' in the card meta. */
    val argOffset: Int? = null,
    val argLimit: Int? = null,
    /** The app's own stamp of the tool.start arrival (wall ms) — 3.3's live 'running' meta. */
    val startedAtMs: Long? = null,
    /** 3.16: delegate_task's children — one row per sub-agent (goal + live tool / duration). */
    val subagents: List<SubAgentTask> = emptyList(),
) {
    /** One todo row in a snapshot (reference 3.14): the item and its state. */
    data class TodoItem(val content: String, val state: String)

    /** One sub-agent row (reference 3.16): goal, live state, and the running tool or final duration.
     *  [startedAtMs] (R2-g2D) stamps subagent.start — the live rail's elapsed. */
    data class SubAgentTask(
        val goal: String,
        val running: Boolean,
        val currentTool: String? = null,
        val durationS: Double? = null,
        val startedAtMs: Long? = null,
    )

    companion object {
        /**
         * Maps `tool.start` fields to a card. [emoji] / [title] come from the
         * gateway's ToolLabel when it sends one; otherwise they derive from the
         * tool name (the examples only show `terminal` -> 💻 / Shell).
         */
        fun fromStart(
            toolId: String,
            name: String,
            preview: String?,
            argsText: String?,
            args: Map<String, String>?,
            labelEmoji: String? = null,
            labelApp: String? = null,
            startedAtMs: Long? = null,
            argUrls: List<String> = emptyList(),
        ): ToolCall {
            // N11.1: Desktop's tone + phase labels ride the card from the start;
            // D13-C: args reach the labels (Desktop's skills interception)
            val meta = ToolMeta.meta(name, args)
            return ToolCall(
                id = toolId,
                name = name,
                emoji = labelEmoji?.takeIf { it.isNotBlank() } ?: defaultEmoji(name),
                title = labelApp?.takeIf { it.isNotBlank() } ?: defaultTitle(name),
                command = commandOf(preview, argsText, args),
                tone = meta.tone,
                labelPending = meta.pendingTitle,
                labelDone = meta.doneTitle,
                status = ToolStatus.RUNNING,
                argPath = args?.let { a -> listOf("path", "file", "filepath").firstNotNullOfOrNull { a[it] }?.takeIf { it.isNotBlank() } },
                argUrls = argUrls,
                argOffset = args?.get("offset")?.toIntOrNull(),
                argLimit = args?.get("limit")?.toIntOrNull(),
                startedAtMs = startedAtMs,
            )
        }

        /**
         * N11.1 — fold a `tool.complete` (payload + extracted outcome) into
         * the card: status, timing, summary/count, diff, streams, search hits.
         * Pure; the ViewModel owns event routing.
         */
        fun fromComplete(
            running: ToolCall,
            durationS: Double?,
            summary: String?,
            outcome: ToolMeta.Outcome,
        ): ToolCall = running.copy(
            done = true,
            status = outcome.status,
            durationS = durationS,
            summary = summary?.takeIf { it.isNotBlank() },
            countLabel = outcome.countLabel,
            inlineDiff = outcome.inlineDiff,
            stdout = outcome.stdout,
            stderr = outcome.stderr,
            exitCode = outcome.exitCode,
            terminalCommand = outcome.terminalCommand ?: running.terminalCommand,
            searchQuery = outcome.searchQuery ?: running.searchQuery,
            searchHits = outcome.searchHits.ifEmpty { running.searchHits },
            fileHits = outcome.fileHits.ifEmpty { running.fileHits },
            imageUrl = outcome.imageUrl ?: running.imageUrl,
            errorText = outcome.errorText,
        )

        /** preview, else args_text, else the command-ish argument, else the first argument. */
        fun commandOf(preview: String?, argsText: String?, args: Map<String, String>?): String {
            preview?.takeIf { it.isNotBlank() }?.let { return it.trim() }
            argsText?.takeIf { it.isNotBlank() }?.let { return it.trim() }
            if (args.isNullOrEmpty()) return ""
            for (key in COMMAND_KEYS) args[key]?.takeIf { it.isNotBlank() }?.let { return it.trim() }
            return args.values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        }

        fun defaultEmoji(name: String): String = when {
            name.contains("terminal") || name.contains("shell") || name.contains("bash") -> "💻"
            name.contains("read") || name.contains("file") -> "📄"
            name.contains("write") || name.contains("edit") || name.contains("patch") -> "✏️"
            name.contains("search") || name.contains("grep") -> "🔎"
            name.contains("browser") || name.contains("web") || name.contains("http") -> "🌐"
            name.contains("image") || name.contains("vision") -> "👁️"
            else -> "🔧"
        }

        fun defaultTitle(name: String): String = when {
            name.contains("terminal") || name.contains("shell") || name.contains("bash") -> "Shell"
            else -> name.replace('_', ' ').replace('-', ' ').trim()
                .replaceFirstChar { it.uppercase() }
                .ifEmpty { "Tool" }
        }

        /** The argument keys a card's command is read from, in this order (Karga's rows read them over the wire's own call: [commandOf]). */
        internal val COMMAND_KEYS = listOf("command", "cmd", "code", "query", "path", "url")
    }
}
