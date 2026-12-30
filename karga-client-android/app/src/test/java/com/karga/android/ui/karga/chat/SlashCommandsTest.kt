package com.karga.android.ui.karga.chat

import com.karga.android.contract.RpcException
import com.karga.android.contract.generated.CommandCatalogMeta
import com.karga.android.contract.generated.DispatchType
import com.karga.android.contract.generated.SlashExecResult
import com.karga.android.debug.GOAL_TEXT
import com.karga.android.debug.SLASH_SCENE_CATALOG
import com.karga.android.debug.SLASH_SCENE_ITEMS
import com.karga.android.domain.SlashCommands
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import java.io.IOException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test

/** Which commands Karga offers (F20.01, F20.02): Hermes Desktop's discovery gate, driven by Hermes' catalog. */
class SlashGateTest {
    @Test
    fun `a lone slash offers what Hermes lists for a chat, in its order`() {
        assertEquals(
            listOf("/goal", "/bg", "/btw", "/compress", "/title", "/model"),
            offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, "/").map { it.name },
        )
    }

    @Test
    fun `a command with its own button and one Hermes keeps for its terminal are not offered`() {
        val names = offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, "/").map { it.name }
        assertFalse(names.contains("/retry"))
        assertFalse(names.contains("/restart"))
    }

    @Test
    fun `typing narrows by prefix, ignoring case, and what was typed comes first`() {
        val items = listOf(
            KargaCommand("/title", "Set a title for this chat"),
            KargaCommand("/goal", "Set a standing goal Hermes works on across turns"),
            KargaCommand("/compress", "Compress conversation context"),
        )
        assertEquals(listOf("/goal", "/title", "/compress"), offeredCommands(items, KargaSlashCatalog.NONE, "/go").map { it.name })
        assertEquals("/goal", offeredCommands(items, KargaSlashCatalog.NONE, "/GO").first().name)
        assertEquals(listOf("/compress", "/title", "/goal"), offeredCommands(items, KargaSlashCatalog.NONE, "/co").map { it.name })
    }

    @Test
    fun `a draft that is not one slash token offers nothing`() {
        assertEquals(emptyList<KargaCommand>(), offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, "goal"))
        assertEquals(emptyList<KargaCommand>(), offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, GOAL_TEXT))
        assertEquals(emptyList<KargaCommand>(), offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, ""))
        assertEquals(emptyList<KargaCommand>(), offeredCommands(emptyList(), SLASH_SCENE_CATALOG, "/"))
    }

    @Test
    fun `an alias, a family narrowed to nothing and a subcommand row are not offered`() {
        val catalog = KargaSlashCatalog(
            commands = mapOf(
                "skills" to CommandCatalogMeta(desktop = "desktop", desktopSubcommands = emptyList()),
                "version" to CommandCatalogMeta(desktop = "desktop"),
            ),
            canon = mapOf("v" to "/version"),
        )
        val items = listOf(
            KargaCommand("/v", "Show Hermes Agent version"),
            KargaCommand("/version", "Show Hermes Agent version"),
            KargaCommand("/skills", "Manage skills"),
            KargaCommand("/skills pending", "Waiting approvals"),
        )
        assertEquals(listOf("/version"), offeredCommands(items, catalog, "/").map { it.name })
    }

    @Test
    fun `skills and quick or plugin commands Hermes lists are offered`() {
        val items = listOf(
            KargaCommand("/pdf", "Fill in a PDF form", kind = "skill"),
            KargaCommand("/weather", "Weather in a city", kind = "command"),
        )
        assertEquals(listOf("/pdf", "/weather"), offeredCommands(items, KargaSlashCatalog.NONE, "/").map { it.name })
    }
}

/** Which sent commands reach Hermes (F20.03): Hermes Desktop's execution gate. */
class SlashRouteTest {
    @Test
    fun `model opens Karga's own sheet, with or without an argument`() {
        assertEquals(KargaCommandRoute.ModelSheet, routeSlashCommand("model", "", KargaSlashCatalog.NONE))
        assertEquals(KargaCommandRoute.ModelSheet, routeSlashCommand("model", "glm-5.3", KargaSlashCatalog.NONE))
    }

