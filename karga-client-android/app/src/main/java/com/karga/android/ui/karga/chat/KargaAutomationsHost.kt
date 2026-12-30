package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaDialogHost
import com.karga.android.ui.karga.kit.KargaSheetHost
import java.time.LocalDateTime
import com.karga.android.ui.chat.DeliveryTarget
import com.karga.android.ui.chat.DeliveryChange
import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.AutomationJobSaver
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.ScheduleVerdictSaver
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.kit.KargaPage
import kotlinx.coroutines.launch

/** The automations list sections (Figma F22.01): the ones that run, then the paused ones. A disabled job counts as paused. */
internal fun automationSections(jobs: List<AutomationJob>, now: LocalDateTime = LocalDateTime.now()): List<KargaAutomationSection> {
    fun row(job: AutomationJob) = KargaAutomation(
        id = job.id,
        name = job.name,
        schedule = automationLine(job, now),
        state = if (job.held) KargaAutomationState.Paused else KargaAutomationState.Active,
        failed = job.failedRun,
    )
    val (paused, active) = jobs.partition { it.held }
    return listOfNotNull(
        active.takeIf { it.isNotEmpty() }?.let { KargaAutomationSection(KargaAutomationCopy.ACTIVE_BADGE, it.map(::row)) },
        paused.takeIf { it.isNotEmpty() }?.let { KargaAutomationSection(KargaAutomationCopy.PAUSED_BADGE, it.map(::row)) },
    )
}

private val AutomationJob.held: Boolean get() = paused || !enabled

/** Hermes' `last_status` of a run that did not end well ("error", "failed"). */
private val AutomationJob.failedRun: Boolean
    get() = lastStatus.orEmpty().let { it.contains("fail", ignoreCase = true) || it.contains("error", ignoreCase = true) }

/** A row's one line: when it runs, then the one thing worth knowing: that it failed, or that it reports elsewhere. */
internal fun automationLine(job: AutomationJob, now: LocalDateTime = LocalDateTime.now()): String {
    val extra = when {
        job.failedRun -> "last run failed"
        job.deliver != null && !reportsHere(job.deliver) -> deliversToLabel(job.deliver).let { if (it == KargaDeliveryCopy.NOWHERE) "reports nowhere" else it }
        else -> null
    }
    return listOfNotNull(scheduleWords(job.schedule, now).ifBlank { null }, extra).joinToString(" \u00b7 ")
}

/** The detail facts (Figma F22.02). */
internal fun automationFacts(job: AutomationJob, now: LocalDateTime = LocalDateTime.now()): List<Pair<String, String>> = listOf(
    KargaAutomationCopy.RUNS to scheduleWords(job.schedule, now).ifBlank { "\u2014" },
    KargaAutomationCopy.NEXT_RUN to when {
        job.held -> KargaAutomationCopy.NOT_PLANNED
        else -> job.nextRun?.let { iso -> localMoment(iso)?.let { momentWords(it, now) } ?: iso } ?: "\u2014"
    },
    KargaAutomationCopy.LAST_RUN to (job.lastRun?.let { iso -> localMoment(iso)?.let { momentWords(it, now) } ?: iso } ?: KargaAutomationCopy.NEVER_RAN),
)

/** What went wrong with the last run, in one line: the run itself, else the way its report went. Null when nothing did. */
internal fun automationTrouble(job: AutomationJob): String? = when {
    job.failedRun -> KargaAutomationCopy.runFailed(job.lastError)
    !job.deliveryError.isNullOrBlank() -> KargaAutomationCopy.notDelivered(job.deliveryError)
    else -> null
}

/**
 * Automations (F22, K35, K41): the list of the server's scheduled jobs, a job's detail, and the guided creation
 * compose → review → Save. The drawer opens it. This function is always composed by [KargaChatRoute], so a
 * half-written draft and an unconfirmed Save survive the activity recreate a theme change triggers.
 */
