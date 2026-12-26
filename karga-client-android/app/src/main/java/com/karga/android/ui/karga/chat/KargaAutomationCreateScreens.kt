package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.chat.KargaNoticeTone
import com.karga.android.ui.karga.kit.KargaDetailRow
import com.karga.android.ui.karga.kit.KargaOutlinedPill
import com.karga.android.ui.karga.kit.KargaSheetHeader
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSummaryCard
import com.karga.android.ui.karga.kit.KargaTextField
import com.karga.android.ui.karga.kit.KargaTopBar
import java.util.Locale

// ── F22: the guided automation flow, as designed ──────────────────────────────
// Three steps (F22.03 Task → F22.04–07 Schedule → F22.09 Review), a bottom-sheet time wheel (F22.05)
// and a calendar (F22.08). Everything below composes the existing kit (segmented control, picker
// cells, summary card, banner, pill button) with the design's tokens — no new visual language.

/** Figma `Step heading` (166:11649): the step counter in caption over the step's title. */
@Composable
private fun StepHeading(step: String, title: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(step, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        BasicText(title, style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary))
    }
}

/** Figma `Section header` (27:253): the group label above a control or list. */
@Composable
private fun SectionHeader(text: String) {
    Box(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 16.dp, bottom = 6.dp)) {
        BasicText(text, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
    }
}

/**
 * Figma `Picker cell` (166:11514): one touch target for a weekday, a month day or a wheel value.
 * Selected is the neutral inverse; unselected is plain. [muted] is secondary context, never selection.
 */
@Composable
/** A cell of a wheel or a calendar. The one chosen says so; the wheel's middle one, the value chosen, takes no tap. */
private fun PickerCell(label: String, selected: Boolean, onClick: (() -> Unit)?, modifier: Modifier = Modifier, muted: Boolean = false) {
    Box(
        modifier
            .height(48.dp)
            .clip(KargaShapes.pill)
            .background(if (selected) KargaTokenColors.bgInverse else Color.Transparent, KargaShapes.pill)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .semantics { this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = KargaTokenType.label.copy(
                color = when {
                    selected -> KargaTokenColors.textInverse
                    muted -> KargaTokenColors.textSecondary
                    else -> KargaTokenColors.textPrimary
                },
            ),
        )
    }
}

/**
 * F22.03 — Task. The step heading, then the name and the instructions. Nothing is sent yet;
 * [onContinue] hands the draft to the schedule step.
 */
@Composable
internal fun KargaAutomationCompose(
    choice: ScheduleChoice,
    name: String,
    prompt: String,
    onChoice: (ScheduleChoice) -> Unit,
    onName: (String) -> Unit,
    onPrompt: (String) -> Unit,
    onBack: () -> Unit,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaCreateCopy.NEW, onBack = onBack)
        Column(
            // imePadding: on a 360x740 dp phone the fields sit where the keyboard lands; without it the
            // focused field is hidden under the IME and cannot scroll into view (seen on the S9).
            Modifier.weight(1f).fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            StepHeading(KargaCreateCopy.STEP_TASK, KargaCreateCopy.TASK_TITLE)
            KargaTextField(label = KargaCreateCopy.NAME, value = name, onValueChange = onName)
            KargaTextField(label = KargaCreateCopy.PROMPT, value = prompt, onValueChange = onPrompt, helper = KargaCreateCopy.PROMPT_HINT)
        }
        PrimaryAction(KargaCreateCopy.CONTINUE, enabled = name.isNotBlank() && prompt.isNotBlank(), onClick = onContinue)
    }
}

/** The screen's one full-width pill action (Figma `Actions`, 16 dp side margins, 8 dp vertical). */
@Composable
private fun PrimaryAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 8.dp)) {
        KargaButton(label = label, kind = KargaButtonKind.Primary, onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth())
    }
}

/**
 * F22.04–F22.07 — Schedule. The segmented control chooses the kind; each kind shows its own
 * controls; a preview of the chosen schedule sits above the action. The time (F22.05) and the date
 * (F22.08) open as bottom sheets, so no time or date is ever typed.
 */
