package com.karga.android.domain

import com.karga.android.contract.generated.DispatchType
import com.karga.android.contract.generated.SlashExecResult

/** One row of the command menu. */
data class CommandItem(
    /** What the row shows in the name column, e.g. "/help". */
    val name: String,
    /** What picking the row inserts into the composer, e.g. "/help". */
    val insert: String,
    val description: String,
    /** "command" or "skill" when the gateway says. */
    val kind: String? = null,
    /** Whether the command takes arguments (then picking inserts "/name " instead of running it). */
    val takesArgs: Boolean = true,
)

/**
 * Slash-command semantics, mirrored from the reference client (hermes-agent
 * `apps/shared/src/slash.ts`): which drafts are commands, how a line splits into name
 * and argument, and what each `slash.exec` result type means.
 */
object SlashCommands {

    /** A slash COMMAND: `/` at position 0, a bare name, then whitespace or the end.
     *  `/usr/local` (second slash) and `run /clean` (not at 0) are prose. */
    private val commandRe = Regex("""^/[^\s/]*(?:\s|$)""")

    fun looksLikeCommand(text: String): Boolean = commandRe.containsMatchIn(text)

    data class Parsed(val name: String, val arg: String)

    /** Split `/name arg…` as the backend does: the name is lower-cased, the argument keeps its interior. */
    fun parse(command: String): Parsed {
        val m = Regex("""^(\S+)([\s\S]*)$""").find(command.trimStart('/')) ?: return Parsed("", "")
        return Parsed(name = m.groupValues[1].lowercase(), arg = m.groupValues[2].trim())
    }

    /**
     * A message that is a command the catalog (or its aliases) knows: only those get the command style — a typo
     * like `/foo` that the gateway rejects stays a normal message. [known] = lower-case names without the slash.
     */
    fun isKnownCommand(text: String, known: Set<String>): Boolean =
        looksLikeCommand(text) && parse(text).name.let { it.isNotEmpty() && it in known }

    /** Names that are commands before the catalog has loaded (the app handles /new and /reset itself). */
    val BUILT_IN_NAMES: Set<String> = setOf("new", "reset")

    /** The command menu is for a single-line draft that starts with `/`. */
    fun menuQuery(draft: String): String? = draft.takeIf { it.startsWith("/") && '\n' !in it }

    /** The draft after picking [item]: what it replaces from [replaceFrom], plus a space when it takes arguments. */
    fun apply(draft: String, item: CommandItem, replaceFrom: Int): String {
        val head = draft.substring(0, replaceFrom.coerceIn(0, draft.length))
        return head + item.insert + if (item.takesArgs) " " else ""
    }

    /** What the app does with a `slash.exec` result. */
    sealed interface Outcome {
        /** Plain worker / plugin output (and warnings) to show in the thread. */
        data class Output(val text: String) : Outcome

        /** Re-run as another command. */
        data class Alias(val target: String) : Outcome

        /** A skill / send command: show [display] as the user's message, submit [message] as the prompt. */
        data class SendPrompt(val display: String, val message: String, val notice: String?) : Outcome

        /** Put [message] in the composer for the user to edit. */
        data class Prefill(val message: String, val notice: String?) : Outcome
    }

    fun interpret(result: SlashExecResult, typed: String): Outcome = when (result.type) {
        DispatchType.ALIAS -> result.target?.takeIf { it.isNotBlank() }
            ?.let { Outcome.Alias(it) } ?: Outcome.Output(joined(result.output, result.warning))
        DispatchType.SKILL -> Outcome.SendPrompt(
            display = result.display?.takeIf { it.isNotBlank() } ?: typed,
            message = result.message.orEmpty().ifBlank { typed },
            notice = result.notice,
        )
        DispatchType.SEND -> Outcome.SendPrompt(
            display = result.display?.takeIf { it.isNotBlank() } ?: typed,
            message = result.message.orEmpty().ifBlank { typed },
            notice = result.notice,
        )
        DispatchType.PREFILL -> Outcome.Prefill(result.message.orEmpty(), result.notice)
        DispatchType.EXEC, DispatchType.PLUGIN, null -> Outcome.Output(joined(result.output ?: result.message, result.warning, result.notice))
    }

