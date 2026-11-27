package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaBadge
import com.karga.android.ui.karga.kit.KargaDetailRow
import com.karga.android.ui.karga.kit.KargaTopBar
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay

/** Whether an automation runs on its schedule (Active) or is held (Paused). */
enum class KargaAutomationState { Active, Paused }

/** One automation in the list (Figma F22.01 row): its name, its schedule line, and whether it is on. */
/** One automation in the list. [id] is Hermes's `job_id`: pause/resume are keyed by it, never by name. */
data class KargaAutomation(val name: String, val schedule: String, val state: KargaAutomationState, val id: String)

/** A labelled group in the automations list: "Active" or "Paused". */
data class KargaAutomationSection(val label: String, val items: List<KargaAutomation>)

/** Copy for automations (Figma F22.01–F22.04). Quoted strings are verbatim from the frames. */
internal object KargaAutomationCopy {
    const val TITLE = "Automations"
    const val NEW = "New automation"
    /** A pause/resume Hermes refused (found on the device: two jobs named alike, and the toggle did nothing). */
    const val PAUSE_FAILED = "Hermes couldn’t pause this automation."
    const val RESUME_FAILED = "Hermes couldn’t resume this automation."
    const val SCHEDULE = "Schedule"
    const val RUNS = "Runs"
    const val NEXT_RUN = "Next run"
    const val LAST_RUN = "Last run"
    const val DELIVERS_TO = "Delivers to"
    const val DELIVERS_VALUE = "This app"
    const val PROMPT = "Prompt"
    const val PAUSE = "Pause"
    const val RESUME = "Resume"
    const val ACTIVE_BADGE = "Active"
    const val PAUSED_BADGE = "Paused"
    const val NEW_HINT = "Describe what Hermes should do and when. It sets up the schedule and confirms before saving."
    const val CREATED = "Created automation"
    const val SAVED = "Automation saved"
    const val VIEW = "View"
}

/**
 * The automations list (Figma F22.01): the top bar, the sections of schedules with a switch on each, and New automation.
 * A switch changes whether the automation runs; it does not open the automation.
 */
@Composable
fun KargaAutomationsList(
    sections: List<KargaAutomationSection>,
    onBack: () -> Unit,
    onOpen: (KargaAutomation) -> Unit,
    onToggle: (KargaAutomation) -> Unit,
    onNew: () -> Unit,
    modifier: Modifier = Modifier,
    /** F22.12: a transient word over the New automation button, such as "Automation saved". It clears after 4 s. */
    toast: String? = null,
    onToastExpired: () -> Unit = {},
    /** The jobs have not been read yet: placeholder rows hold the list's place. */
    loading: Boolean = false,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaAutomationCopy.TITLE, onBack = onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (loading && sections.isEmpty()) {
                KargaSettingsGroup(label = null) {
                    com.karga.android.ui.karga.kit.KargaSkeletonList(count = 4, rowHeight = 64.dp, trailing = true, modifier = Modifier.padding(horizontal = 12.dp))
                }
            }
            sections.forEach { section ->
                // F22.01: each section is ONE grouped card (the kit's `Settings group`, as on the Settings
                // screen), with its automations as flush rows inside it. A card per row made neighbouring
                // rows touch, because each painted its own rounded background (found on the device).
                KargaSettingsGroup(label = section.label) {
                    section.items.forEach { item ->
                        AutomationRow(item = item, onOpen = { onOpen(item) }, onToggle = { onToggle(item) })
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
            // F22.12: the toast sits on top of the button, same side margins, a small gap. It lives HERE, in the
            // list, because a toast raised while leaving the review screen was never seen (found on the device).
            if (toast != null) {
                KargaToast(message = toast, modifier = Modifier.padding(bottom = 8.dp))
                LaunchedEffect(toast) {
                    delay(4_000)
                    onToastExpired()
                }
            }
            KargaButton(label = KargaAutomationCopy.NEW, kind = KargaButtonKind.Primary, onClick = onNew, leadingIcon = R.drawable.karga_chat_plus)
        }
    }
}

/** The detail of one automation (Figma F22.02): the facts card with its badge, the prompt, a banner for a failed run, and Pause/Resume.
 *
 * Run now and Open run are intentionally absent (K36): Hermes's trigger/runs routes treat `profile` as a hint and can act across
 * profiles, and a list preflight cannot fence the action. Karga must be safe for multi-profile installs, so the controls are
 * removed rather than fake-guarded. Reinstate only when Hermes enforces owner/profile at action time. */
@Composable
fun KargaAutomationDetail(
    name: String,
    facts: List<Pair<String, String>>,
    prompt: String,
    failedRun: String?,
    paused: Boolean,
    onBack: () -> Unit,
    onPauseToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = name, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BasicText(KargaAutomationCopy.SCHEDULE, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(start = 4.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(KargaShapes.lg)
                    .background(KargaTokenColors.bgSurface, KargaShapes.lg)
                    .padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    // DG6 §29: the same facts badge; Active or neutral Paused follows the state
                    KargaBadge(if (paused) KargaAutomationCopy.PAUSED_BADGE else KargaAutomationCopy.ACTIVE_BADGE)
                }
                facts.forEach { (label, value) -> KargaDetailRow(label = label, value = value) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(KargaAutomationCopy.PROMPT, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(start = 4.dp))
                BasicText(
                    prompt,
                    style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(KargaShapes.md)
                        .background(KargaTokenColors.bgSurface, KargaShapes.md)
                        .padding(14.dp),
                )
            }
            if (failedRun != null) {
                KargaNoticeBanner(text = failedRun, action = null, onAction = {})
            }
        }
        Box(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
            KargaButton(
                label = if (paused) KargaAutomationCopy.RESUME else KargaAutomationCopy.PAUSE,
                kind = KargaButtonKind.Secondary,
                onClick = onPauseToggle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AutomationRow(item: KargaAutomation, onOpen: () -> Unit, onToggle: () -> Unit) {
    Row(
        // No background here: the row sits inside a `KargaSettingsGroup`, which owns the card.
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(painterResource(R.drawable.karga_nav_automations), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(item.name, style = KargaTokenType.callout.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(item.schedule, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.clickable(role = Role.Switch, onClick = onToggle).semantics { contentDescription = "Schedule for ${item.name}" }) {
            KargaSwitch(on = item.state == KargaAutomationState.Active)
        }
    }
}

/** The `cron.manage` action that puts a job INTO [targetPaused]: true pauses it, false resumes it. The argument is
 *  the state the caller wants, the same meaning `setAutomationPaused` gives it. It used to mean the job's CURRENT
 *  state while its only caller passed the target, so every toggle sent the opposite action and the switch never moved. */
internal fun cronActionFor(targetPaused: Boolean): String = if (targetPaused) "pause" else "resume"