    @Test
    fun `a gateway restart and a Hermes update are never asked for, even before the catalog has arrived`() {
        assertEquals(
            KargaCommandRoute.Refused("You can restart Hermes in Settings, under Server."),
            routeSlashCommand("restart", "", KargaSlashCatalog.NONE),
        )
        assertEquals(KargaCommandRoute.Refused("/update is only available in the terminal interface."), routeSlashCommand("update", "", KargaSlashCatalog.NONE))
    }

    @Test
    fun `a command Hermes keeps for its terminal is refused in Hermes Desktop's words, unless the typed subcommand is allowed`() {
        val catalog = KargaSlashCatalog(
            commands = mapOf("skills" to CommandCatalogMeta(desktop = "terminal", desktopSubcommands = listOf("pending", "approve"))),
            canon = emptyMap(),
        )
        val refused = KargaCommandRoute.Refused("/skills is only available in the terminal interface.")
        assertEquals(refused, routeSlashCommand("skills", "", catalog))
        assertEquals(refused, routeSlashCommand("skills", "install pdf", catalog))
        assertEquals(KargaCommandRoute.Gateway, routeSlashCommand("skills", "Pending", catalog))
    }

    @Test
    fun `a family narrowed for chat clients needs one of its subcommands`() {
        val catalog = KargaSlashCatalog(
            commands = mapOf("jobs" to CommandCatalogMeta(desktop = "desktop", desktopSubcommands = listOf("list", "rm"))),
            canon = emptyMap(),
        )
        assertEquals(KargaCommandRoute.Refused("/jobs needs a subcommand here: list, rm."), routeSlashCommand("jobs", "", catalog))
        assertEquals(
            KargaCommandRoute.Refused("/jobs create is not available in Karga — use the terminal for it. Available here: list, rm."),
            routeSlashCommand("jobs", "create nightly", catalog),
        )
        assertEquals(KargaCommandRoute.Gateway, routeSlashCommand("jobs", "list", catalog))
    }

    @Test
    fun `an alias is judged by the command it names`() {
        val catalog = KargaSlashCatalog(
            commands = mapOf("restart" to CommandCatalogMeta(desktop = "terminal")),
            canon = mapOf("rs" to "/restart", "h" to "/help"),
        )
        assertTrue(routeSlashCommand("rs", "", catalog) is KargaCommandRoute.Refused)
        assertEquals(KargaCommandRoute.Gateway, routeSlashCommand("h", "", catalog))
    }

    @Test
    fun `a command the catalog does not know goes to Hermes, which answers for itself`() {
        assertEquals(KargaCommandRoute.Gateway, routeSlashCommand("foobar", "", KargaSlashCatalog.NONE))
        assertEquals(KargaCommandRoute.Gateway, routeSlashCommand("pdf", "form.docx", KargaSlashCatalog.NONE))
    }

    @Test
    fun `the refusals are Hermes Desktop's sentences, with Karga where it says desktop`() {
        assertEquals("/login is managed from Hermes' settings, not from Karga.", KargaSlashCopy.settings("/login"))
        assertEquals("/broadcast is only used from messaging platforms.", KargaSlashCopy.messagingOnly("/broadcast"))
        assertEquals("/clear is only available in the terminal interface.", KargaSlashCopy.terminalOnly("/clear"))
        assertEquals(
            "/fast is not shown in the Karga slash palette. Use the relevant Karga control or the terminal interface instead.",
            KargaSlashCopy.advanced("/fast"),
        )
    }
}

/** Hermes' goal lines, read as Hermes Desktop reads them (its `goals.test.ts`, ported). */
class GoalReadTest {
    private val set = (goalFromText("⊙ Goal set (20-turn budget): ship the feature", null) as GoalRead.Found).goal

    @Test
    fun `a goal set line names an active goal`() {
        assertEquals(KargaGoal(KargaGoalStatus.Active, "ship the feature"), set)
    }

