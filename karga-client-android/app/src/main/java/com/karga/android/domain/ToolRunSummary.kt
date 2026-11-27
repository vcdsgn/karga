package com.karga.android.domain

/**
 * N11.2 / reference 3.19 — the grey line that stands in for a run of tool
 * calls ("Ran 5 commands, explored 3 files" — D12-C: RUN first, the frame
 * literal 79:4892; Desktop's edit-first clause order is the ONE deliberate
 * divergence). Desktop's `run-summary.ts`, ported: same categories, same
 * noun/verb tables, same
 * comma-join with only the first clause capitalized.
 *
 * Divergences, both stated where they bite:
 *  - a live single `run` clause reads "Running 1 command" — Desktop summons
 *    `summarizeShellCommand`'s grammar for the command's name; that parser
 *    is not ported, and Desktop itself falls to the count form once settled;
 *  - skill clauses are not hoisted (`skill_view` renders as its own card
 *    here, not as a summary clause).
 */
object ToolRunSummary {
    private enum class Category(
        val order: Int,
    ) {
        // D12-C: the frame literal is "Ran 6 commands, edited 2 files"
        // (79:4892) — RUN precedes EDIT. This OVERRIDES Desktop's
        // run-summary.ts CATEGORY_ORDER (edit first); V's own frames are
        // the app's design source, and the PM confirmed the frame reads
        // correctly. Everything else keeps Desktop's order.
        RUN(0),
        EDIT(1),
        EXPLORE(2),
        SEARCH(3),
        READ(4),
        BROWSE(5),
        INTERACT(6),
        ANALYZE(7),
        DELEGATE(8),
        OTHER(9),
    }

    /** Desktop CATEGORY_COPY: noun [singular, plural], past, present. */
    private data class Copy(
        val nounSingular: String,
        val nounPlural: String,
        val past: String,
        val present: String,
    )

    private val COPY =
        mapOf(
            Category.ANALYZE to Copy("image", "images", "Analyzed", "Analyzing"),
            Category.BROWSE to Copy("page", "pages", "Opened", "Opening"),
            Category.DELEGATE to Copy("task", "tasks", "Delegated", "Delegating"),
            Category.EDIT to Copy("file", "files", "Edited", "Editing"),
            Category.EXPLORE to Copy("file", "files", "Explored", "Exploring"),
            Category.INTERACT to Copy("browser action", "browser actions", "Performed", "Performing"),
            Category.OTHER to Copy("tool", "tools", "Used", "Using"),
            Category.READ to Copy("page", "pages", "Read", "Reading"),
            Category.RUN to Copy("command", "commands", "Ran", "Running"),
            Category.SEARCH to Copy("query", "queries", "Searched", "Searching"),
        )

    /** Desktop TOOL_CATEGORY — routed by name so a web search never counts as an explored file. */
    private val TOOL_CATEGORY =
        mapOf(
            "browser_navigate" to Category.BROWSE,
            "delegate_task" to Category.DELEGATE,
            "execute_code" to Category.RUN,
            "list_files" to Category.EXPLORE,
            "read_file" to Category.EXPLORE,
            "search_files" to Category.EXPLORE,
            "session_search_recall" to Category.SEARCH,
            "terminal" to Category.RUN,
            "vision_analyze" to Category.ANALYZE,
            "web_extract" to Category.READ,
            "web_search" to Category.SEARCH,
        )

    private val FILE_EDIT_TOOLS = setOf("edit_file", "patch", "write_file")

    /** Desktop isCardTool — renders its own surface, never folded into a run. */
    private val CARD_TOOLS = setOf("clarify", "delegate_task", "image_generate", "manage_catalog", "manage_connections")

    /** Desktop isSilentTool — renders nothing while it works. */
    private val SILENT_TOOLS = setOf("react_to_message", "todo", "todo_list")

    private fun categoryOf(name: String): Category =
        when {
            name in FILE_EDIT_TOOLS -> Category.EDIT
            else -> TOOL_CATEGORY[name] ?: if (name.startsWith("browser_")) Category.INTERACT else Category.OTHER
        }

    /** Tools that stay visible as their own cards — the run never swallows them. */
    fun isCardTool(name: String): Boolean = name in CARD_TOOLS || name in FILE_EDIT_TOOLS

    fun isSilentTool(name: String): Boolean = name in SILENT_TOOLS