    private fun joined(vararg parts: String?): String =
        parts.filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
}

/**
 * Telegram's command menu (C1): the entries Hermes' own `telegram_menu_commands`
 * builder produced — the exact list, order and descriptions the gateway registers
 * with Telegram's setMyCommands. Served by the sidecar (`GET /v1/commands/menu`, a
 * read-only one-shot import of the builder with the Hermes venv); the app never
 * hardcodes or re-derives the list.
 */
data class TelegramMenuEntry(val name: String, val description: String)

/** Where [TelegramMenuEntry]s come from: the sidecar's signed menu route.
 *  null / [java.io.IOException] = unavailable → the caller falls back to the
 *  gateway's catalog menu (complete.slash), so an upstream rename can't take
 *  the menu down. */
fun interface TelegramMenuSource {
    @Throws(java.io.IOException::class)
    suspend fun fetch(): List<TelegramMenuEntry>?

    /** PF1-3b (docs/PROTOCOL.md §conditional requests, sidecar 70d2416): a
     *  fetch that can revalidate — the caller offers the ETag it stored with
     *  the last body (verbatim, quotes included) and distinguishes a fresh
     *  body + its current validator from a 304 ("the cached body is current",
     *  nothing to re-parse). The default is exactly today's behavior: no
     *  validator sent, no validator returned — old sources are unaffected. */
    @Throws(java.io.IOException::class)
    suspend fun fetchValidated(ifNoneMatch: String?): MenuFetch =
        MenuFetch.Fresh(fetch() ?: emptyList(), etag = null)
}

/** PF1-3b: one menu fetch outcome. [Fresh] carries the parsed entries and
 *  the response's ETag (null when the server sent none — never an error);
 *  [NotModified] is the 304 answer: keep the cached body untouched. */
sealed interface MenuFetch {
    data class Fresh(val entries: List<TelegramMenuEntry>, val etag: String?) : MenuFetch

    /** A 304: the stored ETag still names the current representation. */
    data object NotModified : MenuFetch
}

/** Payload → menu rows. Same entries, same order, same descriptions — this only
 *  prefixes "/" and asks the catalog which commands take arguments. */
object TelegramMenu {

    /** [entries] in payload order; [takesArgs] is asked per bare name (catalog answer, null = unknown). */
    fun items(entries: List<TelegramMenuEntry>, takesArgs: (String) -> Boolean?): List<CommandItem> =
        entries.map { e ->
            CommandItem(
                name = "/" + e.name,
                insert = "/" + e.name,
                description = e.description,
                takesArgs = takesArgs(e.name) ?: false, // unknown: run on pick, as Telegram sends it
            )
        }

    /** Prefix filtering over the payload, keeping payload order ("/re" → /restart, /reset…). */
    fun filter(entries: List<TelegramMenuEntry>, query: String): List<TelegramMenuEntry> {
        val prefix = "/" + query.trimStart('/').substringBefore(' ').lowercase()
        return entries.filter { ("/" + it.name).startsWith(prefix) }
    }
}

/**
 * The note shown when a new session lands: the shape of the Telegram reset message (header, diamond
 * bullets for model / provider / context, an optional tip line) filled from the gateway's own
 * `session.info` payload. Lines without data are left out; the tip is shown only when a payload carries one.
 */
object ResetNote {
    fun compose(header: String, model: String, provider: String, contextMax: Long?, contextSource: String?, tip: String? = null): String {
        val lines = mutableListOf(header)
        if (model.isNotBlank()) lines += "◆ Model: $model"
        if (provider.isNotBlank()) lines += "◆ Provider: $provider"
        if (contextMax != null && contextMax > 0) {
            val src = contextSource?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            lines += "◆ Context: ${formatTokens(contextMax)}$src"
        }
        tip?.takeIf { it.isNotBlank() }?.let { lines += "✦ Tip: $it" }
        return lines.joinToString("\n")
    }

    fun formatTokens(n: Long): String = when {
        n >= 1_000_000 -> "%.1fM tokens".format(java.util.Locale.US, n / 1_000_000.0)
        n >= 1_000 -> "%.0fk tokens".format(java.util.Locale.US, n / 1_000.0)
        else -> "$n tokens"
    }
}
