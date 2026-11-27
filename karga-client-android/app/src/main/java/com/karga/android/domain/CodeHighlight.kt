package com.karga.android.domain

/**
 * Syntax colours for a code block in a reply (F34.01, Figma `Code block`). Pure Kotlin, so it is tested without a
 * device. It is a reader's highlighter, not a parser: it colours what helps the eye (the command, its flags, strings,
 * comments, keywords) and leaves everything else in the text colour. Unknown text is never dropped or reordered: the
 * spans only point into the code, which is drawn exactly as sent.
 */
object CodeHighlight {

    enum class Kind { Function, Property, String, Keyword, Variable, Operator, Comment }

    data class Span(val start: Int, val end: Int, val kind: Kind)

    private val SHELL_LANGS = setOf("sh", "bash", "shell", "zsh", "console", "terminal", "shellsession", "fish")
    private val HASH_COMMENT_LANGS = SHELL_LANGS + setOf("python", "py", "ruby", "rb", "yaml", "yml", "toml", "ini", "conf", "dockerfile", "make", "makefile", "r", "perl")

    private val KEYWORDS = setOf(
        "if", "else", "elif", "for", "while", "do", "done", "then", "fi", "case", "esac", "in", "return", "break", "continue",
        "fun", "val", "var", "class", "object", "interface", "when", "is", "as", "import", "package", "private", "public",
        "internal", "override", "suspend", "data", "sealed", "enum", "const", "let", "function", "def", "lambda", "async",
        "await", "yield", "try", "catch", "finally", "throw", "raise", "except", "with", "from", "new", "this", "self",
        "true", "false", "null", "None", "True", "False", "nil", "struct", "impl", "fn", "pub", "mut", "use", "mod",
        "match", "type", "export", "default", "static", "void", "int", "string", "bool", "go", "defer", "select",
        "SELECT", "FROM", "WHERE", "INSERT", "UPDATE", "DELETE", "JOIN", "ON", "AND", "OR", "NOT", "CREATE", "TABLE",
    )

    /** Commands a fence with no language tag is recognised by, as a shell session. */
    private val SHELL_WORDS = setOf(
        "sudo", "cd", "ls", "cat", "echo", "export", "git", "ssh", "scp", "curl", "wget", "apt", "apt-get", "brew", "npm",
        "npx", "pnpm", "yarn", "pip", "pip3", "python", "python3", "cargo", "make", "docker", "kubectl", "systemctl",
        "journalctl", "mkdir", "rm", "cp", "mv", "chmod", "chown", "grep", "find", "tar", "unzip", "adb", "rex", "hermes",
        "karga", "tailscale", "./gradlew", "gradle", "node", "go", "rustup", "source", "which", "touch", "ln", "sed", "awk",
    )

    fun highlight(code: String, language: String?): List<Span> {
        val lang = language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val shell = lang in SHELL_LANGS || (lang == null && looksLikeShell(code))
        return if (shell) shell(code) else general(code, hashComments = lang in HASH_COMMENT_LANGS)
    }

    private fun looksLikeShell(code: String): Boolean {
        val first = code.lineSequence().map { it.trim().removePrefix("$ ") }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return code.trimStart().startsWith("#")
        return first.substringBefore(' ') in SHELL_WORDS
    }

    /** One shell line at a time: the first word of each command is the command; `-x`/`--long` its flags. */
    private fun shell(code: String): List<Span> {
        val spans = mutableListOf<Span>()
        var lineStart = 0
        for (line in code.split('\n')) {
            shellLine(line, lineStart, spans)
            lineStart += line.length + 1
        }
        return spans
    }

