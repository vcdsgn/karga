package com.karga.android.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * N11 — Hermes Desktop's tool label + tone table, ported verbatim from
 * `apps/desktop/src/components/assistant-ui/tool/fallback-model/index.ts`
 * (`TOOL_META`, `PREFIX_META`, `toolMeta`) and `apps/desktop/src/i18n/en.ts`
 * (`assistant.tool.titles.*`, `titleTemplates`, `actions.running`,
 * `prefixes`). Pure Kotlin; the labels are Desktop's own English strings,
 * never invented here. An unknown tool falls back exactly like `toolMeta`:
 * title-cased name, "Running <name>", default tone.
 */
object ToolMeta {
    /** One tool's display identity: titles for the pending/done phases + tone + icon id. */
    data class Meta(
        val pendingTitle: String,
        val doneTitle: String,
        val pendingAction: String,
        val tone: ToolTone,
        /** Desktop icon id ("globe", "terminal", …) — the registry maps it to a glyph. */
        val icon: String,
    )

    /** Desktop `TOOL_META` — name → (icon, tone). Labels live in [TITLES]. */
    private val TOOL_META =
        mapOf(
            "browser_click" to ("globe" to ToolTone.BROWSER),
            "browser_fill" to ("globe" to ToolTone.BROWSER),
            "browser_navigate" to ("globe" to ToolTone.BROWSER),
            "browser_snapshot" to ("globe" to ToolTone.BROWSER),
            "browser_take_screenshot" to ("file-media" to ToolTone.BROWSER),
            "browser_type" to ("globe" to ToolTone.BROWSER),
            "clarify" to ("question" to ToolTone.AGENT),
            "cronjob" to ("watch" to ToolTone.AGENT),
            "edit_file" to ("edit" to ToolTone.FILE),
            "execute_code" to ("terminal" to ToolTone.TERMINAL),
            "image_generate" to ("file-media" to ToolTone.IMAGE),
            "list_files" to ("files" to ToolTone.FILE),
            "memory" to ("brain" to ToolTone.AGENT),
            "patch" to ("edit" to ToolTone.FILE),
            "read_file" to ("file" to ToolTone.FILE),
            "search_files" to ("search" to ToolTone.FILE),
            "session_search_recall" to ("search" to ToolTone.AGENT),
            "terminal" to ("terminal" to ToolTone.TERMINAL),
            "todo" to ("tools" to ToolTone.AGENT),
            "vision_analyze" to ("eye" to ToolTone.IMAGE),
            "web_extract" to ("globe" to ToolTone.WEB),
            "web_search" to ("search" to ToolTone.WEB),
            "write_file" to ("edit" to ToolTone.FILE),
        )

    /** Desktop `assistant.tool.titles.*` — name → (done, pending, pendingAction). */
    private val TITLES =
        mapOf(
            "browser_click" to Triple("Clicked page element", "Clicking page element", "Clicking"),
            "browser_fill" to Triple("Filled form field", "Filling form field", "Filling"),
            "browser_navigate" to Triple("Opened page", "Opening page", "Opening"),
            "browser_snapshot" to Triple("Captured page snapshot", "Capturing page snapshot", "Capturing"),
            "browser_take_screenshot" to Triple("Captured screenshot", "Capturing screenshot", "Capturing"),
            "browser_type" to Triple("Typed on page", "Typing on page", "Typing"),
            "clarify" to Triple("Asked a question", "Asking a question", "Asking"),
            "cronjob" to Triple("Cron job", "Scheduling cron job", "Scheduling"),
            "delegate_task" to Triple("Delegated tasks", "Delegating tasks", "Delegating"),
            "edit_file" to Triple("Edited file", "Editing file", "Editing"),
            "execute_code" to Triple("Ran code", "Scripting", "Scripting"),
            "hindsight_recall" to Triple("Recalled memories", "Recalling memories", "Recalling"),
            "image_generate" to Triple("Generated image", "Generating image", "Generating"),
            "list_files" to Triple("Listed files", "Listing files", "Listing"),
            "memory" to Triple("Saved to memory", "Saving to memory", "Saving"),
            "patch" to Triple("Patched file", "Patching file", "Patching"),
            "read_file" to Triple("Read file", "Reading file", "Reading"),
            "search_files" to Triple("Searched files", "Searching files", "Searching"),
            "session_search_recall" to Triple("Searched session history", "Searching session history", "Searching"),
            "skill_view" to Triple("Loaded skill", "Loading skill", "Loading"),
            "terminal" to Triple("Ran command", "Running command", "Running"),
            "text_to_speech" to Triple("Generated voice reply", "Generating voice reply", "Generating"),
            "todo" to Triple("Updated todos", "Updating todos", "Updating"),
            "vision_analyze" to Triple("Analyzed image", "Analyzing image", "Analyzing"),
            "web_extract" to Triple("Read webpage", "Reading webpage", "Reading"),
            "web_search" to Triple("Searched web", "Searching web", "Searching"),
            "write_file" to Triple("Edited file", "Editing file", "Editing"),
        )