@Composable
internal fun KargaAutomationsHost(
    chat: TypedChatController,
    /** Flow 22: the list is open over the chat. */
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    /** The connection as the chat shows it (todo #134); the list is read again when it is back. */
    connection: ConnectionNote,
    /** The bot on screen, whose automations these are. */
    bot: String = "this bot",
) {
    val scope = rememberCoroutineScope()
    var automationJobs by remember { mutableStateOf<List<AutomationJob>>(emptyList()) }
    var openJob by rememberSaveable(stateSaver = AutomationJobSaver) { mutableStateOf<AutomationJob?>(null) }
    // K35: guided creation. compose -> review (Hermes's own schedule verdict) -> explicit Save.
    var createStep by rememberSaveable { mutableStateOf<CreateStep?>(null) }
    var scheduleChoice by rememberSaveable(stateSaver = ScheduleChoiceSaver) { mutableStateOf(ScheduleChoice()) }
    // F22.05 / F22.08: which schedule sheet is open. Owned here, so a tap on the Time / Date row opens it.
    var schedulePicker by rememberSaveable { mutableStateOf<SchedulePicker?>(null) }
    var createName by rememberSaveable { mutableStateOf("") }
    var createPrompt by rememberSaveable { mutableStateOf("") }
    var scheduleVerdict by rememberSaveable(stateSaver = ScheduleVerdictSaver) { mutableStateOf<ScheduleVerdict?>(null) }
    var createSaving by rememberSaveable { mutableStateOf(false) }
    // A theme change recreates the activity, every evening at sunset when the system switches to dark (found on
    // the S9: the automations list, and a half-written draft, were dropped back to the chat). The whole flow is saved.
    var createStatus by rememberSaveable { mutableStateOf<String?>(null) }
    // F22.12: the automations list's own toast slot. The route-level `toast` is drawn by the chat screen, which sits
    // BENEATH the list: a word raised there while the list is open is never seen.
    var automationToast by remember { mutableStateOf<String?>(null) }
    // F22.11: the save's reply was lost. Stays on the review with its banner; the save is never retried (K35).
    var createUnconfirmed by rememberSaveable { mutableStateOf(false) }

    // A save that was in flight when the activity recreated lost its reply with its coroutine (K35): the honest
    // state is "not confirmed", never a re-enabled Save that could create the job twice. Runs once per composition.
    LaunchedEffect(Unit) {
        if (createSaving) {
            createSaving = false
            createUnconfirmed = true
        }
    }
    // read by every action before it: whether a read ever answered, and whether the last one did
    var jobsRead by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    suspend fun readJobs() {
        val read = chat.automations()
        readFailed = read == null
        if (read != null) automationJobs = read
        // the open detail follows its job; one that is gone closes
        openJob = openJob?.let { shown -> automationJobs.firstOrNull { it.id == shown.id } ?: shown.takeIf { read == null } }
        jobsRead = true
    }
    // pause or resume one job (F22): the list is read again after the server confirms; the open detail follows it
    fun toggleAutomation(job: AutomationJob) {
        scope.launch {
            val pause = !(job.paused || !job.enabled)
            if (chat.setAutomationPaused(job.id, pause)) readJobs()
            // never silent: a refused toggle used to leave the switch exactly where it was, with no word
            else automationToast = if (pause) KargaAutomationCopy.PAUSE_FAILED else KargaAutomationCopy.RESUME_FAILED
        }
    }
    // several at once, and the two questions an action asks first: where to report, and whether to delete
    val selection = remember { KargaSelection() }
    LaunchedEffect(open) { if (!open) selection.end() }
    var reportFor by remember { mutableStateOf<List<AutomationJob>?>(null) }
    var deleteFor by remember { mutableStateOf<List<AutomationJob>?>(null) }
    var targets by remember { mutableStateOf<List<DeliveryTarget>?>(null) }
    var working by remember { mutableStateOf(false) }
    fun act(work: suspend () -> String) {
        if (working) return
        working = true
        scope.launch {
            try {
                automationToast = work()
                readJobs()
            } finally {
                working = false
            }
        }
    }
    // the places are the server's to name, so they are read before the sheet opens; an old server cannot change them
    fun askWhere(jobs: List<AutomationJob>) {
        if (working || jobs.isEmpty()) return
        working = true
        scope.launch {
            try {
                val places = chat.deliveryTargets()
                targets = places
                when {
                    places == null -> automationToast = KargaAutomationCopy.DELIVERY_UNREAD
                    places.isEmpty() -> automationToast = KargaAutomationCopy.DELIVERY_OLD
                    else -> reportFor = jobs
                }
            } finally {
                working = false
            }
        }
    }
    fun saveWhere(jobs: List<AutomationJob>, deliver: String) = act {
        if (jobs.size == 1) when (chat.setAutomationDelivery(jobs.single().id, deliver)) {
            is DeliveryChange.Saved -> KargaAutomationCopy.DELIVERY_SAVED
            DeliveryChange.Refused -> KargaAutomationCopy.DELIVERY_REFUSED
            DeliveryChange.Unconfirmed -> KargaAutomationCopy.DELIVERY_LOST
        } else eachAutomation(jobs, did = "moved", couldnt = "move") { chat.setAutomationDelivery(it.id, deliver).asAnswer() }
    }
    fun delete(jobs: List<AutomationJob>) = act {
        if (jobs.size == 1) when (chat.deleteAutomation(jobs.single().id)) {
            true -> KargaAutomationCopy.DELETED
            false -> KargaAutomationCopy.DELETE_REFUSED
            null -> KargaAutomationCopy.DELETE_LOST
        } else eachAutomation(jobs, did = "deleted", couldnt = "delete") { chat.deleteAutomation(it.id).asAnswer() }
    }
    KargaPage(visible = open) {
        BackHandler(onBack = { if (selection.on) selection.end() else onOpen(false) })
        // read whenever the list is composed open, so a recreated activity (a theme change at sunset) shows the jobs as
        // well; and again when the connection is back. A read that fails keeps the rows standing.
        LaunchedEffect(open, connection) { if (connection == ConnectionNote.Online) readJobs() }
        val chosenJobs = automationJobs.filter { selection.ids?.contains(it.id) == true }
        val resume = chosenJobs.isNotEmpty() && chosenJobs.all { it.paused || !it.enabled }
        KargaAutomationsList(
            loading = !jobsRead,
            failed = readFailed,
            onRetry = { jobsRead = false; scope.launch { readJobs() } },
            sections = automationSections(automationJobs),
            onBack = { onOpen(false) },
            // by id, never by name: two jobs may share a name, and Hermes refuses an ambiguous one
            onOpen = { row -> openJob = automationJobs.firstOrNull { it.id == row.id } },
            onToggle = { row -> automationJobs.firstOrNull { it.id == row.id }?.let(::toggleAutomation) },
            toast = automationToast.takeIf { openJob == null },
            onToastExpired = { automationToast = null },
            selecting = KargaAutomationSelecting(
                chosen = selection.among(automationJobs.map { it.id }),
                onStart = selection::start,
                onToggle = selection::toggle,
                onToggleAll = selection::toggleAll,
                onDone = selection::end,
                resume = resume,
                onPause = {
                    selection.end()
                    act {
                        eachAutomation(chosenJobs, did = if (resume) "switched on" else "paused", couldnt = if (resume) "switch on" else "pause") {
                            if (chat.setAutomationPaused(it.id, !resume)) JobAnswer.Done else JobAnswer.Refused
                        }
                    }
                },
                onReportTo = { askWhere(chosenJobs) },
                onDelete = { deleteFor = chosenJobs },
            ),
            // K35: compose -> mandatory review -> explicit Save. Nothing is scheduled before Save.
            onNew = {
                scheduleChoice = ScheduleChoice()
                createName = ""
                createPrompt = ""
                scheduleVerdict = null
                createStatus = null
                createUnconfirmed = false
                automationToast = null
                createStep = CreateStep.Compose
            },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    when (createStep) {
        CreateStep.Compose -> {
            BackHandler(onBack = { createStep = null })
            KargaAutomationCompose(
                choice = scheduleChoice, name = createName, prompt = createPrompt,
                onChoice = { scheduleChoice = it }, onName = { createName = it }, onPrompt = { createPrompt = it },
                onBack = { createStep = null },
                // 1 of 3 → 2 of 3: the task is drafted, now the schedule
                onContinue = { createStep = CreateStep.Schedule },
                modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            )
        }
        CreateStep.Schedule -> {
            BackHandler(onBack = { createStep = CreateStep.Compose; schedulePicker = null })
            KargaAutomationSchedule(
                choice = scheduleChoice,
                onChoice = { scheduleChoice = it },
                onBack = { createStep = CreateStep.Compose },
                // 2 of 3 → 3 of 3: the schedule is complete, now Hermes reads it
                onReview = { schedulePicker = null; createStep = CreateStep.Review },
                picker = schedulePicker,
                onPicker = { schedulePicker = it },
                modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            )
        }
        CreateStep.Review -> {
            BackHandler(onBack = { createStep = CreateStep.Schedule })
            KargaAutomationReview(
                choice = scheduleChoice, name = createName, prompt = createPrompt,
                verdict = scheduleVerdict, saving = createSaving,
                // F22.11: a save whose reply was lost (K35: `add` has no receipt, so it is never replayed)
                unconfirmed = createUnconfirmed,
                onVerdict = { scheduleVerdict = it },
                parse = { chat.parseSchedule(it) },
                // from the unconfirmed review the action reads "Back to automations" and must LEAVE the flow,
                // so it never offers a second Save of a job that may already exist
                onBack = {
                    if (createUnconfirmed) {
                        // the banner sends the user to the list to see whether Hermes saved it: the list must be
                        // current when they arrive. It is already open underneath, so nothing else would fetch.
                        createStep = null
                        scope.launch { readJobs() }
                    } else createStep = CreateStep.Schedule
                },
                // F22.10's banner action returns to the schedule step, not the task
                onEditSchedule = { createStep = CreateStep.Schedule },
                onSave = {
                    if (canSaveAutomation(scheduleVerdict, createName, createPrompt, createSaving)) {
                        createSaving = true
                        val schedule = scheduleChoice.toScheduleString()
                        val name = createName.trim()
                        val prompt = createPrompt.trim()
                        scope.launch {
                            // The reviewed values go to `add` UNCHANGED. A lost reply is reported, never replayed
                            // (K35): `add` has no idempotent receipt, so a retry could create a second job.
                            when (chat.createAutomation(name, schedule, prompt)) {
                                true -> {
                                    automationToast = KargaAutomationCopy.SAVED
                                    createStep = null
                                    readJobs()
                                }
                                false -> createStatus = KargaCreateCopy.REFUSED
                                // stay on the review: the user must see what may have been saved before leaving
                                null -> createUnconfirmed = true
                            }
                            createSaving = false
                        }
                    }
                },
                modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            )
            // only a status that STAYS on the review is drawn here: the screen that raised it is still on top.
            // The saved word used to be raised here together with `createStep = null`, which un-rendered this very
            // branch in the same update, so it was never seen (found on the device).
            createStatus?.takeIf { it == KargaCreateCopy.REFUSED }?.let { message ->
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                    KargaToast(message = message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        null -> {}
    }
    // the job stays on the page while it leaves
    var lastJob by remember { mutableStateOf<AutomationJob?>(null) }
    openJob?.let { lastJob = it }
    KargaPage(visible = openJob != null) {
        val job = lastJob ?: return@KargaPage
        BackHandler(onBack = { openJob = null })
        KargaAutomationDetail(
            name = job.name,
            facts = automationFacts(job),
            prompt = job.prompt,
            failedRun = automationTrouble(job),
            paused = job.paused || !job.enabled,
            reportsTo = deliversToLabel(job.deliver, targets.orEmpty()),
            onReportsTo = { askWhere(listOf(job)) },
            onDelete = { deleteFor = listOf(job) },
            onBack = { openJob = null },
            onPauseToggle = { toggleAutomation(job) },
            toast = automationToast.takeIf { openJob != null },
            onToastExpired = { automationToast = null },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
    KargaSheetHost(target = reportFor, onDismiss = { reportFor = null }) { jobs ->
        KargaDeliverySheet(
            // several start from what they have in common, or from this app
            deliver = jobs.map { it.deliver }.distinct().singleOrNull() ?: BOT_CHAT_DELIVER.takeIf { jobs.size > 1 },
            targets = targets.orEmpty(),
            bot = bot,
            count = jobs.size,
            onClose = { reportFor = null },
            onSave = { deliver ->
                reportFor = null
                selection.end()
                saveWhere(jobs, deliver)
            },
        )
    }
    KargaDialogHost(target = deleteFor, onDismiss = { deleteFor = null }) { jobs ->
        KargaDialog(
            title = KargaAutomationBulkCopy.deleteTitle(jobs.size, jobs.first().name),
            body = KargaAutomationBulkCopy.deleteBody(jobs.size),
            confirmLabel = KargaAutomationCopy.DELETE,
            confirmDanger = true,
            onConfirm = {
                deleteFor = null
                selection.end()
                delete(jobs)
            },
            cancelLabel = KargaChatsCopy.CANCEL,
            onCancel = { deleteFor = null },
        )
    }
}
