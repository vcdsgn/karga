package com.karga.android.domain

/**
 * Telegram's choice picker (`send_choice_picker`: /reasoning, /fast …) for the app.
 *
 * Telegram gets a structured choice list from the gateway; the app's `slash.exec` path only gets
 * the command's text. So the picker is read from Hermes's own words: an argless command whose
 * output carries a `Usage: /<name> <a|b|c>` enumeration becomes a picker over exactly those
 * options. It follows Hermes updates by itself (a new level shows up the day Hermes adds it) and
 * never fires for free-form arguments (`<name>`, `[--flag]`).
 *
 * The current value is the first option that is the value of a `Label: value` status line
 * ("Reasoning effort: xhigh" marks xhigh). Picking runs `/<name> <value>` as a normal command.
 */
object ChoicePicker {

    data class Choice(val value: String, val label: String, val current: Boolean)

    data class Picker(
        /** The command without arguments, e.g. "/reasoning". */
        val command: String,
        /** The output minus the usage line — the status lines the sheet and the thread show. */
        val header: String,
        val choices: List<Choice>,
    )

    // `Usage: /reasoning <none|low|high> [--global]` — the first <…> group after the command name
    private val usageRe = Regex("""(?im)^\s*_?usage:?_?\s*`?/(\S+)\s+<([^<>]+)>""")
    /** Words a usage line uses as a free-form slot (`<name|none>`): such a line is not an enumeration. */
    private val PLACEHOLDERS = setOf("name", "id", "n", "number", "text", "value", "path", "file", "url", "query", "model", "provider", "prompt", "title", "message", "args", "arg", "key", "seconds", "minutes")
    private val tokenRe = Regex("""^[a-z0-9][a-z0-9_.-]*$""")
    private val statusRe = Regex("""^\s*[*_]*[A-Za-z][^:\n]{0,40}:[*_]*\s*`?([A-Za-z0-9_.-]+)`?""")

    /**
     * Labels for the options Telegram words differently from the bare value (locales/en.yaml
     * `gateway.reasoning.choice_*`, `gateway.fast.choice_*`); any other option shows as itself.
     */
    private val LABELS: Map<String, Map<String, String>> = mapOf(
        "reasoning" to mapOf(
            "none" to "none — disable reasoning",
            "reset" to "reset — clear session override",
            "show" to "show reasoning in replies",
            "hide" to "hide reasoning from replies",
        ),
        "fast" to mapOf(
            "fast" to "fast — Priority Processing on",
            "normal" to "normal — standard processing",
            "auto" to "auto — fast for the first seconds of every turn",
            "cold" to "cold — fast for the first turn of a session only",
        ),
    )

    /** [typed] = what the user ran; [output] = the gateway's text answer. null = not a picker. */
    fun from(typed: String, output: String): Picker? {
        val parsed = SlashCommands.parse(typed)
        if (parsed.name.isEmpty() || parsed.arg.isNotBlank()) return null
        val usage = usageRe.find(output) ?: return null
        if (usage.groupValues[1].lowercase() != parsed.name) return null
        val options = usage.groupValues[2].split('|').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (options.size < 2 || options.any { !tokenRe.matches(it) || it in PLACEHOLDERS }) return null

        val lines = output.lines()
        val usageLine = lines.indexOfFirst { usageRe.containsMatchIn(it) }
        // a wrapped usage line continues on the next physical line ("…|high|\nxhigh|max…>")
        var end = usageLine + 1
        while (end < lines.size && !lines[end - 1].contains('>') && lines[end].isNotBlank()) end++
        val headerLines = (lines.take(usageLine) + lines.drop(end)).dropLastWhile { it.isBlank() }.dropWhile { it.isBlank() }

        val current = headerLines.asSequence()
            .mapNotNull { statusRe.find(it)?.groupValues?.get(1)?.lowercase() }
            .firstOrNull { it in options }
        val labels = LABELS[parsed.name].orEmpty()
        return Picker(
            command = "/" + parsed.name,
            header = headerLines.joinToString("\n") { it.trim() },
            choices = options.map { Choice(value = it, label = labels[it] ?: it, current = it == current) },
        )
    }
}