    /** Desktop `PREFIX_META` — matched on the tool name's start. */
    private val PREFIX_META =
        listOf(
            Prefix("browser_", "Browser", "globe", ToolTone.BROWSER),
            Prefix("web_", "Web", "globe", ToolTone.WEB),
        )

    private data class Prefix(
        val prefix: String,
        val label: String,
        val icon: String,
        val tone: ToolTone,
    )

    /** Desktop `titleForTool`: strip browser_/web_, snake_case → Title Case. */
    fun titleForTool(name: String): String {
        val normalized = name.removePrefix("browser_").removePrefix("web_")
        return normalized
            .split('_')
            .filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
            .ifEmpty { name }
    }

    /** Desktop `toolMeta(name)` — table hit, else prefix, else the unknown-tool fallback.
     *  D13-C: `args` feeds Desktop's skills interception (skill-activity.ts) —
     *  skills are never titled by the fallback ("Skill View" on the phone,
     *  9 Oct): Desktop routes them before toolMeta, in its own locale words. */
    fun meta(
        name: String,
        args: Map<String, String>? = null,
    ): Meta {
        skillActivity(name, args)?.let { return it }
        TOOL_META[name]?.let { (icon, tone) ->
            val (done, pending, pendingAction) = TITLES.getValue(name)
            return Meta(pendingTitle = pending, doneTitle = done, pendingAction = pendingAction, tone = tone, icon = icon)
        }
        // D13-C: keys Desktop titles elsewhere (delegate_task → its delegate
        // model, hindsight_recall → the memory views, text_to_speech → the
        // voice card) still carry Desktop's own i18n strings here — never the
        // title-case fallback ("Hindsight Recall", "Delegate Task")
        TITLES[name]?.let { (done, pending, pendingAction) ->
            return Meta(pendingTitle = pending, doneTitle = done, pendingAction = pendingAction, tone = ToolTone.DEFAULT, icon = "tool")
        }
        PREFIX_META.firstOrNull { name.startsWith(it.prefix) }?.let { p ->
            val action = titleForTool(name)
            return Meta(
                pendingTitle = "Running ${p.label.lowercase()} ${action.lowercase()}",
                doneTitle = "${p.label} $action",
                pendingAction = "Running",
                tone = p.tone,
                icon = p.icon,
            )
        }
        val action = titleForTool(name)
        return Meta(
            pendingTitle = "Running ${action.lowercase()}",
            doneTitle = action,
            pendingAction = "Running",
            tone = ToolTone.DEFAULT,
            icon = "tool",
        )
    }

    /** Desktop `skillActivityTitle` (apps/desktop/src/components/assistant-ui/tool/skill-activity.ts)
     *  scoped to the pending/done pair a card carries; strings are Desktop's
     *  own `assistant.tool.skillActivity.*` (i18n/en.ts). A resource read
     *  (file_path present) is titled by its own pair; 77:4426/77:4427 pin the
     *  settled face ('Loaded skill' + the skill name as the right label). */
    private fun skillActivity(
        name: String,
        args: Map<String, String>?,
    ): Meta? =
        when (name) {
            "skill_view" ->
                if (!args?.get("file_path").isNullOrBlank()) {
                    Meta("Reading skill resource", "Read skill resource", "Reading", ToolTone.AGENT, "brain")
                } else {
                    Meta("Loading skill", "Loaded skill", "Loading", ToolTone.AGENT, "brain")
                }
            "skills_list" -> Meta("Listing skills", "Listed skills", "Listing", ToolTone.AGENT, "brain")
            else -> null
        }

    // ── result extraction (Desktop toolErrorText / toolStatus / counts) ──

    /** A web-search hit row (Desktop `SearchResultRow`). */
    data class SearchHit(
        val title: String,
        val url: String,
        val snippet: String,
    )