    @Test
    fun `continuation and pause lines keep the current title`() {
        val continuing = (goalFromText("↻ Continuing toward goal (1/20): next step is tests", set) as GoalRead.Found).goal
        assertEquals(KargaGoal(KargaGoalStatus.Active, "ship the feature"), continuing)

        val paused = (goalFromText("⏸ Goal paused — 20/20 turns used. Use /goal resume to keep going.", set) as GoalRead.Found).goal
        assertEquals(KargaGoal(KargaGoalStatus.Paused, "ship the feature"), paused)
    }

    @Test
    fun `no-goal and cleared lines end the goal`() {
        assertEquals(GoalRead.None, goalFromText("No active goal. Set one with /goal <text>.", set))
        assertEquals(GoalRead.None, goalFromText("No goal set.", set))
        assertEquals(GoalRead.None, goalFromText("✓ Goal cleared.", set))
    }

    @Test
    fun `a finished goal reads as done, with or without a title of its own`() {
        assertEquals(KargaGoal(KargaGoalStatus.Done, "ship the feature"), (goalFromText("✓ Goal achieved: tests pass", set) as GoalRead.Found).goal)
        val read = goalFromText("✓ Goal done (3/20 turns): ship the feature", null)
        assertEquals(KargaGoal(KargaGoalStatus.Done, "ship the feature"), (read as GoalRead.Found).goal)
    }

    @Test
    fun `the lines goal status prints are read`() {
        fun goal(text: String) = (goalFromText(text, null) as GoalRead.Found).goal
        assertEquals(KargaGoal(KargaGoalStatus.Active, "ship the feature"), goal("⊙ Goal (active, 3/20 turns): ship the feature"))
        assertEquals(KargaGoal(KargaGoalStatus.Waiting, "ship the feature"), goal("⏳ Goal (parked, 5/20 turns): ship the feature"))
        assertEquals(KargaGoal(KargaGoalStatus.Paused, "ship the feature"), goal("⏸ Goal paused: ship the feature"))
        assertEquals(KargaGoal(KargaGoalStatus.Active, "ship the feature"), goal("▶ Goal resumed: ship the feature"))
        assertEquals(KargaGoal(KargaGoalStatus.Active, "ship the feature"), goal("⊙ Goal set: ship the feature"))
    }

    @Test
    fun `any other text, or none, leaves the goal as it was`() {
        assertEquals(GoalRead.Unchanged, goalFromText("Usage: /goal <text>", set))
        assertEquals(GoalRead.Unchanged, goalFromText("", set))
        assertEquals(GoalRead.Unchanged, goalFromText("\n\r", set))
    }

    @Test
    fun `only the first line counts`() {
        assertEquals(KargaGoal(KargaGoalStatus.Active, "first"), (goalFromText("⊙ Goal set: first\n✓ Goal cleared.", null) as GoalRead.Found).goal)
    }
}

/** The goal banner's words (F20.04). */
class GoalCopyTest {
    @Test
    fun `the banner names the goal and offers Pause, Resume or nothing`() {
        val title = "Nightly backups pass three nights in a row"
        assertEquals("Goal · $title", KargaGoalCopy.banner(KargaGoal(KargaGoalStatus.Active, title)))
        assertEquals(KargaGoalCopy.PAUSE, KargaGoalCopy.action(KargaGoal(KargaGoalStatus.Active, title)))
        assertEquals(KargaGoalCopy.PAUSE, KargaGoalCopy.action(KargaGoal(KargaGoalStatus.Waiting, title)))
        assertEquals(KargaGoalCopy.RESUME, KargaGoalCopy.action(KargaGoal(KargaGoalStatus.Paused, title)))
        assertNull(KargaGoalCopy.action(KargaGoal(KargaGoalStatus.Done, title)))
    }
}

/** How two asks of Hermes are read (`commandAnswer`), in Hermes Desktop's order. */
class SlashAnswerTest {
    private val send = SlashExecResult(type = DispatchType.SEND, message = "the skill's text", display = "/pdf form.docx")
    private val refused = RpcException(4018, "not a quick/plugin/skill command: /pdf")

