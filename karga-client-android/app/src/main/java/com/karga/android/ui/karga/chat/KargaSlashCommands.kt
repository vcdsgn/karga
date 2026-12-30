package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.CommandCatalogMeta
import com.karga.android.contract.generated.CommandsCatalogResult
import com.karga.android.domain.SlashCommands
import com.karga.android.ui.chat.TypedChatController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Slash commands in the composer (Figma F20), wired the way Hermes Desktop wires them: the palette offers what
 * `complete.slash` completes and `commands.catalog` allows a chat client; Send runs the command through Hermes
 * (`slash.exec`, then `command.dispatch` for what its worker does not serve) and follows the directive that comes
 * back. The gate below is a port of Hermes Desktop's (`apps/desktop/src/lib/desktop-slash-commands.ts`): nothing
 * here decides what a command does, and nothing is hard-coded that Hermes already says.
 */

/** A command name as the catalog keys it: no slash, lower case. */
internal fun commandKey(name: String): String = name.trim().trimStart('/').lowercase()

/** Hermes' catalog for a chat client (`commands.catalog`), reduced to what Karga asks of it. */
internal class KargaSlashCatalog(
    /** The registry's commands by name (an alias is not listed here on its own). */
    private val commands: Map<String, CommandCatalogMeta>,
    /** Alias to canonical name, both keyed as [commandKey] does. */
    private val canon: Map<String, String>,
) {
    /** The command an alias names; [name] itself when it is no alias. */
    fun canonical(name: String): String = canon[name]?.let(::commandKey)?.takeIf { it.isNotEmpty() } ?: name

    fun isAlias(name: String): Boolean = canonical(name) != name

    /** The registry's entry for a command (an alias is followed): null for a skill, a quick or plugin command, or an unknown name. */
    fun meta(name: String): CommandCatalogMeta? = commands[canonical(name)]

    companion object {
        /** What a gate sees before the catalog has arrived: every name is an ordinary command. */
        val NONE = KargaSlashCatalog(emptyMap(), emptyMap())
    }
}

internal fun slashCatalogOf(catalog: CommandsCatalogResult): KargaSlashCatalog = KargaSlashCatalog(
    commands = catalog.commands.orEmpty().mapKeys { (name, _) -> commandKey(name) },
    canon = catalog.canon.orEmpty().mapKeys { (alias, _) -> commandKey(alias) }.mapValues { (_, target) -> commandKey(target) },
)

/** What Karga does with a command sent from the composer (F20). */
internal sealed interface KargaCommandRoute {
    /** Karga opens its own model sheet (F18.02), where Hermes Desktop opens its picker. */
    data object ModelSheet : KargaCommandRoute

    /** Hermes runs it. */
    data object Gateway : KargaCommandRoute

    /** It stays off the server; [notice] says why. */
    data class Refused(val notice: String) : KargaCommandRoute

    /**
     * `/new` (and its aliases `/reset`, `/clear`): Karga's own New chat, as Hermes Desktop runs it (`action('new')`).
     * Sent to Hermes it started a fresh session behind the chat still on screen (V, 2026-11-27: "it behaves like
     * telegram chat and mixes the new session inside the previous session").
     */
    data object NewChat : KargaCommandRoute

    /** `/stop`: Karga's own Stop on the running reply, as Desktop runs it (`action('stop')`). */
    data object Stop : KargaCommandRoute
}

/** Desktop's local actions Karga has its own control for: the command does what the control does. */
private val KARGA_NEW_CHAT_COMMANDS = setOf("new", "reset", "clear")
private const val KARGA_STOP_COMMAND = "stop"

/** `/model`: Karga's own sheet, so the palette offers it although the catalog marks it for the client. */
private const val KARGA_MODEL_COMMAND = "model"

/**
 * Never asked for from Karga, whatever the catalog says or whether it has arrived: a gateway restart and a Hermes
 * update are server operations, not a chat command (Hermes Desktop keeps both off its exec path as well).
 */
private val KARGA_NEVER_FORWARDED = setOf("restart", "update")

/**
 * Commands Hermes answers as an ordinary turn, which Karga's own controls already cover (undo and retry on a reply,
 * steer and queue while one runs). They run when typed; the palette does not repeat the buttons.
 */
private val KARGA_BUTTONED_COMMANDS = setOf("undo", "retry", "steer", "queue")

/** The catalog dispositions that keep a command off a chat client (`CommandDef(desktop=…)` in Hermes' registry). */
private val KARGA_UNAVAILABLE_DISPOSITIONS = setOf("advanced", "composer-voice", "messaging", "settings", "terminal")