    /** The extracted outcome of one `tool.complete` — everything a card renders from. */
    data class Outcome(
        val status: ToolStatus = ToolStatus.RUNNING,
        val errorText: String = "",
        val countLabel: String? = null,
        val inlineDiff: String? = null,
        val stdout: String? = null,
        val stderr: String? = null,
        val exitCode: Long? = null,
        val terminalCommand: String? = null,
        val searchQuery: String? = null,
        val searchHits: List<SearchHit> = emptyList(),
        val fileHits: List<String> = emptyList(),
        val imageUrl: String? = null,
    )

    /**
     * The single capture entry point (Desktop `buildFallbackToolView`,
     * scoped to data the app renders): status, error text, count label,
     * diff, split streams + exit, search query/hits, image ref.
     */
    fun outcome(
        name: String,
        args: JsonObject?,
        result: JsonElement?,
        interrupted: Boolean = false,
        /** The `tool.complete` payload's own top-level `inline_diff` (the gateway's render). */
        payloadInlineDiff: String? = null,
    ): Outcome {
        val record = asRecord(result) ?: JsonObject(emptyMap())
        val meta = meta(name)
        val rendersAnsi = name == "terminal" || name == "execute_code"

        val terminalCommand = if (name == "terminal") shellCommand(args).ifEmpty { null } else null
        val stdout = if (rendersAnsi) firstString(record, "stdout") else null
        val stderr =
            if (rendersAnsi && stdout != null || (rendersAnsi && record.containsKey("stderr"))) {
                firstString(record, "stderr")
            } else {
                null
            }
        val exitCode = if (name == "terminal") numberLong(record["exit_code"]) else null

        val searchQuery =
            when (name) {
                "web_search" -> firstString(args, "search_term", "query").ifEmpty { null } ?: contextValue(args)
                // D13-C (77:3255): '"idle_timeout" · 3 matches' — the pattern
                // rides the meta from the args (the gateway's context preview
                // carries the same primary arg on the live path)
                "search_files" -> firstString(args, "pattern", "query").ifEmpty { null } ?: contextValue(args)
                else -> null
            }
        val searchHits = if (name == "web_search") extractSearchHits(result) else emptyList()
        val fileHits = if (name == "search_files" || name == "list_files") extractFileHits(result) else emptyList()

        return Outcome(
            status = status(name, result, record, interrupted),
            errorText = errorText(name, result, record),
            countLabel = countLabel(name, args, result, record),
            inlineDiff = payloadInlineDiff?.let { stripInlineDiffChrome(it) } ?: inlineDiffOf(result),
            stdout = stdout,
            stderr = stderr,
            exitCode = exitCode,
            terminalCommand = terminalCommand,
            searchQuery = searchQuery,
            searchHits = searchHits,
            fileHits = fileHits,
            imageUrl = imageUrl(args, record),
        ).let {
            if (meta.tone == ToolTone.WEB && it.countLabel == null &&
                searchHits.isNotEmpty()
            ) {
                it.copy(countLabel = "${searchHits.size} results")
            } else {
                it
            }
        }
    }

    /** Desktop `toolStatus`, mapped onto the app's 4 card states. */
    fun status(
        name: String,
        result: JsonElement?,
        record: JsonObject,
        interrupted: Boolean,
    ): ToolStatus {
        if (result == null || result is JsonPrimitive && result.content == "null") return ToolStatus.RUNNING
        if (record.isEmpty()) {
            // a string/other result that completed without an interrupt is settled, not failed
            return if (interrupted) ToolStatus.STOPPED else ToolStatus.SUCCESS
        }
        if (record["success"]?.boolOrNull() == true || record["ok"]?.boolOrNull() == true) {
            return ToolStatus.SUCCESS
        }
        val error = errorText(name, result, record)
        if (error.isEmpty()) return ToolStatus.SUCCESS
        // Desktop softens these to notice (readable tone, not an error): map to SUCCESS,
        // the text stays on the card for the renderer to de-emphasize.
        val softened =
            (name == "read_file" && error.startsWith("File not found:", ignoreCase = true)) ||
                (name == "terminal" && error == "Command failed with exit code 1.") ||
                name == "memory"
        return if (softened) ToolStatus.SUCCESS else ToolStatus.ERROR
    }