    @Test
    fun `an answer from the slash worker is followed as it is`() {
        assertEquals(SlashCommands.Outcome.SendPrompt("/pdf form.docx", "the skill's text", null), commandAnswer(SlashAsk(send), null, "/pdf form.docx"))
    }

    @Test
    fun `what the worker will not serve is asked of the live session, and its answer counts`() {
        val dispatched = SlashExecResult(type = DispatchType.PREFILL, message = "Drafted: form")
        assertEquals(
            SlashCommands.Outcome.Prefill("Drafted: form", null),
            commandAnswer(SlashAsk(null, refused), SlashAsk(dispatched), "/pdf form.docx"),
        )
    }

    @Test
    fun `a refusal is Hermes' answer in its words, without the wire's code prefix`() {
        assertEquals(
            SlashCommands.Outcome.Output("error: /pdf failed: Unknown skill: pdf"),
            commandAnswer(SlashAsk(null, refused), SlashAsk(null, RpcException(4004, "Unknown skill: pdf")), "/pdf form.docx"),
        )
        // a refusal that needs no second ask
        assertEquals(
            SlashCommands.Outcome.Output("error: /foobar failed: Unsupported command"),
            commandAnswer(SlashAsk(null, RpcException(4004, "Unsupported command")), null, "/foobar"),
        )
    }

    @Test
    fun `when Hermes was not reached there is no answer`() {
        assertNull(commandAnswer(SlashAsk(null, IOException("socket closed")), null, "/goal x"))
        assertNull(commandAnswer(SlashAsk(null, refused), SlashAsk(null, IOException("timeout")), "/pdf form.docx"))
        assertNull(commandAnswer(SlashAsk(null), null, "/goal x"))
    }
}

/** The command runner against a port that answers as Hermes does (F20.03, F20.04). */
@OptIn(ExperimentalCoroutinesApi::class)
class CommandRunnerTest {
    private val title = "Nightly backups pass three nights in a row"
    private val goalLine = "/goal $title"
    private val goal = KargaGoal(KargaGoalStatus.Active, title)

    /** Answers as Hermes does and remembers what it was asked. */
    private class Port : TypedChatPort {
        val sent = mutableListOf<String>()
        val runs = mutableListOf<String>()
        var answer: (String) -> SlashCommands.Outcome? = { SlashCommands.Outcome.Output("ok") }
        var catalog: KargaSlashCatalog? = KargaSlashCatalog.NONE
        var goalText: String? = null
        var reply: Flow<TypedChatUpdate> = emptyFlow()
        override val goalLines = MutableSharedFlow<String>(extraBufferCapacity = 16)

        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            return reply
        }

        override suspend fun runCommand(typed: String): SlashCommands.Outcome? {
            runs += typed
            return answer(typed)
        }

        override suspend fun commandCatalog(): KargaSlashCatalog? = catalog