private val WHITESPACE = Regex("\\s+")

/**
 * The gate for a command that was sent. A command Hermes keeps for its terminal, its settings or messaging platforms
 * is not forwarded, unless the catalog names the typed subcommand as one a chat client may run. Unknown to the catalog
 * (a skill, a quick or plugin command) it goes to Hermes, which answers for itself.
 */
internal fun routeSlashCommand(name: String, arg: String, catalog: KargaSlashCatalog): KargaCommandRoute {
    val canonical = catalog.canonical(name)
    val shown = "/$canonical"
    if (canonical in KARGA_NEVER_FORWARDED) return KargaCommandRoute.Refused(KargaSlashCopy.neverForwarded(canonical, shown))
    if (canonical == KARGA_MODEL_COMMAND) return KargaCommandRoute.ModelSheet
    if (canonical in KARGA_NEW_CHAT_COMMANDS || name.lowercase() in KARGA_NEW_CHAT_COMMANDS) return KargaCommandRoute.NewChat
    if (canonical == KARGA_STOP_COMMAND) return KargaCommandRoute.Stop
    val meta = catalog.meta(canonical) ?: return KargaCommandRoute.Gateway
    val allowed = meta.desktopSubcommands
    val first = arg.trim().split(WHITESPACE).firstOrNull()?.lowercase().orEmpty()
    val disposition = meta.desktop?.takeIf { it in KARGA_UNAVAILABLE_DISPOSITIONS }
    if (disposition != null) {
        if (allowed != null && allowed.any { it.equals(first, ignoreCase = true) }) return KargaCommandRoute.Gateway
        return KargaCommandRoute.Refused(KargaSlashCopy.unavailable(disposition, shown))
    }
    // a family narrowed for chat clients: the first word typed must be one of its subcommands
    if (allowed != null) return KargaSlashCopy.subcommandGate(shown, first, allowed)?.let(KargaCommandRoute::Refused) ?: KargaCommandRoute.Gateway
    return KargaCommandRoute.Gateway
}

/**
 * Whether the palette offers a command: Hermes Desktop's discovery gate. An alias and a command with its own button
 * stay out, as do a command kept for Hermes' terminal or settings, one another client owns (`hidden`), and a family
 * narrowed to no subcommand here. `/model` is Karga's own. A skill, a quick or plugin command the server lists is
 * offered.
 */
internal fun suggestedSlashCommand(name: String, catalog: KargaSlashCatalog): Boolean {
    if (name in KARGA_BUTTONED_COMMANDS || catalog.isAlias(name)) return false
    if (name == KARGA_MODEL_COMMAND) return true
    val meta = catalog.meta(name) ?: return true
    // a family the registry narrowed to no subcommand for chat clients is not offered either
    val narrowedToNothing = meta.desktopSubcommands?.isEmpty() == true
    return meta.desktop !in KARGA_UNAVAILABLE_DISPOSITIONS && meta.desktop != "hidden" && !narrowedToNothing
}

/**
 * The palette's rows for a draft (F20.02): nothing for a draft that is not one slash token; otherwise what the
 * server completed, through the gate above. Names that start with what was typed come first; the server's order
 * (its usage ranking) holds within each group.
 */
internal fun offeredCommands(items: List<KargaCommand>, catalog: KargaSlashCatalog, typed: String): List<KargaCommand> {
    if (!typed.startsWith("/") || typed.any { it.isWhitespace() }) return emptyList()
    val prefix = commandKey(typed)
    val offered = items.filter { item ->
        val name = commandKey(item.name)
        name.isNotEmpty() && name.none { it.isWhitespace() } && suggestedSlashCommand(name, catalog)
    }
    return offered.filter { commandKey(it.name).startsWith(prefix) } + offered.filter { !commandKey(it.name).startsWith(prefix) }
}


/** The chat's goal as Hermes reports it (F20.04). */
enum class KargaGoalStatus { Active, Paused, Waiting, Done }

data class KargaGoal(val status: KargaGoalStatus, val title: String) {
    val paused: Boolean get() = status == KargaGoalStatus.Paused
}

/** What a text of Hermes' says about the chat's goal. */
internal sealed interface GoalRead {
    /** It says nothing about the goal. */
    data object Unchanged : GoalRead

    /** There is no goal. */
    data object None : GoalRead

    data class Found(val goal: KargaGoal) : GoalRead
}

/**
 * Reads the lines Hermes prints for a goal (`gateway/slash_commands_goals.py`), as Hermes Desktop reads them
 * (`apps/desktop/src/store/goals.ts`, `nextGoalFromText`): only the first line counts.
 */
