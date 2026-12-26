package com.karga.android.contract

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-65: the app calls no `session.`, `prompt.` or `message.` method that Hermes' session authority leaves out. A
 * gateway on the authority's wire (Hermes 1.0.0 and later, `session_authority` in `gateway.ready`) answers such a call
 * with -32601 however the declaration still lists it for the older wire: `session.compress` did so, and the context
 * sheet closed over a write that was never made. The authority's list is the `canonical_methods` of the newest pinned
 * cut (`testdata/contracts/hermes-declared`, Hermes' own `CANONICAL_METHODS`); every name the app's sources say as a
 * literal or through [generated] is one of three things: canonical; a call guarded for the older wire ([OLDER_WIRE],
 * each with its reason, and declared by a pinned Hermes); or not a call at all ([NOT_CALLS], with its reason). Anything
 * else fails, and so does a list entry that names nothing the sources say.
 */
class AuthorityMethodsGuardTest {

    /** The wire names the generated constants say, by constant. */
    private val generated: Map<String, String> by lazy {
        val text = File(repoRoot(), "karga-client-android/app/src/main/kotlin/com/karga/android/contract/generated/Contract.kt").readText()
        Regex("""const val ([A-Z_]+) = "([a-z_.]+)"""").findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** The newest pinned cut: its label, the authority's methods, and every method it declares. */
    private val newest: Map<String, List<String>> by lazy {
        val cuts = File(repoRoot(), "testdata/contracts/hermes-declared").listFiles { f -> f.name.startsWith("hermes-") && f.name.endsWith(".json") }.orEmpty()
        val byLabel = cuts.associateBy { it.name.removePrefix("hermes-").removeSuffix(".json") }
        val label = byLabel.keys.maxWithOrNull(compareBy({ it.split('.')[0].toInt() }, { it.split('.')[1].toInt() }, { it.split('.')[2].toInt() }))
            ?: error("no pinned cuts under testdata/contracts/hermes-declared")
        val cut = Json.parseToJsonElement(byLabel.getValue(label).readText()).jsonObject
        mapOf(
            "version" to listOf(label),
            "canonical" to cut.getValue("canonical_methods").jsonObject.keys.toList(),
            "methods" to cut.getValue("methods").jsonObject.keys.toList(),
        )
    }

    @Test
    fun `every session, prompt and message name the app says is the authority's, a guarded call for the older wire, or not a call`() {
        val said = sortedMapOf<String, MutableSet<String>>()
        val quoted = Regex(""""((?:session|prompt|message)\.[a-z_.]+)"""")
        val constant = Regex("""GatewayMethods\.([A-Z_]+)""")
        for (file in sources()) {
            quoted.findAll(file.readText()).forEach { said.getOrPut(it.groupValues[1]) { mutableSetOf() } += file.name }
            constant.findAll(file.readText()).forEach { match ->
                val name = generated[match.groupValues[1]] ?: error("GatewayMethods.${match.groupValues[1]} is not a constant the generated contract names")
                if (name.startsWith("session.") || name.startsWith("prompt.") || name.startsWith("message.")) said.getOrPut(name) { mutableSetOf() } += file.name
            }
        }
        val failures = mutableListOf<String>()
        for ((name, files) in said) {
            when {
                name in newest.getValue("canonical") -> Unit
                name in NOT_CALLS -> Unit
                name in OLDER_WIRE -> if (name !in newest.getValue("methods")) failures += "$name is listed for the older wire, but no pinned Hermes declares it"
                name in newest.getValue("methods") ->
                    failures += "$name (${files.joinToString()}) is called, and the authority's contract (Hermes ${newest.getValue("version").single()}) leaves it out: it is declared for the older wire only. Guard it for that wire and list it in OLDER_WIRE with its reason"
                else -> failures += "$name (${files.joinToString()}) is called, and no pinned Hermes declares it at all"
            }
        }
        for (name in OLDER_WIRE.keys + NOT_CALLS.keys) {
            if (name !in said) failures += "$name is listed, and the sources no longer say it: drop the entry"
        }
        assertTrue(failures.joinToString("\n", prefix = "of ${said.size} names the sources say, these are not the authority's:\n"), failures.isEmpty())
    }

    @Test
    fun `the pinned cuts tell the authority's wire from the older one`() {
        assertTrue("the newest cut has no canonical_methods: list the authority's names in this test, with their Hermes version", newest.getValue("canonical").isNotEmpty())
        assertTrue("session.mutate is the authority's write", "session.mutate" in newest.getValue("canonical"))
        assertTrue("session.compress is declared for the older wire only", "session.compress" in newest.getValue("methods") && "session.compress" !in newest.getValue("canonical"))
    }

    /** The app's own sources of the main set: everything under `java` and `kotlin` but the generated contract. */
    private fun sources(): List<File> {
        val root = File(repoRoot(), "karga-client-android/app/src/main")
        val generatedDir = File(root, "kotlin/com/karga/android/contract/generated").path
        return (root.resolve("java").walkTopDown() + root.resolve("kotlin").walkTopDown())
            .filter { it.isFile && it.extension == "kt" && !it.path.startsWith(generatedDir) }
            .toList()
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            if (File(dir, "AGENTS.md").isFile) return dir
            dir = dir.parentFile
        }
        error("cannot locate the repo root (AGENTS.md) from ${System.getProperty("user.dir")}")
    }

    private companion object {
        /**
         * The calls the app makes on the older wire alone, each behind a guard that keeps it from the authority's
         * socket, with why it is the older wire's.
         */
        val OLDER_WIRE: Map<String, String> = linkedMapOf(
            "session.compress" to "GatewayChatPort.compressContext: only where gateway.ready named no session_authority; the authority's write is session.mutate (operation compress) in ContextCompressRpc",
            "session.usage" to "GatewayChatPort.contextUsage (legacyUsage): the context counters, asked only where gateway.ready named no session_authority; on the authority's wire it is an event and a call the authority answers -32601, and the read is session.stats",
            "session.history" to "CronChannel.historyFor: the cron channel's rows on the older wire; out of scope of BL-65",
            "session.delete" to "StoredChatDeleteRpc.legacyMethod: the older gateway's verb, sent only when session.resume answered no desktop_protocol",
            "session.title" to "StoredChatRenameRpc.legacyMethod: the older gateway's verb, sent only when session.resume answered no desktop_protocol",
        )

        /**
         * The names the sources say that the app does not send on the authority's socket: an event's type compared, or a
         * client method that nothing calls.
         */
        val NOT_CALLS: Map<String, String> = linkedMapOf(
            "session.updated" to "GatewayClient: the type of an event whose payload may carry the chat's fences; never sent",
            "session.active_list" to "GatewayClient.sessionActiveList: a client method no screen calls (Hermes' sidecar serves it on either wire)",
            "session.most_recent" to "GatewayClient.sessionMostRecent: a client method no screen calls (Hermes' sidecar serves it on either wire)",
            "session.close" to "GatewayClient.sessionClose: a client method no screen calls; on the authority's wire it would answer -32601",
        )
    }
}
