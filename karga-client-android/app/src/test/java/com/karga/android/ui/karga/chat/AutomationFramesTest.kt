package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.AUTOMATION_CREATED_REPLY
import com.karga.android.debug.AUTOMATION_DRAFT
import com.karga.android.debug.AUTOMATION_SECTIONS
import com.karga.android.debug.AutomationFlowScene
import com.karga.android.debug.AutomationFrame
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 22 (F22.01–F22.04) on the 412 × 915 canvas: the list, the detail, the prompt, the created turn, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class AutomationFramesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F22 01 the list groups automations into On and Paused, with their schedules`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.List) }
        compose.onNodeWithText("Automations").assertIsDisplayed()
        compose.onNodeWithText("On").assertIsDisplayed()
        compose.onNodeWithText("Paused").assertIsDisplayed()
        AUTOMATION_SECTIONS.flatMap { it.items }.forEach { compose.onNodeWithText(it.name).assertIsDisplayed() }
        compose.onNodeWithText("Weekdays at 18:00 · last run failed").assertIsDisplayed()
        compose.onNodeWithText("New automation").assertIsDisplayed()
        save("F22.01-automations")
    }

    @Test
    fun `F22 12 a toast sits above the New automation button, and clears`() {
        var expired = 0
        compose.setContent {
            KargaAutomationsList(
                sections = AUTOMATION_SECTIONS, onBack = {}, onOpen = {}, onToggle = {}, onNew = {},
                toast = "Automation saved", onToastExpired = { expired++ },
            )
        }
        val toast = compose.onNodeWithText("Automation saved").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val button = compose.onNodeWithText("New automation").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("the toast (bottom ${toast.bottom}) must sit above the button (top ${button.top})", toast.bottom <= button.top)
        org.junit.Assert.assertEquals("the button is still there beneath it", 1, compose.onAllNodes(androidx.compose.ui.test.hasText("New automation")).fetchSemanticsNodes().size)
        compose.mainClock.advanceTimeBy(4_200)
        compose.waitForIdle()
        org.junit.Assert.assertEquals("the toast clears itself after 4 s", 1, expired)
    }

    @Test
    fun `tapping an automation row opens it, and the list sends no toggle`() {
        var toggled: KargaAutomation? = null
        var opened: KargaAutomation? = null
        compose.setContent {
            KargaAutomationsList(
                sections = AUTOMATION_SECTIONS, onBack = {}, onOpen = { opened = it }, onToggle = { toggled = it }, onNew = {},
            )
        }
        compose.onNodeWithText("Weekly NAS report").performClick()
        assertEquals("Weekly NAS report", opened?.name)
        assertEquals(null, toggled)
    }

    @Test
    fun `F22 02 the detail shows the schedule facts, the prompt, the failed run and the pause action`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.Detail) }
        compose.onNodeWithText("On").assertIsDisplayed()
        compose.onNodeWithText("Weekdays at 18:00").assertIsDisplayed()
        compose.onNodeWithText("Today at 18:00").assertIsDisplayed()
        compose.onNodeWithText("Yesterday at 18:00").assertIsDisplayed()
        compose.onNodeWithText("Reports to").assertIsDisplayed()
        compose.onNodeWithText("This app").assertIsDisplayed()
        compose.onNodeWithText("What it does").assertIsDisplayed()
        compose.onNodeWithText("The last run failed: the mail skill couldn't sign in.").assertIsDisplayed()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
        save("F22.02-detail")
    }

    /** K36: Run now and Open run are intentionally absent until Hermes enforces owner/profile at action time. */
    @Test
    fun `K36 the detail offers neither Run now nor Open run`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.Detail) }
        compose.onNodeWithText("Run now").assertDoesNotExist()
        compose.onNodeWithText("Open run").assertDoesNotExist()
    }

    @Test
    fun `Pause sends its answer from the detail`() {
        var paused = 0
        compose.setContent {
            KargaAutomationDetail(
                name = "Inbox digest", facts = emptyList(), prompt = "p", failedRun = null, paused = false,
                onBack = {}, onPauseToggle = { paused++ },
            )
        }
        compose.onNodeWithText("Pause").performClick()
        assertEquals(1, paused)
    }

    // ── The guided flow, as designed (F22.03–F22.11) ──────────────────────────────
    // Each test asserts the designed structure and saves a render for the Figma comparison.

    /** F22.03: the task step — "1 of 3 · Task", the question, Name and Instructions. */
    @Test
    fun `F22 03 the task step asks what Hermes should do`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.Task) }
        compose.onNodeWithText("1 of 3 · Task").assertIsDisplayed()
        compose.onNodeWithText("What should Hermes do?").assertIsDisplayed()
        compose.onNodeWithText("Name").assertIsDisplayed()
        compose.onNodeWithText("Instructions").assertIsDisplayed()
        // the schedule is NOT on this step: it has its own
        compose.onNodeWithText("Weekly").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertIsDisplayed()
        save("F22.03-task")
    }

    /** F22.04: the schedule step — the segmented control, weekday cells, the Time row, the preview. */
    @Test
    fun `F22 04 the schedule step offers Weekly Interval Once and a weekday selector`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.ScheduleWeekly) }
        compose.onNodeWithText("2 of 3 · Schedule").assertIsDisplayed()
        compose.onNodeWithText("When should it run?").assertIsDisplayed()
        compose.onNodeWithText("Weekly").assertIsDisplayed()
        compose.onNodeWithText("Interval").assertIsDisplayed()
        compose.onNodeWithText("Once").assertIsDisplayed()
        compose.onNodeWithText("Day of the week").assertIsDisplayed()
        listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Time").assertIsDisplayed()
        compose.onNodeWithText("17:00").assertIsDisplayed()
        // the preview reads what the picker means; Hermes confirms it on the review
        compose.onNodeWithText("Every Friday at 17:00").assertIsDisplayed()
        compose.onNodeWithText("Uses the time zone configured in Hermes.").assertIsDisplayed()
        compose.onNodeWithText("Review schedule").assertIsDisplayed()
        save("F22.04-schedule-weekly")
    }

    /** F22.06: the interval step — quick chips, a stepper, and Minutes / Hours. No time is typed. */
    @Test
    fun `F22 06 the interval step offers quick intervals and a stepper`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.ScheduleInterval) }
        compose.onNodeWithText("Quick intervals").assertIsDisplayed()
        listOf("15 min", "30 min", "1 hour", "2 hours").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Repeat every").assertIsDisplayed()
        compose.onNodeWithText("30").assertIsDisplayed()
        compose.onNodeWithText("Minutes").assertIsDisplayed()
        compose.onNodeWithText("Hours").assertIsDisplayed()
        compose.onNodeWithText("Every 30 minutes").assertIsDisplayed()
        save("F22.06-schedule-interval")
    }

    /** F22.07: the once step — Date and Time as rows that open pickers; nothing is typed. */
    @Test
    fun `F22 07 the once step shows Date and Time as rows`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.ScheduleOnce) }
        compose.onNodeWithText("Run once").assertIsDisplayed()
        compose.onNodeWithText("Date").assertIsDisplayed()
        compose.onNodeWithText("Tue, 15 Dec 2026").assertIsDisplayed()
        compose.onNodeWithText("Time").assertIsDisplayed()
        compose.onNodeWithText("17:00").assertIsDisplayed()
        compose.onNodeWithText("Tue, 15 Dec 2026 at 17:00").assertIsDisplayed()
        save("F22.07-schedule-once")
    }

    /** F22.05: the time wheel — Hour and Minute columns, three rows each, the middle one selected. */
    @Test
    fun `F22 05 the time wheel shows the selection between its neighbours`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.TimePicker) }
        compose.onNodeWithText("Choose time").assertIsDisplayed()
        compose.onNodeWithText("24-hour time · Hermes time zone").assertIsDisplayed()
        compose.onNodeWithText("Hour").assertIsDisplayed()
        compose.onNodeWithText("Minute").assertIsDisplayed()
        compose.onNodeWithText("16").assertIsDisplayed()
        compose.onNodeWithText("17").assertIsDisplayed()
        compose.onNodeWithText("18").assertIsDisplayed()
        compose.onNodeWithText("59").assertIsDisplayed()
        compose.onNodeWithText("00").assertIsDisplayed()
        compose.onNodeWithText("01").assertIsDisplayed()
        compose.onNodeWithText("Set time").assertIsDisplayed()
        save("F22.05-time-picker")
    }

    /** F22.08: the calendar — the month, the Mo–Su header, and the picked day. */
    @Test
    fun `F22 08 the date picker shows a month grid`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.DatePicker) }
        compose.onNodeWithText("Choose date").assertIsDisplayed()
        compose.onNodeWithText("December 2026").assertIsDisplayed()
        listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("15").assertIsDisplayed()
        compose.onNodeWithText("Set date").assertIsDisplayed()
        save("F22.08-date-picker")
    }

    /** F22.09: the review shows Hermes's reading, its own schedule string, the task and the server settings. */
    @Test
    fun `F22 09 the review shows Hermes's schedule and enables Save once parsed`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.Review) }
        compose.onNodeWithText("3 of 3 · Review").assertIsDisplayed()
        compose.onNodeWithText("Review automation").assertIsDisplayed()
        compose.onNodeWithText("Every Friday at 17:00").assertIsDisplayed()
        // Hermes's own schedule string, verbatim — never Karga's rendering of it
        compose.onNodeWithText("Hermes schedule").assertIsDisplayed()
        compose.onNodeWithText("0 17 * * 5").assertIsDisplayed()
        compose.onNodeWithText("Time zone").assertIsDisplayed()
        compose.onNodeWithText("Configured in Hermes").assertIsDisplayed()
        compose.onNodeWithText("Task").assertIsDisplayed()
        compose.onNodeWithText("Disk check").assertIsDisplayed()
        compose.onNodeWithText("Server settings").assertIsDisplayed()
        // V, 2026-12-07: delivery is named by the app, not left to a Hermes default
        compose.onNodeWithText("Uses Hermes defaults for repeat count and context. Results are delivered here.").assertIsDisplayed()
        compose.onNodeWithText("Save automation").assertIsEnabled()
        save("F22.09-review")
    }

    /** F22.10: a schedule Hermes can't read — the danger banner offers `Edit schedule`; Save is disabled. */
    @Test
    fun `F22 10 an unparsable schedule shows the danger banner and disables Save`() {
        var saved = 0
        var edited = 0
        compose.setContent {
            KargaAutomationReview(
                choice = ScheduleChoice(kind = ScheduleKind.ONCE, onceDate = "2026-12-01", onceTime = "09:00"),
                name = "Once", prompt = "p", verdict = com.karga.android.ui.chat.ScheduleVerdict.Unparsable("Invalid cron expression"),
                saving = false, unconfirmed = false, onVerdict = {},
                parse = { com.karga.android.ui.chat.ScheduleVerdict.Unparsable("Invalid cron expression") },
                onBack = {}, onEditSchedule = { edited++ }, onSave = { saved++ },
            )
        }
        compose.onNodeWithText("Hermes couldn’t verify this schedule. Edit it before saving.").assertIsDisplayed()
        compose.onNodeWithText("Edit schedule").assertIsDisplayed().performClick()
        compose.onNodeWithText("Save automation").assertIsNotEnabled()
        assertEquals(0, saved)
        assertEquals(1, edited)
        save("F22.10-schedule-check-failed")
    }

    /** F22.11: a save whose reply was lost — the warning banner, and the only way out is Back (K35: never a second Save). */
    @Test
    fun `F22 11 an unconfirmed save shows the warning and never offers Save again`() {
        var saved = 0
        var left = 0
        compose.setContent {
            KargaAutomationReview(
                choice = ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "friday", hourText = "17", minuteText = "0"),
                name = "Disk check", prompt = "p",
                verdict = com.karga.android.ui.chat.ScheduleVerdict.Parsed("cron", "Every Friday at 17:00", "0 17 * * 5"),
                saving = false, unconfirmed = true, onVerdict = {},
                parse = { com.karga.android.ui.chat.ScheduleVerdict.Parsed("cron", "Every Friday at 17:00", "0 17 * * 5") },
                onBack = { left++ }, onEditSchedule = {}, onSave = { saved++ },
            )
        }
        compose.onNodeWithText("Save not confirmed. Hermes may have saved this automation. Check the list before creating it again.").assertIsDisplayed()
        compose.onNodeWithText("Save automation").assertDoesNotExist()
        compose.onNodeWithText("Back to automations").assertIsDisplayed().performClick()
        assertEquals(0, saved)
        assertEquals(1, left)
        save("F22.11-save-unconfirmed")
    }

    /** The wheel moves the selection to the tapped neighbour, and Set time writes it (no typing). */
    @Test
    fun `tapping a wheel neighbour selects it and Set time writes the choice`() {
        var written: ScheduleChoice? = null
        compose.setContent {
            KargaAutomationSchedule(
                choice = ScheduleChoice(kind = ScheduleKind.WEEKLY, day = "friday", hourText = "17", minuteText = "0"),
                onChoice = { written = it }, onBack = {}, onReview = {}, picker = SchedulePicker.Time, onPicker = {},
            )
        }
        compose.onNodeWithText("18").performClick()      // the hour below 17
        compose.onNodeWithText("Set time").performClick()
        compose.waitForIdle()
        assertEquals("18", written?.hourText)
        assertEquals("00", written?.minuteText)
    }
}

/** Flow 22 detail at 360 × 740 dp: the full-width pause action stays on screen (K36: no Run now beside it). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class AutomationFramesNarrowTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the detail keeps the pause action on screen`() {
        compose.setContent { AutomationFlowScene(AutomationFrame.Detail) }
        compose.onNodeWithText("Pause").assertIsDisplayed()
        compose.onNodeWithText("Run now").assertDoesNotExist()
    }
}