@Composable
internal fun KargaAutomationSchedule(
    choice: ScheduleChoice,
    onChoice: (ScheduleChoice) -> Unit,
    onBack: () -> Unit,
    onReview: () -> Unit,
    /** The sheet that is open, if any (F22.05 time / F22.08 date). Hoisted: the caller owns it. */
    picker: SchedulePicker?,
    /** No default on purpose: a caller that forgets to wire this gets a compile error, not an inert row. */
    onPicker: (SchedulePicker?) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaCreateCopy.NEW, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            StepHeading(KargaCreateCopy.STEP_SCHEDULE, KargaCreateCopy.SCHEDULE_TITLE)
            KargaSegmentedControl(
                options = ScheduleKind.entries.map { it.label },
                selected = ScheduleKind.entries.indexOf(choice.kind),
                onSelect = { onChoice(choice.copy(kind = ScheduleKind.entries[it])) },
            )
            when (choice.kind) {
                ScheduleKind.WEEKLY -> WeeklyControls(choice, onChoice) { onPicker(SchedulePicker.Time) }
                ScheduleKind.REPEAT -> IntervalControls(choice, onChoice)
                ScheduleKind.ONCE -> OnceControls(choice, onChooseTime = { onPicker(SchedulePicker.Time) }, onChooseDate = { onPicker(SchedulePicker.Date) })
            }
            SchedulePreview(choice)
        }
        PrimaryAction(KargaCreateCopy.REVIEW_SCHEDULE, enabled = choice.isComplete(), onClick = onReview)
    }
    picker?.let { current ->
        SchedulePickerSheet(
            which = current, choice = choice,
            onDismiss = { onPicker(null) },
            onTime = { h, m ->
                val hh = h.toString().padStart(2, '0'); val mm = m.toString().padStart(2, '0')
                // the wheel serves both the weekly time and the once time; write the one that is in use
                onChoice(if (choice.kind == ScheduleKind.ONCE) choice.copy(onceTime = "$hh:$mm") else choice.copy(hourText = h.toString(), minuteText = mm))
                onPicker(null)
            },
            onDate = { iso -> onChoice(choice.copy(onceDate = iso)); onPicker(null) },
        )
    }
}

/** Which sheet is open: F22.05's time wheel, or F22.08's calendar. */
internal enum class SchedulePicker { Time, Date }

/** F22.04: seven weekday cells, then a `List row` for the time. */
@Composable
private fun WeeklyControls(choice: ScheduleChoice, onChoice: (ScheduleChoice) -> Unit, onPickTime: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SectionHeader(KargaCreateCopy.DAY_OF_WEEK)
        Row(Modifier.fillMaxWidth()) {
            DAYS.forEachIndexed { index, day ->
                // "Mo Tu We Th Fr Sa Su", Monday first as in the design
                PickerCell(WEEKDAY_SHORT[index], selected = choice.day == day, onClick = { onChoice(choice.copy(day = day)) }, modifier = Modifier.weight(1f))
            }
        }
        ListRowTime(choice.hourText, choice.minuteText, onClick = onPickTime)
    }
}

/** Figma `List row` (27:341) as the Time row: a clock, the label and value, a chevron. */
@Composable
private fun ListRowTime(hour: String, minute: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(KargaShapes.md).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Image(painterResource(R.drawable.karga_automation_clock), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(KargaCreateCopy.TIME, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            BasicText(timeLabel(hour, minute), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        Image(painterResource(R.drawable.karga_automation_chevron), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconSecondary))
    }
}

/**
 * F22.07's Date and Time rows: in the design these carry NO leading icon — just the label, the
 * value and the chevron (unlike the weekly Time row, which has the clock).
 */
@Composable
private fun ListRowPlain(label: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(KargaShapes.md).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(label, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            BasicText(value, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        Image(painterResource(R.drawable.karga_automation_chevron), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconSecondary))
    }
}

/** F22.06: quick-interval chips, then a stepper for the count and a Minutes / Hours switch. */
@Composable
private fun IntervalControls(choice: ScheduleChoice, onChoice: (ScheduleChoice) -> Unit) {
    val minutes = (choice.countText.trim().toIntOrNull() ?: 0).let { if (choice.unit == "hours") it * 60 else it }
    Column(Modifier.fillMaxWidth()) {
        SectionHeader(KargaCreateCopy.QUICK_INTERVALS)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QUICK_INTERVALS.forEach { (label, mins) ->
                KargaOutlinedPill(label = label, onClick = { onChoice(choice.fromMinutes(mins)) }, selected = minutes == mins)
            }
        }
        SectionHeader(KargaCreateCopy.REPEAT_EVERY)
        Stepper(
            value = choice.countText.trim().ifBlank { "0" },
            onDecrement = { onChoice(choice.countBy(-1)) },
            onIncrement = { onChoice(choice.countBy(1)) },
        )
        KargaSegmentedControl(
            options = listOf(KargaCreateCopy.MINUTES, KargaCreateCopy.HOURS),
            selected = if (choice.unit == "hours") 1 else 0,
            onSelect = { onChoice(choice.copy(unit = if (it == 1) "hours" else "minutes")) },
        )
    }
}