internal fun goalFromText(text: String, previous: KargaGoal?): GoalRead {
    val line = text.replace("\r", "").trim().lineSequence().firstOrNull()?.trim().orEmpty()
    if (line.isEmpty()) return GoalRead.Unchanged
    if (GOAL_GONE.any { it.containsMatchIn(line) }) return GoalRead.None

    fun title(pattern: Regex): String = pattern.find(line)?.groupValues?.get(1)?.trim().orEmpty()
    val set = title(GOAL_SET)
    val active = title(GOAL_ACTIVE)
    val resumed = title(GOAL_RESUMED)
    if (set.isNotEmpty() || active.isNotEmpty() || resumed.isNotEmpty()) {
        return GoalRead.Found(KargaGoal(KargaGoalStatus.Active, set.ifEmpty { active.ifEmpty { resumed } }))
    }
    val waiting = title(GOAL_WAITING)
    if (waiting.isNotEmpty()) return GoalRead.Found(KargaGoal(KargaGoalStatus.Waiting, waiting))
    val paused = title(GOAL_PAUSED)
    if (paused.isNotEmpty()) return GoalRead.Found(KargaGoal(KargaGoalStatus.Paused, paused))
    val done = title(GOAL_DONE)
    if (done.isNotEmpty()) return GoalRead.Found(KargaGoal(KargaGoalStatus.Done, done))

    fun continuing(status: KargaGoalStatus, pattern: Regex): GoalRead? =
        if (pattern.containsMatchIn(line)) GoalRead.Found(KargaGoal(status, previous?.title ?: STANDING_GOAL)) else null
    return continuing(KargaGoalStatus.Active, CONTINUING)
        ?: continuing(KargaGoalStatus.Waiting, PARKED)
        ?: continuing(KargaGoalStatus.Paused, GOAL_PAUSED_LINE)
        ?: continuing(KargaGoalStatus.Done, ACHIEVED)
        ?: GoalRead.Unchanged
}

private const val STANDING_GOAL = "Standing goal"
private val GOAL_GONE = listOf(
    Regex("^No active goal\\b", RegexOption.IGNORE_CASE),
    Regex("^No goal (?:set|to resume)\\b", RegexOption.IGNORE_CASE),
    Regex("^✓ Goal cleared\\b"),
)
private val GOAL_SET = Regex("^⊙ Goal set(?:\\s*\\([^)]*\\))?:\\s*(.+)$")
private val GOAL_ACTIVE = Regex("^⊙ Goal\\s*\\([^)]*active[^)]*\\):\\s*(.+)$")
private val GOAL_RESUMED = Regex("^▶ Goal resumed:\\s*(.+)$")
private val GOAL_WAITING = Regex("^⏳ Goal\\s*\\([^)]*(?:parked|active)[^)]*\\):\\s*(.+)$")
private val GOAL_PAUSED = Regex("^⏸ Goal(?:\\s*\\([^)]*\\)| paused)?:\\s*(.+)$")
private val GOAL_DONE = Regex("^✓ Goal done\\s*\\([^)]*\\):\\s*(.+)$")
private val CONTINUING = Regex("^↻ Continuing toward goal\\b", RegexOption.IGNORE_CASE)
private val PARKED = Regex("^⏳ Goal parked\\b", RegexOption.IGNORE_CASE)
private val GOAL_PAUSED_LINE = Regex("^⏸ Goal paused\\b", RegexOption.IGNORE_CASE)
private val ACHIEVED = Regex("^✓ Goal achieved\\b", RegexOption.IGNORE_CASE)

/** The goal banner's words (F20.04). */
internal object KargaGoalCopy {
    const val PAUSE = "Pause"
    const val RESUME = "Resume"

    /** "Goal · <title>". The frame's "0/3" is sample progress: Hermes reports no number, so none is shown. */
    fun banner(goal: KargaGoal): String = "Goal · ${goal.title}"

    /** Pause while Hermes works on the goal or holds it; Resume while it is paused; nothing once it is done. */
    fun action(goal: KargaGoal): String? = when (goal.status) {
        KargaGoalStatus.Active, KargaGoalStatus.Waiting -> PAUSE
        KargaGoalStatus.Paused -> RESUME
        KargaGoalStatus.Done -> null
    }
}

/** What Karga says about a command it did not run: Hermes Desktop's sentences, where it has them. */
internal object KargaSlashCopy {
    /** `UNAVAILABLE_MESSAGE.terminal`, verbatim. */
    fun terminalOnly(command: String): String = "$command is only available in the terminal interface."

