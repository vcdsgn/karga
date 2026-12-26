package com.karga.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-27: every flow the app exposes has a reader. A property of type Flow, StateFlow or SharedFlow that is visible
 * outside its class (so neither private nor protected) and is not an override — the member it overrides is the one
 * counted — in `ui/`, `notify/`, `net/`, `stt/`, `audio/` and `ClientRuntime.kt` must be read somewhere in `src/main`:
 * as `.name` on a receiver the scan places as its type, or as a type derived from that, or on one it cannot place
 * (for the benefit of the doubt); or bare in its own file, as a class reads its own member. What has no reader is in
 * [NO_READER] with its reason. A listed member that gained a reader, or that is gone, fails too: the list is what the
 * app still owes.
 *
 * A source scan reads text, not types: a flow read only by its own class counts as read. What it catches is a flow
 * declared for others that no screen, service or runtime collects.
 */
class EveryFlowHasACollectorTest {
    private val root: File = file("app/src/main/java/com/karga/android")
    private val folders = listOf("ui", "notify", "net", "stt", "audio")
    private val inScope: List<File> = folders.flatMap { File(root, it).walkTopDown().filter { f -> f.extension == "kt" }.toList() } + File(root, "ClientRuntime.kt")

    /** A flow property: its file, the type whose braces hold it, its name, and whether its own file reads it bare. */
    private data class Member(val file: File, val type: String, val name: String, val bare: Boolean)

    private val declaration = Regex("""^[ \t]*((?:@[\w.]+(?:\([^)]*\))?\s+)|(?:\w+\s+)+)?(?:val|var)\s+(\w+)\s*:\s*(.*)$""")
    private val flow = Regex("""\b(?:MutableStateFlow|MutableSharedFlow|StateFlow|SharedFlow|Flow)<""")
    private val hidden = Regex("""\b(private|protected|override)\b""")
    private val header = Regex("""^[ \t]*(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:(?:public|internal|private|protected)\s+)?(?:abstract |open |sealed |data |inner |enum |value |fun )*(?:class|interface|object)\s+(\w+)""", RegexOption.MULTILINE)

    /** One file's code with its comments out, and what it declares: values by name and type, types by supertypes. */
    private inner class Source(val file: File, val code: String) {
        private val typed = Regex("""(?:\b(?:val|var)\s+(\w+)\s*:\s*|[,(]\s*(\w+)\s*:\s*)([\w.]+)""").findAll(code).associate { (it.groupValues[1] + it.groupValues[2]) to it.groupValues[3].substringAfterLast('.') }

        /** Values built by a constructor, `val x = Type(` or `val x = a.b.Type(`. */
        private val built = Regex("""\b(?:val|var)\s+(\w+)\s*=\s*(?:[\w.]+\.)?([A-Z]\w*)\(""").findAll(code).associate { it.groupValues[1] to it.groupValues[2] }

        /** Values built by a call, `val x = anything.name(`: what the call returns says what they are. */
        private val called = Regex("""\b(?:val|var)\s+(\w+)\s*=\s*(?:[\w.]+\.)?([a-z]\w*)\(""").findAll(code).associate { it.groupValues[1] to it.groupValues[2] }

        /** What each function here returns, by simple name. */
        val returns: Map<String, String> = Regex("""\bfun\s+(\w+)\s*\([^)]*\)\s*:\s*([\w.]+)""").findAll(code).associate { it.groupValues[1] to it.groupValues[2].substringAfterLast('.') }
        private val headers = header.findAll(code).map { it.range.first to it.groupValues[1] }.toList()

        /** The supertypes of every type declared here, by simple name. */
        val supers: Map<String, Set<String>> = headers.associate { (at, name) ->
            val rest = code.substring(at).substringBefore('\n').substringAfter(name)
            // past a constructor's parentheses, to the list after the colon
            val open = rest.indexOf('(')
            val close = if (open >= 0) rest.indexOf(')', open) else -1
            val colon = if (close >= 0) rest.indexOf(':', close) else rest.indexOf(':')
            val list = if (colon >= 0) rest.substring(colon + 1).substringBefore('{') else ""
            name to list.split(',').map { it.trim().substringBefore('<').substringAfterLast('.') }.filter { it.isNotEmpty() }.toSet()
        }

        /**
         * Where the declaration at [at] ends: at the brace that closes its body, or at its line's end when it has
         * none (a class of parameters alone). The body's brace is the first one outside the constructor's parentheses.
         */
        private fun declarationEnd(at: Int): Int {
            var parentheses = 0
            var i = at
            while (i < code.length) {
                val c = code[i]
                if (c == '(') parentheses++
                if (c == ')') parentheses--
                if (parentheses == 0 && c == '{') {
                    var braces = 0
                    for (j in i until code.length) {
                        if (code[j] == '{') braces++
                        if (code[j] == '}' && --braces == 0) return j
                    }
                    return code.length
                }
                if (parentheses == 0 && c == '\n') return i
                i++
            }
            return code.length
        }

        /** The type whose declaration holds [index]: the innermost, as a class nested in another ends before the rest of its owner. */
        fun enclosing(index: Int): String? = headers.filter { (at, _) -> at <= index && index <= declarationEnd(at) }.minByOrNull { declarationEnd(it.first) }?.second

        /**
         * Whether a value named [receiver] here is of type [declared], or of a type that derives from it; null when the
         * scan cannot say what the receiver is. A value built by a call is what the call returns, as far as this file says.
         */
        fun places(receiver: String, declared: String, derived: (String) -> Set<String>, returns: Map<String, String>): Boolean? {
            val type = typed[receiver] ?: built[receiver] ?: called[receiver]?.let { returns[it] } ?: return if (receiver in called) false else null
            return type == declared || declared in derived(type)
        }

        /** Whether [name] is read bare in this file outside the line at [declaration], as a class reads its own member: `name.value`; a local of the same name is no read. */
        fun readsBare(name: String, declaration: Int): Boolean {
            val lineEnd = code.indexOf('\n', declaration).takeIf { it >= 0 } ?: code.length
            // another declaration of it (an override) is not a read
            return Regex("""(?<![\w.])(?<!val )(?<!var )${Regex.escape(name)}\s*\.""").containsMatchIn(code.removeRange(declaration, lineEnd))
        }
    }