/** Figma's `−  30  +` stepper: round outline buttons either side of the value. */
@Composable
private fun Stepper(value: String, onDecrement: () -> Unit, onIncrement: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        StepButton("−", onDecrement)
        BasicText(value, style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center), modifier = Modifier.weight(1f))
        StepButton("+", onIncrement)
    }
}

@Composable
private fun StepButton(glyph: String, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(KargaShapes.pill).background(KargaTokenColors.bgSurface, KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(glyph, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

/** F22.07: Date and Time as two icon-less list rows (4 dp apart, as designed); both open pickers. */
@Composable
private fun OnceControls(choice: ScheduleChoice, onChooseTime: () -> Unit, onChooseDate: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionHeader(KargaCreateCopy.RUN_ONCE)
        ListRowPlain(KargaCreateCopy.DATE, dateLabel(choice.onceDate), onClick = onChooseDate)
        ListRowPlain(KargaCreateCopy.TIME, timeLabel(choice.onceTime.substringBefore(':').ifBlank { "9" }, choice.onceTime.substringAfter(':', "00")), onClick = onChooseTime)
    }
}

/** F22.04's `Schedule preview`: the summary card, then the time-zone note. */
@Composable
private fun SchedulePreview(choice: ScheduleChoice) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeader(KargaCreateCopy.PREVIEW)
        KargaSummaryCard(title = previewLine(choice), icon = R.drawable.karga_automation_schedule, rows = emptyList())
        BasicText(KargaCreateCopy.PREVIEW_NOTE, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    }
}

/** What the preview card reads. This is what the PICKER means; Hermes confirms it on the review. */
internal fun previewLine(choice: ScheduleChoice): String = when (choice.kind) {
    ScheduleKind.WEEKLY -> "Every ${DAYS.firstOrNull { it == choice.day }?.replaceFirstChar { it.uppercase() } ?: choice.day} at ${timeLabel(choice.hourText, choice.minuteText)}"
    ScheduleKind.REPEAT -> {
        val n = choice.countText.trim().toIntOrNull() ?: 0
        "Every $n ${if (choice.unit == "hours") "hour" else "minute"}${if (n == 1) "" else "s"}"
    }
    ScheduleKind.ONCE -> dateLabel(choice.onceDate) + " at " + timeLabel(choice.onceTime.substringBefore(':').ifBlank { "0" }, choice.onceTime.substringAfter(':', "00"))
}

/** "17:00" from raw parts; an incomplete part reads as 0 rather than as a blank card. */
internal fun timeLabel(hour: String, minute: String): String =
    "%02d:%02d".format(Locale.ROOT, (hour.trim().toIntOrNull() ?: 0).coerceIn(0, 23), (minute.trim().toIntOrNull() ?: 0).coerceIn(0, 59))

/** "Tue, 15 Dec 2026" from an ISO date, or the placeholder from the design until one is chosen. */
internal fun dateLabel(isoDate: String): String {
    val m = Regex("""(\d{4})-(\d{2})-(\d{2})""").matchEntire(isoDate.trim()) ?: return "Pick a date"
    return runCatching {
        val d = java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        val day = d.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.ROOT)
        val mon = d.month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.ROOT)
        "$day, ${d.dayOfMonth} $mon ${d.year}"
    }.getOrDefault("Pick a date")
}

private val WEEKDAY_SHORT = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
private val QUICK_INTERVALS = listOf("15 min" to 15, "30 min" to 30, "1 hour" to 60, "2 hours" to 120)

private fun ScheduleChoice.fromMinutes(mins: Int): ScheduleChoice =
    if (mins % 60 == 0) copy(countText = (mins / 60).toString(), unit = "hours") else copy(countText = mins.toString(), unit = "minutes")

private fun ScheduleChoice.countBy(delta: Int): ScheduleChoice =
    copy(countText = ((countText.trim().toIntOrNull() ?: 0) + delta).coerceIn(1, 10_000).toString())

/**
 * F22.05 (time wheel) and F22.08 (calendar), on the `Picker sheet / Surface` (166:11519): the kit's
 * sheet header, the content, and one pill action, over the scrim. Nothing is typed: the user picks.
 */