    /**
     * Desktop `toolErrorText` + Hermes' own terminal envelope (`error: true`,
     * `exit_code`, `output` — live shapes from `state.db`): the card's error
     * line, empty when the call succeeded.
     */
    fun errorText(
        name: String,
        result: JsonElement?,
        record: JsonObject,
    ): String {
        // Hermes' terminal envelope carries an explicit error flag
        if (record["error"]?.boolOrNull() == true) {
            return firstString(record, "message", "reason", "detail")
                .ifEmpty { firstString(record, "output").trim() }
                .ifEmpty { "Tool returned an error." }
        }
        nestedErrorText(result)?.let { return it }
        if (record["success"]?.boolOrNull() == false || record["ok"]?.boolOrNull() == false) {
            return firstString(record, "message", "reason", "detail").ifEmpty { "Tool returned success=false." }
        }
        val statusText = (record["status"] as? JsonPrimitive)?.contentOrNullSafe()
        if (statusText != null && Regex("^(error|failed|failure|fatal|exception)$", RegexOption.IGNORE_CASE).matches(statusText.trim())) {
            return firstString(record, "message", "reason", "detail").ifEmpty { "Tool returned status \"$statusText\"." }
        }
        // Non-zero exit alone is a weak signal (grep 1, diff 1, piped stages):
        // only an error when the command produced no real output (Desktop).
        val exit = numberLong(record["exit_code"])
        if (exit != null && exit != 0L) {
            val hasOutput = firstString(record, "output", "stdout", "stderr", "output_preview").isNotBlank()
            return if (hasOutput) "" else "Command failed with exit code $exit."
        }
        return ""
    }

    // ── count extraction (Desktop countMetric family) ──

    // D13-E: total_count rides ABOVE the array keys (Desktop's fallback
    // omits it, so a TRUNCATED result array undercounts — the real 12:29
    // frames ship files[6] + total_count 51 + truncated:true; the gateway's
    // own text path prints total_count "showing N", hermes.ts:998 makes it
    // the contract count). The explicit field wins over the array length.
    private val COUNT_FIELD_KEYS =
        listOf(
            "count",
            "total",
            "total_count",
            "result_count",
            "results_count",
            "num_results",
            "match_count",
            "matches_count",
            "file_count",
            "files_count",
            "item_count",
            "items_count",
            "search_count",
            "searches_count",
            "source_count",
            "sources_count",
            "document_count",
            "documents_count",
            "updated",
            "added",
            "removed",
            "deleted",
            "created",
            "changed",
            "processed",
            "steps",
        )
    private val COUNT_ARRAY_KEYS = listOf("results", "items", "matches", "files", "documents", "sources", "rows")
    private val COUNT_EXCLUDED_KEYS = setOf("duration_s", "exit_code", "status_code")
    private val COUNT_NOUN_BY_FIELD =
        mapOf(
            "count" to "",
            "total" to "",
            "total_count" to "",
            "result_count" to "result",
            "results_count" to "result",
            "num_results" to "result",
            "match_count" to "match",
            "matches_count" to "match",
            "file_count" to "file",
            "files_count" to "file",
            "item_count" to "item",
            "items_count" to "item",
            "search_count" to "search",
            "searches_count" to "search",
            "source_count" to "source",
            "sources_count" to "source",
            "document_count" to "document",
            "documents_count" to "document",
            "updated" to "item",
            "added" to "item",
            "removed" to "item",
            "deleted" to "item",
            "created" to "item",
            "changed" to "item",
            "processed" to "item",
            "steps" to "step",
        )
    private val COUNT_NOUN_BY_ARRAY =
        mapOf(
            "documents" to "document",
            "files" to "file",
            "items" to "item",
            "matches" to "match",
            "results" to "result",
            "rows" to "row",
            "sources" to "source",
        )
    private val DEFAULT_COUNT_NOUN_BY_TOOL =
        mapOf(
            "browser_snapshot" to "item",
            "list_files" to "file",
            "search_files" to "result",
            "session_search_recall" to "result",
            "todo" to "todo",
            "todo_list" to "todo",
            "web_search" to "result",
        )

    private data class CountMetric(
        val count: Int,
        val noun: String,
    )

    fun countLabel(
        name: String,
        args: JsonObject?,
        result: JsonElement?,
        record: JsonObject,
    ): String? {
        if (status(name, result, record, interrupted = false) == ToolStatus.ERROR) return null
        val metric = countMetric(name, args, result, record) ?: return null
        return "${metric.count} ${pluralize(metric.noun, metric.count)}"
    }

