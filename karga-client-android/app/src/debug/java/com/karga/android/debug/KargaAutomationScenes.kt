package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaAutomation
import com.karga.android.ui.karga.chat.KargaAutomationCopy
import com.karga.android.ui.karga.chat.KargaAutomationDetail
import com.karga.android.ui.karga.chat.KargaAutomationCompose
import com.karga.android.ui.karga.chat.KargaAutomationReview
import com.karga.android.ui.karga.chat.KargaAutomationSchedule
import com.karga.android.ui.karga.chat.SchedulePicker
import com.karga.android.ui.karga.chat.ScheduleChoice
import com.karga.android.ui.karga.chat.ScheduleKind
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.karga.chat.KargaAutomationSection
import com.karga.android.ui.karga.chat.KargaAutomationState
import com.karga.android.ui.karga.chat.KargaAutomationsList
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaToast
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaTopBar

/** The four Flow 22 frames: the list, one automation, the new-automation prompt, and the created turn. */
/** One fixture per designed F22 frame, so a render maps 1:1 to its Figma counterpart. */
internal enum class AutomationFrame { List, Detail, Task, ScheduleWeekly, ScheduleInterval, ScheduleOnce, TimePicker, DatePicker, Review, ReviewFailed, ReviewUnconfirmed }

internal const val AUTOMATION_DRAFT = "Every Friday at 17:00, check disk space on all hosts and tell me if any is over 80%"
internal const val AUTOMATION_CREATED_REPLY = "Saved “Disk check”. It runs Fridays at 17:00 and reports here only when a host is over 80%. First run: this Friday."
internal val AUTOMATION_SECTIONS = listOf(
    KargaAutomationSection(
        KargaAutomationCopy.ACTIVE_BADGE,
        listOf(
            KargaAutomation("Morning briefing", "Every day at 07:00 · next in 9h", KargaAutomationState.Active, "morning-briefing"),
            KargaAutomation("Backup check", "Daily at 07:00 · for goal: 3 good nights", KargaAutomationState.Active, "backup-check"),
            KargaAutomation("Inbox digest", "Weekdays at 18:00 · last run failed", KargaAutomationState.Active, "inbox-digest"),
        ),
    ),
    KargaAutomationSection("Paused", listOf(KargaAutomation("Weekly NAS report", "Sundays at 09:00", KargaAutomationState.Paused, "weekly-nas-report"))),
)

/** One Flow 22 frame. Each is a full screen: the list and the detail, or the chat that creates an automation. */
@Composable
internal fun AutomationFlowScene(frame: AutomationFrame) {
    when (frame) {
        AutomationFrame.List -> KargaAutomationsList(sections = AUTOMATION_SECTIONS, onBack = {}, onOpen = {}, onToggle = {}, onNew = {})
        AutomationFrame.Detail -> KargaAutomationDetail(
            name = "Inbox digest",
            facts = listOf(KargaAutomationCopy.RUNS to "Weekdays at 18:00", KargaAutomationCopy.NEXT_RUN to "Today at 18:00", KargaAutomationCopy.LAST_RUN to "Yesterday at 18:00"),
            prompt = "Summarize unread email from today in five bullets. Flag anything that needs a reply.",
            failedRun = KargaAutomationCopy.runFailed("the mail skill couldn't sign in."),
            paused = false,
            onBack = {},
            onPauseToggle = {},
        )
        // F22.03–F22.11: the guided flow. The screens are the real ones; Hermes's lookup is stubbed.
        AutomationFrame.Task -> KargaAutomationCompose(
            choice = ScheduleChoice(), name = "Disk check",
            prompt = "Review the disk-space report and flag any volume above 80%.",
            onChoice = {}, onName = {}, onPrompt = {}, onBack = {}, onContinue = {},
        )
        AutomationFrame.ScheduleWeekly -> scheduleFixture(ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "friday", hourText = "17", minuteText = "0"))
        AutomationFrame.ScheduleInterval -> scheduleFixture(ScheduleChoice(kind = ScheduleKind.REPEAT, countText = "30", unit = "minutes"))
        AutomationFrame.ScheduleOnce -> scheduleFixture(ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "2026-12-15", onceTime = "17:00"))
        AutomationFrame.TimePicker -> scheduleFixture(ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "friday", hourText = "17", minuteText = "0"), picker = F22PickerFixture.Time)
        AutomationFrame.DatePicker -> scheduleFixture(ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "2026-12-15", onceTime = "17:00"), picker = F22PickerFixture.Date)
        AutomationFrame.Review -> reviewFixture(ScheduleVerdict.Parsed("cron", "Every Friday at 17:00", "0 17 * * 5"))
        AutomationFrame.ReviewFailed -> reviewFixture(ScheduleVerdict.Unparsable("day out of range"))
        AutomationFrame.ReviewUnconfirmed -> reviewFixture(ScheduleVerdict.Parsed("cron", "Every Friday at 17:00", "0 17 * * 5"), unconfirmed = true)
    }
}

@Composable
private fun scheduleFixture(choice: ScheduleChoice, picker: F22PickerFixture? = null) {
    // F22.05 / F22.08: the fixture starts with the sheet already open (the screen's state is hoisted)
    var open by remember { mutableStateOf(picker) }
    KargaAutomationSchedule(
        choice = choice, onChoice = {}, onBack = {}, onReview = {},
        picker = when (open) { F22PickerFixture.Time -> SchedulePicker.Time; F22PickerFixture.Date -> SchedulePicker.Date; null -> null },
        onPicker = { p -> open = when (p) { SchedulePicker.Time -> F22PickerFixture.Time; SchedulePicker.Date -> F22PickerFixture.Date; null -> null } },
    )
}

internal enum class F22PickerFixture { Time, Date }

@Composable
private fun reviewFixture(verdict: ScheduleVerdict, unconfirmed: Boolean = false) {
    KargaAutomationReview(
        choice = ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "friday", hourText = "17", minuteText = "0"),
        name = "Disk check", prompt = "Review the disk-space report and flag any volume above 80%.",
        verdict = verdict, saving = false, unconfirmed = unconfirmed, onVerdict = {},
        parse = { verdict }, onBack = {}, onEditSchedule = {}, onSave = {},
    )
}