@Composable
private fun SchedulePickerSheet(
    which: SchedulePicker,
    choice: ScheduleChoice,
    onDismiss: () -> Unit,
    onTime: (Int, Int) -> Unit,
    onDate: (String) -> Unit,
) {
    BackHandler(onBack = onDismiss)
    KargaScrim(onDismiss = onDismiss)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.fillMaxWidth().background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sheet).navigationBarsPadding()) {
            when (which) {
                SchedulePicker.Time -> TimeWheel(choice, onDismiss, onTime)
                SchedulePicker.Date -> CalendarPicker(choice, onDismiss, onDate)
            }
        }
    }
}

/**
 * F22.05's wheel: three rows per column — the neighbours above and below are visible and tappable,
 * the middle one is the selection. Tapping a neighbour moves the selection to it.
 */
@Composable
private fun TimeWheel(choice: ScheduleChoice, onDismiss: () -> Unit, onTime: (Int, Int) -> Unit) {
    val start = if (choice.kind == ScheduleKind.ONCE) choice.onceTime else "${choice.hourText}:${choice.minuteText}"
    var hour by remember { mutableIntStateOf(start.substringBefore(':').trim().toIntOrNull()?.coerceIn(0, 23) ?: 9) }
    var minute by remember { mutableIntStateOf(start.substringAfter(':', "0").trim().toIntOrNull()?.coerceIn(0, 59) ?: 0) }
    KargaSheetHeader(title = KargaCreateCopy.CHOOSE_TIME, subtitle = KargaCreateCopy.CHOOSE_TIME_NOTE, onClose = onDismiss)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
        WheelColumn(KargaCreateCopy.HOUR, hour, 0..23, "%02d") { hour = it }
        WheelColumn(KargaCreateCopy.MINUTE, minute, 0..59, "%02d") { minute = it }
    }
    PrimaryAction(KargaCreateCopy.SET_TIME, enabled = true) { onTime(hour, minute) }
}

/** One wheel column: the caption, then previous / selected / next. */
@Composable
private fun WheelColumn(caption: String, value: Int, range: IntRange, format: String, onPick: (Int) -> Unit) {
    val n = range.last - range.first + 1
    val prev = range.first + ((value - range.first - 1) + n) % n
    val next = range.first + ((value - range.first + 1)) % n
    Column(Modifier.width(116.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(caption, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center), modifier = Modifier.fillMaxWidth())
        PickerCell(format.format(Locale.ROOT, prev), selected = false, onClick = { onPick(prev) }, modifier = Modifier.fillMaxWidth(), muted = true)
        PickerCell(format.format(Locale.ROOT, value), selected = true, onClick = null, modifier = Modifier.fillMaxWidth())
        PickerCell(format.format(Locale.ROOT, next), selected = false, onClick = { onPick(next) }, modifier = Modifier.fillMaxWidth(), muted = true)
    }
}

/**
 * F22.08's calendar: the month with a chevron either side, a Mo–Su header, and a grid of day cells.
 * Days outside the month are muted context (the design shows them), never selectable.
 */