    /** `UNAVAILABLE_MESSAGE.messaging`, verbatim. */
    fun messagingOnly(command: String): String = "$command is only used from messaging platforms."

    /** `UNAVAILABLE_MESSAGE.advanced`, for Karga's palette and controls. */
    fun advanced(command: String): String =
        "$command is not shown in the Karga slash palette. Use the relevant Karga control or the terminal interface instead."

    /** `UNAVAILABLE_MESSAGE.settings`: Hermes' own settings, not Karga's. */
    fun settings(command: String): String = "$command is managed from Hermes' settings, not from Karga."

    /** `UNAVAILABLE_MESSAGE['composer-voice']`: Karga's composer has the microphone. */
    const val VOICE: String = "Voice chat is the microphone in the composer here."

    fun unavailable(disposition: String, command: String): String = when (disposition) {
        "terminal" -> terminalOnly(command)
        "messaging" -> messagingOnly(command)
        "advanced" -> advanced(command)
        "settings" -> settings(command)
        else -> VOICE
    }

    /** `desktopSubcommandUnavailableMessage`, verbatim in shape: the family allows nothing here. */
    fun noSubcommandHere(command: String): String = "$command is not available in Karga — use the terminal for it."

    /** …: it needs one of [allowed]. */
    fun needsSubcommand(command: String, allowed: List<String>): String = "$command needs a subcommand here: ${allowed.joinToString(", ")}."

    /** …: the one typed is not among [allowed]. */
    fun subcommandNotAllowed(command: String, first: String, allowed: List<String>): String =
        "$command $first is not available in Karga — use the terminal for it. Available here: ${allowed.joinToString(", ")}."

    /** The message a narrowed family answers instead of running, or null when [first] may run (the gate's own rule). */
    fun subcommandGate(command: String, first: String, allowed: List<String>): String? = when {
        allowed.isEmpty() -> noSubcommandHere(command)
        first.isEmpty() -> needsSubcommand(command, allowed)
        allowed.none { it.equals(first, ignoreCase = true) } -> subcommandNotAllowed(command, first, allowed)
        else -> null
    }

    /** A command Karga never passes on: the restart has its own row in Settings (K86), an update belongs to the terminal. */
    fun neverForwarded(canonical: String, command: String): String =
        if (canonical.trimStart('/') == "restart") RESTART_IN_SETTINGS else terminalOnly(command)

    const val RESTART_IN_SETTINGS: String = "You can restart Hermes in Settings, under Server."

    /** Hermes could not be asked; the command is back in the composer. */
    const val NOT_ASKED: String = "Couldn’t reach Hermes. Your command is back in the box."

    /** A reply is running: the command waits in the composer instead of steering it. */
    const val REPLY_RUNNING: String = "Hermes is still replying. Send the command once it’s done."

    /** An alias leads back to itself (Hermes' own depth limit, as the legacy screen counts it). */
    fun aliasLoop(command: String): String = "$command points back to itself, so nothing ran."
}

/** A command alias is followed this many times, as Hermes Desktop and the legacy screen limit it. */
internal const val KARGA_MAX_ALIAS_DEPTH = 3

/** How long a finished goal stays in the banner after the turn that finished it (Desktop's `DONE_LINGER_MS`). */
internal const val KARGA_GOAL_DONE_LINGER_MS = 8_000L

/**
 * Runs the commands sent from the composer and keeps the chat's goal (F20). A command's turn is submitted with the
 * text the user typed in its bubble and the text of Hermes' directive on the wire.
 */