    private fun shellLine(line: String, offset: Int, spans: MutableList<Span>) {
        var i = 0
        var commandNext = true
        // a prompt is not part of the command
        if (line.startsWith("$ ")) {
            spans += Span(offset, offset + 1, Kind.Comment)
            i = 2
        }
        while (i < line.length) {
            val c = line[i]
            when {
                c.isWhitespace() -> i++
                c == '#' && (i == 0 || line[i - 1].isWhitespace()) -> {
                    spans += Span(offset + i, offset + line.length, Kind.Comment)
                    return
                }
                c == '"' || c == '\'' -> {
                    val end = closing(line, i, c)
                    spans += Span(offset + i, offset + end, Kind.String)
                    i = end
                    commandNext = false
                }
                c == '$' -> {
                    val end = variableEnd(line, i)
                    spans += Span(offset + i, offset + end, Kind.Variable)
                    i = end
                    commandNext = false
                }
                c == '|' || c == '&' || c == ';' || c == '>' || c == '<' -> {
                    var end = i + 1
                    while (end < line.length && line[end] in "|&>") end++
                    spans += Span(offset + i, offset + end, Kind.Operator)
                    i = end
                    // a pipe or a chain starts the next command; a redirect's target is not a command
                    commandNext = c == '|' || c == '&' || c == ';'
                }
                else -> {
                    var end = i
                    while (end < line.length && !line[end].isWhitespace() && line[end] !in "|&;<>\"'") end++
                    val word = line.substring(i, end)
                    val kind = when {
                        commandNext && word != "\\" -> if (word in KEYWORDS) Kind.Keyword else Kind.Function
                        word.startsWith("-") && word.length > 1 -> Kind.Property
                        word in KEYWORDS -> Kind.Keyword
                        else -> null
                    }
                    if (kind != null) spans += Span(offset + i, offset + end, kind)
                    // `sudo git …`, `if x then cmd`: the next word is still a command
                    commandNext = word == "sudo" || word == "then" || word == "do" || word == "else" || word == "exec" ||
                        (commandNext && word.contains('=') && !word.startsWith("-"))
                    i = end
                }
            }
        }
    }

    private fun closing(text: String, start: Int, quote: Char): Int {
        var i = start + 1
        while (i < text.length) {
            if (text[i] == '\\' && quote != '\'') i += 2
            else if (text[i] == quote) return i + 1
            else i++
        }
        return text.length
    }

    private fun variableEnd(text: String, start: Int): Int {
        if (start + 1 < text.length && text[start + 1] == '{') {
            val close = text.indexOf('}', start + 2)
            return if (close < 0) text.length else close + 1
        }
        var i = start + 1
        while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
        return if (i == start + 1 && i < text.length && text[i] in "?!@#*$0123456789") i + 1 else i
    }

    private val WORD = Regex("""[A-Za-z_][A-Za-z0-9_]*""")

    /** Other languages: comments, strings, numbers, keywords, a name followed by `(` as a call. */
    private fun general(code: String, hashComments: Boolean): List<Span> {
        val spans = mutableListOf<Span>()
        var i = 0
        while (i < code.length) {
            val c = code[i]
            val next = code.getOrNull(i + 1)
            when {
                c == '/' && next == '/' || (hashComments && c == '#') || (c == '-' && next == '-' && code.getOrNull(i + 2) == ' ') -> {
                    val end = code.indexOf('\n', i).let { if (it < 0) code.length else it }
                    spans += Span(i, end, Kind.Comment)
                    i = end
                }
                c == '/' && next == '*' -> {
                    val end = code.indexOf("*/", i + 2).let { if (it < 0) code.length else it + 2 }
                    spans += Span(i, end, Kind.Comment)
                    i = end
                }
                c == '"' || c == '\'' || c == '`' -> {
                    val end = closing(code, i, c)
                    spans += Span(i, end, Kind.String)
                    i = end
                }
                c.isDigit() && (i == 0 || !code[i - 1].isLetterOrDigit() && code[i - 1] != '_') -> {
                    var end = i
                    while (end < code.length && (code[end].isLetterOrDigit() || code[end] == '.' || code[end] == '_')) end++
                    spans += Span(i, end, Kind.String)
                    i = end
                }
                c.isLetter() || c == '_' -> {
                    val word = WORD.matchAt(code, i)?.value ?: c.toString()
                    val end = i + word.length
                    var after = end
                    while (after < code.length && code[after] == ' ') after++
                    val kind = when {
                        word in KEYWORDS -> Kind.Keyword
                        after < code.length && code[after] == '(' -> Kind.Function
                        i > 0 && code[i - 1] == '.' -> Kind.Property
                        else -> null
                    }
                    if (kind != null) spans += Span(i, end, kind)
                    i = end
                }
                c == '$' || c == '@' -> {
                    val end = variableEnd(code, i).coerceAtLeast(i + 1)
                    spans += Span(i, end, Kind.Variable)
                    i = end
                }
                c in "=+-*/%<>!&|^~?:" -> {
                    spans += Span(i, i + 1, Kind.Operator)
                    i++
                }
                else -> i++
            }
        }
        return spans
    }
}