    private fun countMetric(
        name: String,
        args: JsonObject?,
        result: JsonElement?,
        record: JsonObject,
    ): CountMetric? {
        val fallbackNoun = DEFAULT_COUNT_NOUN_BY_TOOL[name] ?: "item"
        if (name == "web_search") {
            val hits = collectResultItems(result)
            if (hits.isNotEmpty()) return CountMetric(hits.size, "result")
        }
        if (name == "memory") {
            numberLong(record["entry_count"])?.let { n -> if (n > 0) return CountMetric(n.toInt(), "entry") }
        }
        countFromRecord(record, fallbackNoun)?.let { return normalized(name, it) }
        val payload = unwrapToolPayload(result)
        if (payload is JsonObject) countFromRecord(payload, fallbackNoun)?.let { return normalized(name, it) }
        val summaryText = firstString(record, "summary", "message", "detail").ifEmpty { fallbackDetail(args, record) }
        return countFromText(summaryText, fallbackNoun)?.let { normalized(name, it) }
    }

    private fun normalized(
        name: String,
        metric: CountMetric,
    ): CountMetric =
        when (name) {
            // Desktop normalizeMetricForTool forces web_search to 'result'
            "web_search" -> CountMetric(metric.count, "result")
            // D13-C: 77:3264's own noun — '"idle_timeout" · 3 matches'. The
            // payload's own count keys lose here too (total_count → '15
            // totals', files_total → '5 files' — Desktop's fallback labels);
            // the frame is the rule
            "search_files" -> CountMetric(metric.count, "match")
            else -> metric
        }

    private fun countFromRecord(
        record: JsonObject,
        fallbackNoun: String,
    ): CountMetric? {
        for (key in COUNT_FIELD_KEYS) {
            countFromUnknown(
                record[key],
            )?.let { return CountMetric(it, COUNT_NOUN_BY_FIELD[key]?.ifEmpty { fallbackNoun } ?: fallbackNoun) }
        }
        for (key in COUNT_ARRAY_KEYS) {
            countFromUnknown(record[key])?.let { return CountMetric(it, COUNT_NOUN_BY_ARRAY[key] ?: fallbackNoun) }
        }
        for ((key, value) in record) {
            if (key in COUNT_EXCLUDED_KEYS) continue
            if (!Regex("_count$|_total$", RegexOption.IGNORE_CASE).containsMatchIn(key)) continue
            countFromUnknown(value)?.let { return CountMetric(it, dynamicCountNoun(key, fallbackNoun)) }
        }
        return null
    }

    private fun countFromText(
        value: String,
        fallbackNoun: String,
    ): CountMetric? {
        val text = value.trim()
        if (text.isEmpty()) return null
        val unit =
            Regex("""\b(\d+)\s+(results?|items?|files?|matches?|documents?|sources?|searches?|steps?|rows?)\b""", RegexOption.IGNORE_CASE)
                .find(text)
                ?: Regex(
                    """\b(?:did|found|returned|listed|searched|matched|updated|created|deleted|processed)\s+(\d+)\b""",
                    RegexOption.IGNORE_CASE,
                ).find(text)
        val n = unit?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (n <= 0) return null
        val noun =
            unit.groupValues
                .getOrNull(2)
                ?.takeIf { it.isNotBlank() }
                ?.let { singularize(it.lowercase()) } ?: fallbackNoun
        return CountMetric(n, noun)
    }

    private fun countFromUnknown(value: JsonElement?): Int? =
        when (value) {
            is JsonArray -> value.size.takeIf { it > 0 }
            is JsonPrimitive -> value.longOrNull?.takeIf { it > 0 }?.toInt()
            else -> null
        }

    private fun dynamicCountNoun(
        key: String,
        fallbackNoun: String,
    ): String {
        val normalized = key.lowercase()
        if (normalized == "count" || normalized == "total") return fallbackNoun
        val stripped = normalized.replace(Regex("_(count|total)$", RegexOption.IGNORE_CASE), "").removePrefix("num_")
        return singularize(stripped).ifEmpty { fallbackNoun }
    }

    internal fun singularize(noun: String): String {
        val n = noun.trim().lowercase()
        if (n.isEmpty()) return ""
        if (n.endsWith("ies") && n.length > 3) return n.dropLast(3) + "y"
        if (Regex("(xes|zes|ches|shes|sses)$").containsMatchIn(n) && n.length > 3) return n.dropLast(2)
        if (n.endsWith("s") && n.length > 2 && !n.endsWith("ss")) return n.dropLast(1)
        return n
    }

