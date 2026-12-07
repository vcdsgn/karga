package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ScheduleVerdict
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.Saver

/**
 * K35: the structured schedule the user picks, and the exact string it becomes. The picker never
 * produces free text; it produces one of the shapes Hermes's own `parse_schedule` accepts, and the
 * review screen then asks Hermes — not Karga — what that string means before anything is saved.
 */
/** F22.04's segmented control, left to right: Weekly · Interval · Once. */
internal enum class ScheduleKind(val label: String) { WEEKLY("Weekly"), REPEAT("Interval"), ONCE("Once") }

/** F22: the three steps of guided creation — Task (F22.03), Schedule (F22.04–07), Review (F22.09). Null = not creating. */
internal enum class CreateStep { Compose, Schedule, Review }

internal val DAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
internal val UNITS = listOf("minutes" to 1, "hours" to 60)

internal data class ScheduleChoice(
    val kind: ScheduleKind = ScheduleKind.WEEKLY,
    /** REPEAT: every [countText] [unit]. Raw text so the field can be cleared and retyped (K35). */
    val countText: String = "30",
    val unit: String = "minutes",
    /** WEEKLY: on [day] at [hourText]:[minuteText] (24 h, local to the Hermes profile's zone). */
    val day: String = "monday",
    val hourText: String = "9",
    val minuteText: String = "0",
    /** ONCE: an ISO local timestamp; Hermes fixes the zone. */
    val onceDate: String = "",
    val onceTime: String = "",
) {
    /** The string handed to `parse_schedule` and, unchanged, to `cron.manage add`. */
    fun toScheduleString(): String = when (kind) {
        ScheduleKind.REPEAT -> "every ${countText.trim()} $unit"
        ScheduleKind.WEEKLY -> "every $day ${hourText.trim().toInt()}:${minuteText.trim().toInt().toString().padStart(2, '0')}"
        ScheduleKind.ONCE -> "${onceDate.trim()}T${onceTime.trim()}"
    }

    /** Everything the generator needs is present. (Whether Hermes agrees is the review's job.) */
    fun isComplete(): Boolean = when (kind) {
        ScheduleKind.REPEAT -> (countText.trim().toIntOrNull() ?: 0) in 1..10_000
        ScheduleKind.WEEKLY -> day in DAYS && (hourText.trim().toIntOrNull() ?: -1) in 0..23 && (minuteText.trim().toIntOrNull() ?: -1) in 0..59
        ScheduleKind.ONCE -> Regex("""\d{4}-\d{2}-\d{2}""").matches(onceDate.trim()) && Regex("""\d{1,2}:\d{2}""").matches(onceTime.trim())
    }
}

/** Saves the whole draft across an activity recreate (a theme change at sunset must not lose it). Field order is the contract. */
internal val ScheduleChoiceSaver: Saver<ScheduleChoice, Any> = listSaver(
    save = { choice -> listOf(choice.kind.name, choice.countText, choice.unit, choice.day, choice.hourText, choice.minuteText, choice.onceDate, choice.onceTime) },
    restore = { ScheduleChoice(ScheduleKind.valueOf(it[0] as String), it[1] as String, it[2] as String, it[3] as String, it[4] as String, it[5] as String, it[6] as String, it[7] as String) },
)

internal object KargaCreateCopy {
    const val NEW = "New automation"
    // F22.03 · the task step
    const val STEP_TASK = "1 of 3 · Task"
    const val TASK_TITLE = "What should Hermes do?"
    const val NAME = "Name"
    const val PROMPT = "Instructions"
    const val PROMPT_HINT = "What Hermes should do each time"
    // F22.04–F22.07 · the schedule step
    const val STEP_SCHEDULE = "2 of 3 · Schedule"
    const val SCHEDULE_TITLE = "When should it run?"
    const val DAY_OF_WEEK = "Day of the week"
    const val QUICK_INTERVALS = "Quick intervals"
    const val REPEAT_EVERY = "Repeat every"
    const val MINUTES = "Minutes"
    const val HOURS = "Hours"
    const val RUN_ONCE = "Run once"
    const val TIME = "Time"
    const val DATE = "Date"
    const val PREVIEW = "Schedule preview"
    const val PREVIEW_NOTE = "Uses the time zone configured in Hermes."
    const val CONTINUE = "Continue"
    /** The schedule step's action. (The review's row of the same name is [REVIEW_SCHEDULE_ROW].) */
    const val REVIEW_SCHEDULE = "Review schedule"
    // the pickers
    const val CHOOSE_TIME = "Choose time"
    const val CHOOSE_TIME_NOTE = "24-hour time · Hermes time zone"
    const val CHOOSE_DATE = "Choose date"
    const val CHOOSE_DATE_NOTE = "Pick the day it should run"
    const val HOUR = "Hour"
    const val MINUTE = "Minute"
    const val SET_TIME = "Set time"
    const val SET_DATE = "Set date"
    // F22.09 · review
    const val STEP_REVIEW = "3 of 3 · Review"
    const val REVIEW_TITLE = "Review automation"
    const val REVIEW_SCHEDULE_ROW = "Hermes schedule"
    const val REVIEW_TIME_ZONE = "Time zone"
    const val REVIEW_TIME_ZONE_VALUE = "Configured in Hermes"
    const val TASK = "Task"
    const val SERVER_SETTINGS = "Server settings"
    const val SERVER_SETTINGS_STORE = "Automation store: server default."
    /**
     * V, 2026-12-07, in place of the frame's "…repeat count, context and delivery.": delivery is no longer a Hermes
     * default here. The app names the target (`GatewayChatPort.createAutomation`, the server's own Bot Chat, which
     * is the app's cron channel); without it Hermes would default the job to `local`, saved and delivered nowhere.
     */
    const val SERVER_SETTINGS_DEFAULTS = "Uses Hermes defaults for repeat count and context. Results are delivered here."
    const val SAVE = "Save automation"
    // F22.10 · the schedule Hermes refused
    const val REVIEW_UNPARSABLE = "Hermes couldn’t verify this schedule. Edit it before saving."
    const val EDIT_SCHEDULE = "Edit schedule"
    // F22.11 · a save Hermes may or may not have applied (K35: `add` has no idempotent receipt)
    const val REVIEW_UNAVAILABLE = "Can’t reach Hermes to confirm the schedule. Try again."
    const val UNCONFIRMED = "Save not confirmed. Hermes may have saved this automation. Check the list before creating it again."
    const val BACK_TO = "Back to automations"
    // F22.12 · saved
    const val REFUSED = "Hermes refused this automation. Check the name isn’t already in use."
    const val SAVING = "Saving…"
    const val CHECKING = "Asking Hermes…"
    const val CLOSE = "Close"
}

/**
 * What the review's summary card reads, from Hermes's verdict alone. A verdict that is not a reading
 * (none yet, unparsable, unavailable) is said ONCE, by the banner — the card never echoes the problem
 * (F22.10: the banner already carries it), so it has no title in those states.
 */
internal fun reviewScheduleLine(verdict: ScheduleVerdict?): String? = when (verdict) {
    null -> null
    is ScheduleVerdict.Parsed -> verdict.summary.ifBlank { verdict.kind.replaceFirstChar { it.uppercase() } }
    is ScheduleVerdict.Unparsable -> null
    ScheduleVerdict.Unavailable -> null
}

/** Save is enabled only when Hermes itself has parsed the schedule. Never on a guess. */
internal fun canSaveAutomation(verdict: ScheduleVerdict?, name: String, prompt: String, saving: Boolean): Boolean =
    !saving && name.isNotBlank() && prompt.isNotBlank() && verdict is ScheduleVerdict.Parsed