internal class KargaCommandRunner(
    private val chat: TypedChatController,
    private val scope: CoroutineScope,
    private val catalog: () -> KargaSlashCatalog?,
    private val onCatalog: (KargaSlashCatalog) -> Unit,
    private val onOpenModel: () -> Unit,
    private val onNotice: (String?) -> Unit,
    private val onGoal: (KargaGoal?) -> Unit,
    /** `/new`: the same as the New chat button. */
    private val onNewChat: () -> Unit = {},
    /** How long a finished goal stays in the banner; the default is Desktop's. */
    private val doneLingerMs: Long = KARGA_GOAL_DONE_LINGER_MS,
) {
    private var goal: KargaGoal? = null
    private var linger: Job? = null

    /** Reads the chat's goal when it opens or the connection returns. A finished goal is no goal then (Desktop's hydrate rule). */
    fun hydrate() = scope.launch {
        val text = chat.goalStatus() ?: return@launch
        readGoal(text, hydrate = true)
    }

    /** The chat on screen changed: the goal that was read belongs to the chat that was left, title included. */
    fun forgetGoal() {
        linger?.cancel()
        linger = null
        goal = null
        onGoal(null)
    }

    /** Follows the goal lines Hermes streams while it replies ("↻ Continuing toward goal …", "✓ Goal achieved …"). */
    fun watchGoalLines() = scope.launch { chat.goalLines.collect { readGoal(it, hydrate = false) } }

    /** A command sent from the composer. The draft is the command; it leaves the composer once it is on its way. */
    fun send(typed: String) = scope.launch { dispatch(typed, depth = 0, fromComposer = true) }

    /** Pause or Resume on the goal banner (F20.04): Hermes' own `/goal pause` and `/goal resume`. The draft is not touched. */
    fun goalPauseResume(paused: Boolean) = scope.launch {
        dispatch(if (paused) "/goal resume" else "/goal pause", depth = 0, fromComposer = false)
    }

    private suspend fun dispatch(typed: String, depth: Int, fromComposer: Boolean) {
        val line = SlashCommands.parse(typed)
        if (line.name.isEmpty()) return
        val known = catalog() ?: chat.commandCatalog()?.also(onCatalog) ?: KargaSlashCatalog.NONE
        when (val route = routeSlashCommand(line.name, line.arg, known)) {
            KargaCommandRoute.ModelSheet -> {
                if (fromComposer) chat.edit("")
                onOpenModel()
            }
            is KargaCommandRoute.Refused -> {
                if (fromComposer) chat.edit("")
                onNotice(route.notice)
            }
            KargaCommandRoute.NewChat -> {
                if (fromComposer) chat.edit("")
                onNewChat()
            }
            KargaCommandRoute.Stop -> {
                if (fromComposer) chat.edit("")
                chat.stop()
            }
            KargaCommandRoute.Gateway -> run(typed, line, depth, fromComposer)
        }
    }

    private suspend fun run(typed: String, line: SlashCommands.Parsed, depth: Int, fromComposer: Boolean) {
        if (fromComposer) chat.edit("")
        val outcome = chat.runCommand(typed)
        // Hermes could not be asked at all: the command is still the user's to send again
        if (outcome == null) return notAsked(typed, fromComposer)
        val isGoal = line.name == GOAL_COMMAND
        when (outcome) {
            is SlashCommands.Outcome.Alias -> {
                val next = outcome.target.trim()
                if (depth >= KARGA_MAX_ALIAS_DEPTH) onNotice(KargaSlashCopy.aliasLoop("/${line.name}"))
                else dispatch(next, depth + 1, fromComposer = false)
            }
            is SlashCommands.Outcome.SendPrompt -> {
                // a goal's first turn carries its state as the notice (F20.04: the bubble and the banner, no extra line)
                if (isGoal) outcome.notice?.let { readGoal(it, hydrate = false) } else notice(outcome.notice)
                if (!chat.submit(outcome.message, outcome.display)) notAccepted(typed, fromComposer)
                if (isGoal) hydrate()
            }
            is SlashCommands.Outcome.Output -> {
                if (isGoal) readGoal(outcome.text, hydrate = false)
                notice(outcome.text)
            }
            is SlashCommands.Outcome.Prefill -> {
                chat.edit(outcome.message)
                notice(outcome.notice)
            }
        }
    }

    private suspend fun readGoal(text: String, hydrate: Boolean) {
        linger?.cancel()
        linger = null
        goal = when (val read = goalFromText(text, goal)) {
            GoalRead.Unchanged -> goal
            GoalRead.None -> null
            is GoalRead.Found -> if (hydrate && read.goal.status == KargaGoalStatus.Done) null else read.goal
        }
        onGoal(goal)
        if (!hydrate && goal?.status == KargaGoalStatus.Done) {
            // the finish is shown for the turn it happened in, then the banner goes (Desktop's done linger)
            linger = scope.launch {
                delay(doneLingerMs)
                goal = null
                onGoal(null)
            }
        }
    }

    private fun notice(text: String?) {
        if (!text.isNullOrBlank()) onNotice(text)
    }

    private fun notAsked(typed: String, fromComposer: Boolean) {
        if (fromComposer) chat.edit(typed)
        onNotice(KargaSlashCopy.NOT_ASKED)
    }

    private fun notAccepted(typed: String, fromComposer: Boolean) {
        // a running reply is not steered by a command: it waits in the composer instead
        if (fromComposer) chat.edit(typed)
        onNotice(KargaSlashCopy.REPLY_RUNNING)
    }
}

private const val GOAL_COMMAND = "goal"
