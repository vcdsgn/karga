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
import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.AutomationJobSaver
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.ScheduleVerdictSaver
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.kit.KargaPage
import kotlinx.coroutines.launch

/** The automations list sections (Figma F22.01): active jobs, then paused ones. A disabled job counts as paused. */
internal fun automationSections(jobs: List<AutomationJob>): List<KargaAutomationSection> {
    fun row(job: AutomationJob) = KargaAutomation(
        id = job.id,
        name = job.name,
        schedule = job.schedule,
        state = if (job.paused || !job.enabled) KargaAutomationState.Paused else KargaAutomationState.Active,
    )
    val active = jobs.filter { !it.paused && it.enabled }.map(::row)
    val paused = jobs.filter { it.paused || !it.enabled }.map(::row)
    return listOfNotNull(
        active.takeIf { it.isNotEmpty() }?.let { KargaAutomationSection(KargaAutomationCopy.ACTIVE_BADGE, it) },
        paused.takeIf { it.isNotEmpty() }?.let { KargaAutomationSection(KargaAutomationCopy.PAUSED_BADGE, it) },
    )
}

/** The detail facts (Figma F22.02). A value the server does not give shows a dash rather than a guess. */
internal fun automationFacts(job: AutomationJob): List<Pair<String, String>> = listOf(
    KargaAutomationCopy.SCHEDULE to job.schedule.ifBlank { "\u2014" },
    KargaAutomationCopy.NEXT_RUN to (job.nextRun ?: "\u2014"),
    KargaAutomationCopy.LAST_RUN to (job.lastRun ?: "\u2014"),
    KargaAutomationCopy.DELIVERS_TO to deliversToLabel(job.deliver),
)

/**
 * What "Delivers to" says for a job's `deliver`, as Hermes stores it. F22.02 has one state, "This app": a job whose
 * every target is bare [BOT_CHAT_DELIVER] reports into the server's own Bot Chat, which is this app's cron channel.
 * Any other value is shown as it is (`origin`, `telegram`, `local`, `origin,bot-chat`): the listing carries no origin
 * platform to name it by, and a wording for those is the design's to give, not a guess made here.
 */
internal fun deliversToLabel(deliver: String?): String {
    val targets = deliver.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
    return when {
        targets.isEmpty() -> "\u2014"
        targets.all { it.equals(BOT_CHAT_DELIVER, ignoreCase = true) } -> KargaAutomationCopy.DELIVERS_VALUE
        else -> deliver.orEmpty()
    }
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
    // pause or resume one job (F22): the list is read again after the server confirms; the open detail follows it
    fun toggleAutomation(job: AutomationJob) {
        scope.launch {
            val pause = !job.paused
            if (chat.setAutomationPaused(job.id, pause)) {
                automationJobs = chat.automations() ?: automationJobs
                if (openJob != null) openJob = automationJobs.firstOrNull { it.id == job.id }
            } else {
                // never silent: a refused toggle used to leave the switch exactly where it was, with no word
                automationToast = if (pause) KargaAutomationCopy.PAUSE_FAILED else KargaAutomationCopy.RESUME_FAILED
            }
        }
    }
    KargaPage(visible = open) {
        BackHandler(onBack = { onOpen(false) })
        // fetched whenever the list is composed open, so a recreated activity (a theme change at sunset) shows the
        // jobs as well, not an empty list until the user closes and opens it again; and again when the connection
        // is back. A fetch that failed while reconnecting keeps the previous rows standing without a word (found on
        // the S9: after an unconfirmed save Hermes had the job, and the list still showed the old four).
        var jobsRead by remember { mutableStateOf(false) }
        LaunchedEffect(open, connection) {
            if (connection == ConnectionNote.Online) {
                automationJobs = chat.automations() ?: automationJobs
                jobsRead = true
            }
        }
        KargaAutomationsList(
            loading = !jobsRead,
            sections = automationSections(automationJobs),
            onBack = { onOpen(false) },
            // by id, never by name: two jobs may share a name, and Hermes refuses an ambiguous one
            onOpen = { row -> openJob = automationJobs.firstOrNull { it.id == row.id } },
            onToggle = { row -> automationJobs.firstOrNull { it.id == row.id }?.let(::toggleAutomation) },
            toast = automationToast,
            onToastExpired = { automationToast = null },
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
                        scope.launch { automationJobs = chat.automations() ?: automationJobs }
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
                                    automationJobs = chat.automations() ?: automationJobs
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
    val detailJob = openJob
    if (detailJob != null) {
        BackHandler(onBack = { openJob = null })
        KargaAutomationDetail(
            name = detailJob.name,
            facts = automationFacts(detailJob),
            prompt = detailJob.prompt,
            failedRun = detailJob.lastStatus?.takeIf { it.contains("fail", ignoreCase = true) || it.contains("error", ignoreCase = true) },
            paused = detailJob.paused,
            onBack = { openJob = null },
            onPauseToggle = { toggleAutomation(detailJob) },
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
        )
    }
}
