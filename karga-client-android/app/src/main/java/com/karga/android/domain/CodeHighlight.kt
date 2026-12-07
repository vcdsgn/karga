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
        val spans = ArrayList<Span>()
        read(code, 0, language, isShell(code, language), spans)
        return spans
    }

    /**
     * Colours for one block that grows, as a block does while its reply streams. A whole read costs time in the
     * block's length (33 ms for 16 Ki characters on a 2018 phone on Android 10, on every delta); a session keeps what it read before
     * the last line break it reached outside a string or a block comment and reads again only from there, so a delta
     * costs time in what was appended. The result is [highlight]'s for every text: what was read before that line
     * break was closed before it without looking past it, so a read that starts there sees what a whole read sees.
     * Text that is not an append of the previous one (another block drawn in the same place, another language tag)
     * is read whole.
     */
    class Session {
        private var seen = ""
        private var language: String? = null
        private var shell = false
        private val spans = ArrayList<Span>()

        /** a line start of the last text that its read reached with nothing open: where the next append is read from */
        private var resume = 0

        /** characters read by the last call: what a delta costs (tested) */
        internal var readLast = 0
            private set

        fun highlight(code: String, language: String?): List<Span> {
            val shell = isShell(code, language)
            if (code.length < seen.length || !code.startsWith(seen) || language != this.language || shell != this.shell) {
                seen = ""
                spans.clear()
                resume = 0
                this.language = language
                this.shell = shell
            }
            while (spans.isNotEmpty() && spans.last().start >= resume) spans.removeAt(spans.size - 1)
            val from = resume
            resume = read(code, from, language, shell, spans)
            readLast = code.length - from
            seen = code
            return spans.toList()
        }
    }

    private fun read(code: String, from: Int, language: String?, shell: Boolean, spans: MutableList<Span>): Int {
        val lang = language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return if (shell) readShell(code, from, spans) else general(code, lang in HASH_COMMENT_LANGS, from, spans)
    }

    private fun isShell(code: String, language: String?): Boolean {
        val lang = language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return lang in SHELL_LANGS || (lang == null && looksLikeShell(code))
    }

    private fun looksLikeShell(code: String): Boolean {
        val first = code.lineSequence().map { it.trim().removePrefix("$ ") }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return code.trimStart().startsWith("#")
        return first.substringBefore(' ') in SHELL_WORDS
    }

    /** One shell line at a time: the first word of each command is the command; `-x`/`--long` its flags. */
    private fun readShell(code: String, from: Int, spans: MutableList<Span>): Int {
        var lineStart = from
        for (line in code.substring(from).split('\n')) {
            shellLine(line, lineStart, spans)
            lineStart += line.length + 1
        }
        // every line starts fresh, so the next append is read from the last line break (the end, when the code ends
        // with one): a last line without a break is read again with what follows it
        return maxOf(from, code.lastIndexOf('\n') + 1)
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

    /**
     * Other languages: comments, strings, numbers, keywords, a name followed by `(` as a call. Read from [from], a
     * line start; returns the last line start reached with nothing open (a string or a block comment that runs over
     * a line break keeps the lines inside it from counting).
     */
    private fun general(code: String, hashComments: Boolean, from: Int, spans: MutableList<Span>): Int {
        var i = from
        var resume = from
        while (i < code.length) {
            if (i > from && code[i - 1] == '\n') resume = i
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
        return resume
    }
}