    internal fun pluralize(
        noun: String,
        count: Int,
    ): String {
        if (count == 1) return noun
        if (noun == "search") return "searches"
        if (noun.endsWith("y") && noun.length > 1 && !Regex("[aeiou]y$").containsMatchIn(noun)) return noun.dropLast(1) + "ies"
        if (Regex("(s|x|z|ch|sh)$").containsMatchIn(noun)) return noun + "es"
        return noun + "s"
    }

    // ── search hits (Desktop collectResultItems / extractSearchResults) ──

    private val RESULT_ITEM_KEYS =
        listOf(
            "web",
            "results",
            "search_results",
            "sources",
            "web_sources",
            "items",
            "organic_results",
            "organic",
            "matches",
            "documents",
        )

    fun extractSearchHits(
        result: JsonElement?,
        limit: Int = 6,
    ): List<SearchHit> =
        collectResultItems(result)
            .mapNotNull { item ->
                val r = asRecord(item) ?: return@mapNotNull null
                val hit =
                    SearchHit(
                        title = firstString(r, "title", "name"),
                        url = firstString(r, "url", "href", "link"),
                        snippet = firstString(r, "snippet", "description", "body"),
                    )
                if (hit.title.isBlank() && hit.url.isBlank()) null else hit
            }.take(limit)

    /**
     * N11.2 (3.6): search_files/list_files match rows — `path` or `path:line`, from
     * the result's match array in either shape (strings or path/line objects).
     */
    fun extractFileHits(
        result: JsonElement?,
        limit: Int = 50,
    ): List<String> =
        collectResultItems(result)
            .mapNotNull { item ->
                when (item) {
                    is kotlinx.serialization.json.JsonPrimitive -> item.content.takeIf { it.isNotBlank() }
                    is JsonObject -> {
                        val path = firstString(item, "path", "file", "filename")
                        if (path.isEmpty()) return@mapNotNull null
                        val line = numberLong(item["line"] ?: item["line_number"])
                        if (line != null && line > 0) "$path:$line" else path
                    }
                    else -> null
                }
            }.take(limit)

    private fun collectResultItems(value: JsonElement?): List<JsonElement> =
        when (value) {
            is JsonArray -> {
                value.toList()
            }

            is JsonObject -> {
                for (key in RESULT_ITEM_KEYS) {
                    val candidate = value[key]
                    if (candidate is JsonArray) return candidate.toList()
                    if (candidate is JsonObject) {
                        val nested = collectResultItems(candidate)
                        if (nested.isNotEmpty()) return nested
                    }
                }
                val payload = unwrapToolPayload(value)
                if (payload === value) emptyList() else collectResultItems(payload)
            }

            else -> {
                emptyList()
            }
        }

    // ── smaller extractions ──

    /**
     * N11.1 / reference 3.20 — the risk note line that attaches to a card.
     * Hermes has no locale string for this yet (Desktop does not render the
     * event); the payload's own fields are the data.
     */
    fun riskNote(risk: String, findings: List<String>, redacted: Boolean): String {
        val kind = risk.lowercase()
        val base = when {
            // 79:4963's own words on the read-web card
            kind.contains("inject") -> "This page contains instructions aimed at the agent. They were not followed."
            kind.contains("secret") || kind.contains("credential") -> "This output contained a secret. It was masked."
            else -> "This output looked risky ($risk)."
        }
        val detail = findings.filter { it.isNotBlank() }.take(2).joinToString(" · ")
        val suffix = when {
            detail.isNotEmpty() -> " $detail"
            redacted -> " Redacted before it reached the agent."
            else -> ""
        }
        return "$base$suffix"
    }

    /**
     * N11.1 / reference 3.14 — parse a todo snapshot (`todo.updated` / the
     * todo tools' `todos` array): items with content + state. Empty when
     * malformed (upstream normalizes before emitting; tolerance only).
     */
    fun todoItems(todos: List<JsonElement>?): List<ToolCallTodoItem> =
        todos?.mapNotNull { item ->
            val record = asRecord(item) ?: return@mapNotNull null
            val content = firstString(record, "content", "task", "title", "text")
            if (content.isEmpty()) return@mapNotNull null
            ToolCallTodoItem(content = content, state = firstString(record, "status", "state").lowercase())
        } ?: emptyList()