    private fun sources(): List<Source> = root.walkTopDown().filter { it.extension == "kt" }.toList().map { Source(it, withoutComments(it.readText())) }

    /** Block comments go, keeping their lines; a line comment goes when it starts a word. */
    private fun withoutComments(text: String): String = text
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)) { m -> "\n".repeat(m.value.count { it == '\n' }) }
        .replace(Regex("""(?m)(^|\s)//[^\n]*""")) { m -> m.groupValues[1] }

    /** The flow properties the scope declares for others. */
    private fun members(sources: List<Source>): List<Member> = buildList {
        for (source in sources.filter { it.file in inScope }) {
            val lines = source.code.lines()
            lines.forEachIndexed { i, line ->
                val m = declaration.find(line) ?: return@forEachIndexed
                if (hidden.containsMatchIn(m.groupValues[1])) return@forEachIndexed
                if (!flow.containsMatchIn(m.groupValues[3] + " " + lines.getOrNull(i + 1).orEmpty())) return@forEachIndexed
                val at = source.code.indexOf(line)
                val declared = source.enclosing(at) ?: return@forEachIndexed
                val name = m.groupValues[2]
                add(Member(source.file, declared, name, source.readsBare(name, at)))
            }
        }
    }

    /** Every type with all it derives from, through the declarations the sources hold. */
    private fun derived(sources: List<Source>): (String) -> Set<String> {
        val direct = sources.flatMap { it.supers.entries }.groupBy({ it.key }, { it.value }).mapValues { (_, v) -> v.flatten().toSet() }
        val cache = mutableMapOf<String, Set<String>>()
        fun ancestors(type: String, seen: MutableSet<String>): Set<String> {
            direct[type].orEmpty().forEach { if (seen.add(it)) ancestors(it, seen) }
            return seen
        }
        return { type -> cache.getOrPut(type) { ancestors(type, mutableSetOf()) } }
    }

    /** Whether [member] is read anywhere: `.name` or `?.name` on a receiver of its type, of a type derived from it, or of one the scan cannot place; `::name`; or bare in its own file. */
    private fun read(member: Member, sources: List<Source>): Boolean {
        if (member.bare) return true
        val derived = derived(sources)
        val returns = sources.flatMap { it.returns.toList() }.toMap()
        val access = Regex("""\b(\w+)\s*\?\.\s*${Regex.escape(member.name)}\b(?!\s*\()""")
        val plain = Regex("""\b(\w+)\s*\.\s*${Regex.escape(member.name)}\b(?!\s*\()""")
        val reference = Regex("""::${Regex.escape(member.name)}\b""")
        fun placed(source: Source, m: MatchResult): Boolean {
            val receiver = m.groupValues[1]
            return receiver == "this" || receiver == "super" || (source.places(receiver, member.type, derived, returns) ?: true)
        }
        return sources.any { source ->
            reference.containsMatchIn(source.code) || access.findAll(source.code).any { placed(source, it) } || plain.findAll(source.code).any { placed(source, it) }
        }
    }

    /**
     * The flows with no reader, each with its reason: the file from the package's root, and the member's name.
     * BL-44 takes them away; until then each is declared for a reader that is not there.
     */
    private val NO_READER: Map<Pair<String, String>, String> = mapOf(
        "net/CronChannel.kt" to "banner" to "BL-44: the cron channel's banner has no reader",
        "net/CronChannel.kt" to "unread" to "BL-44: the cron channel's unread count has no reader",
        "net/CronChannel.kt" to "lastDelivery" to "BL-44: the cron channel's last delivery, for the drawer and the banner, has no reader",
        "net/CronChannel.kt" to "fence" to "BL-44: the cron channel's fence line has no reader",
    )

    @Test
    fun `every flow the app exposes has a reader`() {
        val sources = sources()
        val members = members(sources)
        val declared = members.map { it.file.relativeTo(root).path to it.name }.toSet()
        val failures = mutableListOf<String>()
        for (member in members) {
            val where = member.file.relativeTo(root).path to member.name
            if (read(member, sources)) {
                NO_READER[where]?.let { reason -> failures += "${where.first}: '${where.second}' is listed with no reader ($reason), but it is read: drop the entry" }
            } else if (NO_READER[where] == null) {
                failures += "${where.first}: '${where.second}' of ${member.type} is a flow nobody reads in src/main: read it, or list it here with its reason"
            }
        }
        for (left in NO_READER.keys) {
            if (left !in declared) failures += "${left.first}: '${left.second}' is listed with no reader, but no such flow is declared there: drop the entry"
        }
        assertTrue(failures.joinToString("\n", prefix = "${failures.size} flow(s) with no reader, or listed wrongly:\n"), failures.isEmpty())
    }

    private fun file(path: String): File {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, path).takeIf { it.exists() }?.let { return it }
            dir = dir.parentFile
        }
        error("cannot locate $path")
    }
}