@Composable
private fun CalendarPicker(choice: ScheduleChoice, onDismiss: () -> Unit, onDate: (String) -> Unit) {
    val initial = runCatching { java.time.LocalDate.parse(choice.onceDate.trim()) }.getOrNull() ?: java.time.LocalDate.now()
    var shown by remember { mutableStateOf(java.time.YearMonth.from(initial)) }
    var picked by remember { mutableStateOf(initial) }
    // The default locale, NOT Locale.ROOT: ROOT carries no full month names in CLDR and yields
    // "Dec" where the design reads "December". The default also follows the user's language.
    val monthLabel = "${shown.month.getDisplayName(java.time.format.TextStyle.FULL, Locale.getDefault())} ${shown.year}"
    KargaSheetHeader(title = KargaCreateCopy.CHOOSE_DATE, subtitle = KargaCreateCopy.CHOOSE_DATE_NOTE, onClose = onDismiss)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StepButton("‹") { shown = shown.minusMonths(1) }
            BasicText(monthLabel, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center), modifier = Modifier.weight(1f))
            StepButton("›") { shown = shown.plusMonths(1) }
        }
        // Monday first, as the design's header reads Mo Tu We Th Fr Sa Su
        val first = shown.atDay(1)
        val lead = (first.dayOfWeek.value + 6) % 7
        val daysInMonth = shown.lengthOfMonth()
        val cells = lead + daysInMonth
        val rows = (cells + 6) / 7
        Row(Modifier.fillMaxWidth()) { WEEKDAY_SHORT.forEach { BasicText(it, Modifier.weight(1f), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center)) } }
        repeat(rows) { week ->
            Row(Modifier.fillMaxWidth()) {
                repeat(7) { dow ->
                    val index = week * 7 + dow - lead
                    val inMonth = index in 0 until daysInMonth
                    val date = shown.atDay(1).plusDays(index.toLong())
                    PickerCell(
                        label = date.dayOfMonth.toString(),
                        // a day outside the month is muted context, and takes no tap; today/selected are the only highlights
                        selected = inMonth && date == picked,
                        muted = !inMonth,
                        onClick = if (inMonth) { { picked = date } } else null,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
    PrimaryAction(KargaCreateCopy.SET_DATE, enabled = true) { onDate(picked.toString()) }
}

/**
 * F22.09–F22.11 — the mandatory review. Shows what Hermes itself made of the schedule (its summary
 * AND its own schedule string, verbatim), the task, and the server settings that will apply.
 * [onVerdict] is asked once on entry and again whenever the schedule string changes.
 * Save is enabled ONLY on a `Parsed` verdict; an unparsable schedule offers `Edit schedule`.
 */
@Composable
internal fun KargaAutomationReview(
    choice: ScheduleChoice,
    name: String,
    prompt: String,
    verdict: ScheduleVerdict?,
    saving: Boolean,
    unconfirmed: Boolean,
    onVerdict: (ScheduleVerdict?) -> Unit,
    parse: suspend (String) -> ScheduleVerdict,
    onBack: () -> Unit,
    onEditSchedule: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Ask Hermes what this schedule means. Cancelled/restarted automatically if the string changes.
    LaunchedEffect(choice.toScheduleString()) { onVerdict(null); onVerdict(parse(choice.toScheduleString())) }
    val canSave = canSaveAutomation(verdict, name, prompt, saving)
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaCreateCopy.NEW, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            StepHeading(KargaCreateCopy.STEP_REVIEW, KargaCreateCopy.REVIEW_TITLE)
            when {
                // F22.11: Hermes may or may not have applied the save (K35: `add` has no receipt)
                unconfirmed -> KargaNoticeBanner(KargaCreateCopy.UNCONFIRMED, action = null, onAction = {}, tone = KargaNoticeTone.Warning)
                // F22.10: Hermes refused to read the schedule — the banner offers the way back
                verdict is ScheduleVerdict.Unparsable -> KargaNoticeBanner(KargaCreateCopy.REVIEW_UNPARSABLE, action = KargaCreateCopy.EDIT_SCHEDULE, onAction = onEditSchedule, tone = KargaNoticeTone.Danger)
                verdict is ScheduleVerdict.Unavailable -> KargaNoticeBanner(KargaCreateCopy.REVIEW_UNAVAILABLE, action = null, onAction = {}, tone = KargaNoticeTone.Warning)
                else -> Unit
            }
            // F22.09 (and F22.11, which keeps the card so the user sees exactly what may have been
            // saved): the reading, then Hermes's own schedule string and the zone it will run in.
            val parsed = verdict as? ScheduleVerdict.Parsed
            // the card is the reading; without one, the banner above is the whole story
            reviewScheduleLine(verdict)?.let { reading ->
            KargaSummaryCard(
                title = reading, icon = R.drawable.karga_automation_schedule,
                rows = if (parsed != null) listOf<Pair<String, String?>>(
                    KargaCreateCopy.REVIEW_SCHEDULE_ROW to parsed.expr.ifBlank { null },
                    KargaCreateCopy.REVIEW_TIME_ZONE to KargaCreateCopy.REVIEW_TIME_ZONE_VALUE,
                ) else emptyList(),
            )
            }
            SectionHeader(KargaCreateCopy.TASK)
            BasicText(name, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
            BasicText(prompt, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            SectionHeader(KargaCreateCopy.SERVER_SETTINGS)
            BasicText(KargaCreateCopy.SERVER_SETTINGS_STORE, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            BasicText(KargaCreateCopy.SERVER_SETTINGS_DEFAULTS, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        PrimaryAction(if (unconfirmed) KargaCreateCopy.BACK_TO else if (saving) KargaCreateCopy.SAVING else KargaCreateCopy.SAVE, enabled = if (unconfirmed) true else canSave) {
            if (unconfirmed) onBack() else onSave()
        }
    }
}