    /** [com.karga.android.domain.ToolCall.TodoItem], aliased to keep this object's imports flat. */
    typealias ToolCallTodoItem = com.karga.android.domain.ToolCall.TodoItem

    /** Desktop `shellCommand`: the real argument over the summarized preview. */
    fun shellCommand(args: JsonObject?): String =
        firstString(args, "command", "code").ifEmpty { firstString(args, "context", "preview") }.ifEmpty { contextValue(args) }

    fun contextValue(record: JsonObject?): String {
        val v = record?.get("context") ?: return ""
        return (v as? JsonPrimitive)?.contentOrNullSafe()?.trim() ?: ""
    }

    /** Desktop `inlineDiffFromResult` + the payload's top-level `inline_diff`.
     *  D15: Desktop's parseMaybeObject — a string content that IS a result
     *  JSON (the seed path's stored rows) parses to its record before the
     *  `inline_diff`/`diff` keys are read, so the reopened card carries the
     *  same diff the live one renders. */
    fun inlineDiffOf(result: JsonElement?): String? {
        val record = asRecord(result) ?: return null
        for (key in listOf("inline_diff", "diff")) {
            val value = record[key]
            if (value is JsonPrimitive &&
                value
                    .contentOrNullSafe()
                    ?.trim()
                    .isNullOrBlank()
                    .not()
            ) {
                return stripInlineDiffChrome(value.content)
            }
        }
        return null
    }

    /** D15 — the ONE body parser for every diff shape (the gateway's own
     *  `inline_diff` render, a stored `result.diff`, the projection's
     *  `tool_result_metadata.inline_diff`): ANSI out, then the machine
     *  headers no frame draws (77:3169 has no banner, no `a/… → b/…`
     *  header, no `---`/`+++` file lines, no `@@` hunk header — the card's
     *  path label already names the file). Context, `-` and `+` lines stay
     *  exactly as delivered. */
    fun stripInlineDiffChrome(value: String): String =
        if (value.isEmpty()) {
            value
        } else {
            stripAnsi(value)
                .lineSequence()
                .filterNot { line -> DIFF_MACHINE_HEADERS.any { it.containsMatchIn(line) } }
                .joinToString("\n")
                .trim()
        }

    /** The machine header lines [stripInlineDiffChrome] drops. Matched
     *  with [Regex.containsMatchIn] against one line at a time — every
     *  pattern is anchored at column 0 (a unified context line always
     *  carries its leading space), except the CLI banner, which Hermes
     *  renders indented. */
    private val DIFF_MACHINE_HEADERS =
        listOf(
            Regex("""^\s*┊\s*review diff\s*$""", RegexOption.IGNORE_CASE),
            Regex("""^a/+.+→\s*b/+.+$"""),
            Regex("""^diff --git \S+ \S+$"""),
            Regex("""^index [0-9a-f]+\.\.[0-9a-f]+"""),
            Regex("""^--- \S"""),
            Regex("""^\+\+\+ \S"""),
            Regex("""^@@ -\d+(,\d+)? \+\d+(,\d+)? @@"""),
        )

    /** The reference strips ANSI control sequences; keep the text (N11.2 maps colours where meaningful). */
    fun stripAnsi(value: String): String =
        value.replace(Regex("[\u001B\u009B][\\[()#;?]*(?:[0-9]{1,4}(?:;[0-9]{0,4})*)?[0-9A-PRZcf-nqry=><]"), "")

    /** Desktop `toolImageUrl` — data:/remote/local image refs only. */
    fun imageUrl(
        args: JsonObject?,
        record: JsonObject,
    ): String? {
        val candidate =
            firstString(record, "image_url", "url", "path", "image_path")
                .ifEmpty { firstString(args, "image_url", "url", "path") }
        if (candidate.isEmpty()) return null
        val isDataImage = candidate.lowercase().startsWith("data:image/")
        val isRemoteImage =
            Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(candidate) &&
                Regex("\\.(png|jpe?g|gif|webp|bmp|svg)([?#]|$)", RegexOption.IGNORE_CASE).containsMatchIn(candidate)
        return if (isDataImage || isRemoteImage) candidate else null
    }