        override suspend fun goalStatus(): String? = goalText
    }

    private class Rig(val port: Port) {
        /** What the runner's coroutines threw: the test's failure, with its own stack. */
        val errors = mutableListOf<Throwable>()
        val notices = mutableListOf<String?>()
        val goals = mutableListOf<KargaGoal?>()
        val learned = mutableListOf<KargaSlashCatalog>()
        // what the stage holds until Hermes' catalog arrives
        var known: KargaSlashCatalog? = null
        var opened = 0
        lateinit var chat: TypedChatController
            private set
        lateinit var runner: KargaCommandRunner
            private set

        fun start(scope: CoroutineScope): Rig {
            chat = TypedChatController(port, scope)
            runner = KargaCommandRunner(
                chat = chat, scope = scope, catalog = { known }, onCatalog = { known = it; learned += it },
                onOpenModel = { opened++ }, onNotice = { notices += it }, onGoal = { goals += it }, doneLingerMs = 8_000,
            )
            return this
        }
    }

    private val rigs = mutableListOf<Rig>()
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun nothingWasSwallowed() {
        try {
            rigs.flatMap { it.errors }.firstOrNull()?.let { throw it }
        } finally {
            scopes.forEach { it.cancel() }
            rigs.clear()
            scopes.clear()
        }
    }

    /** A rig on the test's clock: its coroutines run when the test advances, and are cancelled when it ends. */
    private fun TestScope.rig(port: Port = Port()): Rig {
        val rig = Rig(port)
        val handler = CoroutineExceptionHandler { _, failure -> rig.errors += failure }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)
        scopes += scope
        rigs += rig
        return rig.start(scope)
    }

    @Test
    fun `a goal runs on Hermes, and the bubble keeps the command, the wire gets Hermes' text, the banner follows`() = runTest {
        val port = Port().apply {
            answer = { SlashCommands.Outcome.SendPrompt(goalLine, "Pursue the goal: nightly backups", "⊙ Goal set (20-turn budget): $title") }
        }
        val rig = rig(port)
        rig.chat.edit(goalLine)
        rig.runner.send(goalLine)
        advanceUntilIdle()

        assertEquals(listOf(goalLine), port.runs)
        assertEquals(listOf("Pursue the goal: nightly backups"), port.sent)
        assertEquals(goalLine, rig.chat.state.value.turns.single().prompt)
        assertEquals("", rig.chat.state.value.draft)
        assertEquals(listOf<KargaGoal?>(goal), rig.goals)
        // F20.04: the goal's first turn adds no line above the composer
        assertEquals(emptyList<String?>(), rig.notices)
    }

    @Test
    fun `a skill keeps the command as its bubble too, and its notice is shown`() = runTest {
        val port = Port().apply { answer = { SlashCommands.Outcome.SendPrompt("/pdf form.docx", "Fill in form.docx", "Using the pdf skill") } }
        val rig = rig(port)
        rig.chat.edit("/pdf form.docx")
        rig.runner.send("/pdf form.docx")
        advanceUntilIdle()

        assertEquals(listOf("Fill in form.docx"), port.sent)
        assertEquals("/pdf form.docx", rig.chat.state.value.turns.single().prompt)
        assertEquals(listOf<String?>("Using the pdf skill"), rig.notices)
    }

    @Test
    fun `an answer that is only text is shown as it is, and nothing is sent`() = runTest {
        val paused = "⏸ Goal paused: $title"
        val port = Port().apply { answer = { SlashCommands.Outcome.Output(paused) } }
        val rig = rig(port)
        rig.chat.edit("/goal pause")
        rig.runner.send("/goal pause")
        advanceUntilIdle()

        assertEquals(listOf("/goal pause"), port.runs)
        assertTrue(port.sent.isEmpty())
        assertEquals(listOf<String?>(paused), rig.notices)
        assertEquals(KargaGoal(KargaGoalStatus.Paused, title), rig.goals.last())
    }

    @Test
    fun `a prefill goes back into the composer`() = runTest {
        val port = Port().apply { answer = { SlashCommands.Outcome.Prefill("Drafted by Hermes", "Ready to edit") } }
        val rig = rig(port)
        rig.chat.edit("/refine")
        rig.runner.send("/refine")
        advanceUntilIdle()

        assertEquals("Drafted by Hermes", rig.chat.state.value.draft)
        assertTrue(port.sent.isEmpty())
        assertEquals(listOf<String?>("Ready to edit"), rig.notices)
    }

    @Test
    fun `an alias is followed with the depth Hermes Desktop allows`() = runTest {
        val port = Port().apply {
            answer = { typed -> if (typed == "/gs") SlashCommands.Outcome.Alias("/goal status") else SlashCommands.Outcome.Output("No active goal.") }
        }
        val rig = rig(port)
        rig.chat.edit("/gs")
        rig.runner.send("/gs")
        advanceUntilIdle()

        assertEquals(listOf("/gs", "/goal status"), port.runs)
        assertEquals(listOf<String?>("No active goal."), rig.notices)
    }

    @Test
    fun `an alias that leads back to itself stops, and says so`() = runTest {
        val port = Port().apply { answer = { SlashCommands.Outcome.Alias("/loop") } }
        val rig = rig(port)
        rig.chat.edit("/loop")
        rig.runner.send("/loop")
        advanceUntilIdle()

        assertEquals(1 + KARGA_MAX_ALIAS_DEPTH, port.runs.size)
        assertEquals(listOf<String?>("/loop points back to itself, so nothing ran."), rig.notices)
    }

    @Test
    fun `when Hermes cannot be asked the command returns to the composer`() = runTest {
        val port = Port().apply { answer = { null } }
        val rig = rig(port)
        rig.chat.edit(goalLine)
        rig.runner.send(goalLine)
        advanceUntilIdle()

        assertEquals(goalLine, rig.chat.state.value.draft)
        assertTrue(port.sent.isEmpty())
        assertEquals(listOf<String?>(KargaSlashCopy.NOT_ASKED), rig.notices)
    }

    @Test
    fun `a running reply is not steered, so the command waits in the composer`() = runTest {
        val port = Port().apply {
            reply = flow {
                emit(TypedChatUpdate.Delta("Working"))
                awaitCancellation()
            }
            answer = { SlashCommands.Outcome.SendPrompt(goalLine, "Pursue it", null) }
        }
        val rig = rig(port)
        rig.chat.edit("hello")
        rig.chat.send()
        advanceUntilIdle()
        assertTrue(rig.chat.state.value.busy)

        rig.chat.edit(goalLine)
        rig.runner.send(goalLine)
        advanceUntilIdle()

        assertEquals(listOf("hello"), port.sent)
        assertEquals(goalLine, rig.chat.state.value.draft)
        assertEquals(listOf<String?>(KargaSlashCopy.REPLY_RUNNING), rig.notices)
    }

    @Test
    fun `a restart never reaches Hermes, and model opens Karga's sheet`() = runTest {
        val rig = rig()
        rig.chat.edit("/restart")
        rig.runner.send("/restart")
        advanceUntilIdle()

        assertEquals(emptyList<String>(), rig.port.runs)
        assertTrue(rig.port.sent.isEmpty())
        assertEquals(listOf<String?>("You can restart Hermes in Settings, under Server."), rig.notices)
        assertEquals("", rig.chat.state.value.draft)

        rig.runner.send("/model")
        advanceUntilIdle()
        assertEquals(1, rig.opened)
        assertEquals(emptyList<String>(), rig.port.runs)
    }

    @Test
    fun `a restart or an update, with an argument, in upper case or before the catalog has arrived, is refused and never run on Hermes`() = runTest {
        // the catalog has not arrived, and Hermes cannot be asked for it either: the command is judged without one
        val port = Port().apply { catalog = null }
        val rig = rig(port)
        val typed = listOf("/restart", "/update", "/restart now", "/UPDATE --check", "/RESTART")

        for (command in typed) {
            rig.chat.edit(command)
            rig.runner.send(command)
            advanceUntilIdle()
            assertEquals(command, "", rig.chat.state.value.draft)
        }

        // runCommand is the port's one way to `slash.exec` and `command.dispatch`: nothing reached it
        assertEquals(emptyList<String>(), port.runs)
        assertTrue(port.sent.isEmpty())
        assertEquals(
            List(5) { if (it % 2 == 0) "You can restart Hermes in Settings, under Server." else "/update is only available in the terminal interface." },
            rig.notices,
        )
        assertEquals("judged before the catalog arrived", emptyList<KargaSlashCatalog>(), rig.learned)
        assertNull(rig.known)
    }

    @Test
    fun `a catalog that has not arrived is read before the first command is judged`() = runTest {
        val catalog = KargaSlashCatalog(mapOf("reload" to CommandCatalogMeta(desktop = "terminal")), emptyMap())
        val port = Port().apply { this.catalog = catalog }
        val rig = rig(port)
        assertNull(rig.known)

        rig.chat.edit("/reload")
        rig.runner.send("/reload")
        advanceUntilIdle()

        // judged by the catalog Hermes just gave: the command stays off the server
        assertEquals(listOf(catalog), rig.learned)
        assertEquals(emptyList<String>(), port.runs)
        assertEquals(listOf<String?>("/reload is only available in the terminal interface."), rig.notices)
    }

    @Test
    fun `the goal is read when the chat opens, and a finished one is no goal then`() = runTest {
        val port = Port().apply { goalText = "⊙ Goal (active, 3/20 turns): $title" }
        val rig = rig(port)
        rig.runner.hydrate()
        advanceUntilIdle()
        assertEquals(listOf<KargaGoal?>(goal), rig.goals)

        port.goalText = "✓ Goal done (3/20 turns): $title"
        rig.runner.hydrate()
        advanceUntilIdle()
        assertNull(rig.goals.last())
    }

    @Test
    fun `a goal finished during a reply stays in the banner for a moment, then goes`() = runTest {
        val port = Port().apply { goalText = "⊙ Goal set: $title" }
        val rig = rig(port)
        rig.runner.watchGoalLines()
        rig.runner.hydrate()
        advanceUntilIdle()
        assertEquals(listOf<KargaGoal?>(goal), rig.goals)

        port.goalLines.emit("✓ Goal achieved: $title")
        // the line is handled without moving the clock: the linger must still be pending
        runCurrent()
        assertEquals(KargaGoal(KargaGoalStatus.Done, title), rig.goals.last())

        advanceTimeBy(7_999)
        runCurrent()
        assertEquals(KargaGoal(KargaGoalStatus.Done, title), rig.goals.last())
        advanceTimeBy(1)
        runCurrent()
        assertNull(rig.goals.last())
    }

    @Test
    fun `a goal line streamed during a reply keeps the goal's title`() = runTest {
        val port = Port().apply { goalText = "⊙ Goal set: $title" }
        val rig = rig(port)
        rig.runner.watchGoalLines()
        rig.runner.hydrate()
        advanceUntilIdle()

        port.goalLines.emit("↻ Continuing toward goal (1/20): next step is tests")
        advanceUntilIdle()
        assertEquals(goal, rig.goals.last())
    }

    @Test
    fun `the goal of the chat that was left is not carried to the next one`() = runTest {
        val port = Port().apply { goalText = "⊙ Goal set: $title" }
        val rig = rig(port)
        rig.runner.watchGoalLines()
        rig.runner.hydrate()
        advanceUntilIdle()
        assertEquals(goal, rig.goals.last())

        rig.runner.forgetGoal()
        assertNull(rig.goals.last())
        // a line that keeps "the current title" on the new chat has none to keep
        port.goalLines.emit("↻ Continuing toward goal (1/20): next step is tests")
        advanceUntilIdle()
        assertEquals(KargaGoal(KargaGoalStatus.Active, "Standing goal"), rig.goals.last())
    }

    @Test
    fun `Pause and Resume run Hermes' own goal commands and leave the draft alone`() = runTest {
        val rig = rig()
        rig.chat.edit("unsent words")
        rig.runner.goalPauseResume(paused = false)
        advanceUntilIdle()
        rig.runner.goalPauseResume(paused = true)
        advanceUntilIdle()

        assertEquals(listOf("/goal pause", "/goal resume"), rig.port.runs)
        assertEquals("unsent words", rig.chat.state.value.draft)
    }

    @Test
    fun `new, reset and clear open a new chat in the app and stop stops, as Desktop runs them`() {
        for (name in listOf("new", "reset", "clear", "NEW")) {
            assertTrue("/$name", routeSlashCommand(name, "", KargaSlashCatalog.NONE) == KargaCommandRoute.NewChat)
        }
        assertTrue(routeSlashCommand("stop", "", KargaSlashCatalog.NONE) == KargaCommandRoute.Stop)
        assertTrue("other commands still go to Hermes", routeSlashCommand("goal", "status", KargaSlashCatalog.NONE) == KargaCommandRoute.Gateway)
    }
}