    /** The calls the grey line stands in for. */
    fun runItems(tools: List<ToolCall>): List<ToolCall> = tools.filter { !isCardTool(it.name) && !isSilentTool(it.name) }

    /**
     * R2-g2D: the GROUPING face — which calls ride a multi-call group card
     * as borderless rows (R1 `2-tools`: "Ran 1 command, used 1 tool" holds
     * the shell call AND the edit). Unlike [isCardTool] (Desktop's
     * never-folded surface set), FILE EDITS GROUP: a settled multi-call
     * turn folds every groupable call into the one container; only the
     * CARD_TOOLS (delegate/todo-style surfaces) and silent tools stay out.
     */
    fun isGroupable(name: String): Boolean = name !in CARD_TOOLS && !isSilentTool(name)

    /** The turn's groupable calls — the group card renders these as rows. */
    fun groupItems(tools: List<ToolCall>): List<ToolCall> = tools.filter { isGroupable(it.name) }

    /** One call is one thing everywhere except `web_extract` (up to five URLs). */
    private fun unitCount(tool: ToolCall): Int {
        if (tool.name != "web_extract") return 1
        return tool.argUrls.size.takeIf { it > 0 } ?: 1
    }

    private fun isPending(tool: ToolCall): Boolean = tool.status == ToolStatus.RUNNING

    private fun lowerFirst(text: String): String = if (text.isEmpty()) text else text[0].lowercaseChar() + text.substring(1)

    private fun basename(path: String): String = path.substringAfterLast('/')

    private fun hostname(url: String): String =
        runCatching {
            val noScheme = url.substringAfter("://", url)
            noScheme.substringBefore('/').substringBefore(':').takeIf { it.isNotBlank() } ?: url
        }.getOrDefault(url)

    /** Desktop toolTarget, scoped to what a ToolCall carries. */
    private fun target(
        tool: ToolCall,
        category: Category,
    ): String? =
        when (category) {
            Category.RUN -> null

            // Desktop's summarizeShellCommand grammar is not ported; count form
            Category.SEARCH -> tool.searchQuery?.takeIf { it.isNotBlank() }?.let { "“${it.take(48)}”" }

            Category.READ, Category.BROWSE -> tool.argUrls.firstOrNull()?.let { hostname(it) }

            else -> tool.argPath?.takeIf { it.isNotBlank() }?.let { basename(it) }
        }

    private fun clause(
        category: Category,
        group: List<ToolCall>,
        live: Boolean,
    ): String {
        val copy = COPY.getValue(category)
        val verb = if (live) copy.present else copy.past
        val count = group.sumOf { unitCount(it) }
        val target = if (count == 1 && category != Category.INTERACT) target(group.first(), category) else null
        if (target != null && (live || category != Category.RUN)) return "$verb $target"
        return "$verb $count ${if (count == 1) copy.nounSingular else copy.nounPlural}"
    }

    /** Desktop `assistant.tool.failedCalls`. */
    private fun failedClause(count: Int): String = "$count tool call${if (count == 1) "" else "s"} failed"

    /**
     * The grey line. `live` is the caller's to say (Desktop's own comment): a
     * call left running by an ended turn must read as finished work.
     */
    fun summarize(
        tools: List<ToolCall>,
        live: Boolean,
    ): String {
        val run = runItems(tools)
        if (run.isEmpty()) return ""
        val narrating = if (live) run.firstOrNull { isPending(it) } ?: run.last() else null
        val liveCategory = narrating?.let { categoryOf(it.name) }
        // 79:4886: the group card stands for the whole turn — the edits ride
        // in the summary ('Ran 6 commands, edited 2 files')
        val byCategory = tools.groupBy { categoryOf(it.name) }
        var clauses =
            byCategory.entries
                .sortedBy { it.key.order }
                .map { (category, group) -> clause(category, group, live = category == liveCategory) }
        val failed = tools.count { it.status == ToolStatus.ERROR }
        if (failed > 0) clauses += failedClause(failed)
        return clauses.mapIndexed { i, text -> if (i == 0) text else lowerFirst(text) }.joinToString(", ")
    }

    /** The run's total wall time, summed from the calls' own durations. */
    /** 79:4886: the group card stands for the whole turn — edits counted too. */
    fun totalSeconds(tools: List<ToolCall>): Double = tools.sumOf { it.durationS ?: 0.0 }
}