    /** Desktop `findNestedError`, scoped: nested error keys / signals, clipped. */
    private fun nestedErrorText(
        value: JsonElement?,
        depth: Int = 0,
    ): String {
        if (depth > 5) return ""
        val record = asRecord(value) ?: return ""
        if (record["success"]?.boolOrNull() == true || record["ok"]?.boolOrNull() == true) return ""
        for (key in listOf("error", "errors", "failure", "exception")) {
            val v = record[key] ?: continue
            val text = valueErrorText(v)
            if (text.isNotEmpty()) return text
        }
        if (hasErrorSignal(record)) {
            val direct = firstString(record, "message", "reason", "detail")
            if (direct.isNotEmpty()) return clipBlock(direct, 700, 12)
        }
        val nestedKeys =
            if (hasErrorSignal(
                    record,
                )
            ) {
                listOf(
                    "error",
                    "errors",
                    "failure",
                    "exception",
                    "data",
                    "result",
                    "output",
                    "response",
                    "payload",
                    "details",
                )
            } else {
                listOf("error", "errors", "failure", "exception")
            }
        for (key in nestedKeys) {
            val nested = nestedErrorText(record[key], depth + 1)
            if (nested.isNotEmpty()) return nested
        }
        return ""
    }

    private fun hasErrorSignal(record: JsonObject): Boolean {
        if (record["success"]?.boolOrNull() == false) return true
        if (record["ok"]?.boolOrNull() == false) return true
        val status = (record["status"] as? JsonPrimitive)?.contentOrNullSafe()?.lowercase()?.trim()
        return status in setOf("error", "failed", "failure", "fatal", "exception")
    }

    private val NON_ERROR_TEXT = setOf("", "0", "false", "none", "null", "nil", "ok", "success", "n/a", "na")

    private fun valueErrorText(value: JsonElement): String =
        when (value) {
            is JsonPrimitive -> value.content.trim().takeIf { it.isNotEmpty() && it.lowercase() !in NON_ERROR_TEXT } ?: ""
            is JsonArray -> value.joinToString("\n") { valueErrorText(it) }.trim()
            is JsonObject -> firstString(value, "message", "reason", "detail").ifEmpty { nestedErrorText(value, 6) }
        }

    private fun clipBlock(
        value: String,
        maxChars: Int,
        maxLines: Int,
    ): String {
        val t = value.trim()
        if (t.isEmpty()) return ""
        val lines = t.split("\n")
        var text = lines.take(maxLines).joinToString("\n")
        val clipped = lines.size > maxLines || text.length > maxChars
        if (text.length > maxChars) text = text.take(maxChars - 1).trimEnd()
        return if (clipped && !text.endsWith("…")) text + "…" else text
    }

    // ── JSON helpers ──

    private val lenientJson = Json { ignoreUnknownKeys = true }

    fun asRecord(value: JsonElement?): JsonObject? =
        when (value) {
            is JsonObject -> {
                value
            }

            is JsonPrimitive -> {
                val text = value.contentOrNullSafe()?.trim() ?: return null
                if (text.startsWith("{") || text.startsWith("[")) {
                    runCatching { lenientJson.parseToJsonElement(text) }.getOrNull() as? JsonObject
                } else {
                    null
                }
            }

            else -> {
                null
            }
        }

    fun unwrapToolPayload(value: JsonElement?): JsonElement? {
        val record = asRecord(value) ?: return value
        for (key in listOf("data", "result", "output", "response", "payload")) {
            val inner = record[key] ?: continue
            if (inner is JsonObject && inner.isNotEmpty()) return inner
        }
        return value
    }

    fun firstString(
        record: JsonObject?,
        vararg keys: String,
    ): String {
        if (record == null) return ""
        for (key in keys) {
            val v = record[key] as? JsonPrimitive ?: continue
            val s = v.contentOrNullSafe()?.trim()
            if (!s.isNullOrEmpty()) return s
        }
        return ""
    }

    fun numberLong(value: JsonElement?): Long? {
        val p = value as? JsonPrimitive ?: return null
        return p.longOrNull ?: p.doubleOrNull?.toLong()
    }

    private fun JsonElement?.boolOrNull(): Boolean? = when (val p = this as? JsonPrimitive) {
        null -> null
        else -> if (p.isString) p.content.lowercase().toBooleanStrictOrNull() else p.booleanOrNull
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? = if (isString) content else null

    private fun fallbackDetail(
        args: JsonObject?,
        record: JsonObject,
    ): String {
        val argContext = contextValue(args)
        val resultContext = contextValue(record)
        if (resultContext.isNotEmpty() && resultContext != argContext) return resultContext
        if (argContext.isNotEmpty()) return argContext
        return ""
    }
}
