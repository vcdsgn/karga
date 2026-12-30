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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import com.karga.android.ui.karga.kit.KargaMotion
import com.karga.android.ui.karga.kit.kargaPress

/** Whether an automation runs on its schedule (On) or is held (Paused). */
enum class KargaAutomationState { Active, Paused }

/**
 * One automation in the list (Figma F22.01 row): its name, its line (when it runs, and where it reports when that is
 * not this app), and whether it is on. [id] is Hermes' `job_id`: every action is keyed by it, never by the name.
 */
data class KargaAutomation(val name: String, val schedule: String, val state: KargaAutomationState, val id: String, val failed: Boolean = false)

/** A labelled group in the automations list: "On" or "Paused". */
data class KargaAutomationSection(val label: String, val items: List<KargaAutomation>)

/** Copy for automations (Flow 22). */
internal object KargaAutomationCopy {
    const val TITLE = "Automations"
    const val NEW = "New automation"
    /** A pause or resume Hermes refused: never silent, or the switch would just not move. */
    const val PAUSE_FAILED = "Couldn’t pause it. Hermes said no."
    const val RESUME_FAILED = "Couldn’t switch it on. Hermes said no."
    const val RUNS = "Runs"
    const val NEXT_RUN = "Next"
    const val LAST_RUN = "Last"
    const val NEVER_RAN = "Hasn’t run yet"
    const val NOT_PLANNED = "Not while it’s paused"
    const val DELIVERS_TO = "Reports to"
    const val PROMPT = "What it does"
    const val PAUSE = "Pause"
    const val RESUME = "Switch on"
    const val DELETE = "Delete"
    const val REPORT_TO = "Report to"
    const val ACTIVE_BADGE = "On"
    const val PAUSED_BADGE = "Paused"
    const val CREATED = "Created automation"
    const val SAVED = "Saved. It’ll take it from here."
    const val DELIVERY_SAVED = "Done. It reports there from now on."
    const val DELIVERY_REFUSED = "Hermes didn’t take that. Is the channel set up on the server?"
    const val DELIVERY_LOST = "No answer from the server. Check where it reports before trying again."
    const val DELIVERY_UNREAD = "Couldn’t reach your server. Try again in a moment."
    const val DELIVERY_OLD = "Your server can’t change this yet. Run karga update there first."
    const val DELETED = "Deleted"
    const val DELETE_REFUSED = "Couldn’t delete it. Hermes said no."
    const val DELETE_LOST = "No answer from the server. Check the list before trying again."
    const val EMPTY_TITLE = "Nothing on the clock"
    const val EMPTY_BODY = "A morning brief, a backup check, a nudge on Friday. Set it once and Hermes does it on time."
    const val READ_FAILED = "Couldn’t load your automations"
    fun runFailed(why: String?): String = if (why.isNullOrBlank()) "The last run failed." else "The last run failed: ${why.trim()}"
    fun notDelivered(why: String?): String = if (why.isNullOrBlank()) "It ran, but the report didn’t arrive." else "It ran, but the report didn’t arrive: ${why.trim()}"
}

/** Choosing several automations: which, and what to do with them. */
class KargaAutomationSelecting(
    val chosen: Set<String>?,
    val onStart: (String?) -> Unit,
    val onToggle: (String) -> Unit,
    val onToggleAll: (List<String>) -> Unit,
    val onDone: () -> Unit,
    /** Every one chosen is paused, so the action switches them on. */
    val resume: Boolean = false,
    val onPause: () -> Unit = {},
    val onReportTo: () -> Unit = {},
    val onDelete: () -> Unit = {},
)

/**
 * The automations list (Figma F22.01): the sections of schedules with a switch on each, and New automation. A switch
 * changes whether the automation runs; it does not open the automation. A long press, or Select, chooses several.
 */
@Composable
fun KargaAutomationsList(
    sections: List<KargaAutomationSection>,
    onBack: () -> Unit,
    onOpen: (KargaAutomation) -> Unit,
    onToggle: (KargaAutomation) -> Unit,
    onNew: () -> Unit,
    modifier: Modifier = Modifier,
    /** F22.12: a transient word over the New automation button. It clears after 4 s. */
    toast: String? = null,
    onToastExpired: () -> Unit = {},
    /** The jobs have not been read yet: placeholder rows hold the list's place. */
    loading: Boolean = false,
    selecting: KargaAutomationSelecting? = null,
    /** The jobs could not be read, and none are kept from before: said in place of the empty list's words. */
    failed: Boolean = false,
    onRetry: () -> Unit = {},
) {
    val chosen = selecting?.chosen
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        if (chosen != null) {
            KargaSelectionHeader(KargaAutomationBulkCopy.count(chosen.size), onDone = selecting.onDone, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        } else {
            KargaTopBar(title = KargaAutomationCopy.TITLE, onBack = onBack)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (loading && sections.isEmpty()) {
                KargaSettingsGroup(label = null) {
                    com.karga.android.ui.karga.kit.KargaSkeletonList(count = 4, rowHeight = 64.dp, trailing = true, modifier = Modifier.padding(horizontal = 12.dp))
                }
            } else if (sections.isEmpty()) {
                AutomationsEmpty(failed, onRetry)
            }
            sections.forEachIndexed { index, section ->
                val ids = section.items.map { it.id }
                // F22.01: each section is ONE grouped card, with its automations as flush rows inside it
                KargaSettingsGroup(
                    label = section.label,
                    action = when {
                        selecting == null -> null
                        chosen != null -> ({ KargaTextAction(if (chosen.containsAll(ids)) KargaSelectCopy.CLEAR else KargaSelectCopy.SELECT_ALL, { selecting.onToggleAll(ids) }) })
                        index == 0 -> ({ KargaTextAction(KargaSelectCopy.SELECT, { selecting.onStart(null) }) })
                        else -> null
                    },
                ) {
                    section.items.forEach { item ->
                        AutomationRow(
                            item = item,
                            checked = chosen?.contains(item.id),
                            onOpen = { if (chosen != null) selecting.onToggle(item.id) else onOpen(item) },
                            onLongPress = selecting?.let { { if (chosen != null) it.onToggle(item.id) else it.onStart(item.id) } },
                            onToggle = { onToggle(item) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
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
            if (chosen != null) {
                KargaSelectionActions(
                    chosen.isNotEmpty(),
                    listOf(
                        KargaSelectionAction(if (selecting.resume) R.drawable.karga_icon_play else R.drawable.karga_icon_pause, if (selecting.resume) KargaAutomationCopy.RESUME else KargaAutomationCopy.PAUSE, onClick = selecting.onPause),
                        KargaSelectionAction(R.drawable.karga_icon_forward, KargaAutomationCopy.REPORT_TO, onClick = selecting.onReportTo),
                        KargaSelectionAction(R.drawable.karga_chat_delete, KargaAutomationCopy.DELETE, danger = true, onClick = selecting.onDelete),
                    ),
                )
            } else {
                KargaButton(label = KargaAutomationCopy.NEW, kind = KargaButtonKind.Primary, onClick = onNew, leadingIcon = R.drawable.karga_chat_plus)
            }
        }
    }
}

/** No automations yet, or none that could be read. */
@Composable
private fun AutomationsEmpty(failed: Boolean, onRetry: () -> Unit) {
    if (failed) KargaBlank(KargaAutomationCopy.READ_FAILED, onRetry = onRetry)
    else KargaBlank(KargaAutomationCopy.EMPTY_TITLE, KargaAutomationCopy.EMPTY_BODY)
}

/** A page with nothing on it says why: a line, what would fill it, and Retry when it could not be read. */
@Composable
internal fun KargaBlank(title: String, body: String? = null, onRetry: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(title, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
        if (body != null) BasicText(body, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
        if (onRetry != null) KargaTextAction(KargaChatsCopy.RETRY, onRetry)
    }
}

/**
 * The detail of one automation (Figma F22.02): what became of its last run when that went wrong, its facts, where it
 * reports to (a row that opens the choice), what it does, and Pause and Delete.
 *
 * Run now and Open run are intentionally absent (K36): Hermes's trigger/runs routes treat `profile` as a hint and can act across
 * profiles, and a list preflight cannot fence the action. Karga must be safe for multi-profile installs, so the controls are
 * removed rather than fake-guarded. Reinstate only when Hermes enforces owner/profile at action time.
 */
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
    /** Where it reports to, and the choice of another place. */
    reportsTo: String = KargaDeliveryCopy.HERE,
    onReportsTo: () -> Unit = {},
    onDelete: () -> Unit = {},
    toast: String? = null,
    onToastExpired: () -> Unit = {},
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = name, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).animateContentSize(KargaMotion.fade()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (failedRun != null) KargaNoticeBanner(text = failedRun, action = null, onAction = {})
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(KargaShapes.lg)
                    .background(KargaTokenColors.bgSurface, KargaShapes.lg)
                    .padding(vertical = 8.dp),
            ) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    // DG6 §29: the same facts badge; On or neutral Paused follows the state
                    AnimatedContent(paused, transitionSpec = { fadeIn(KargaMotion.fade()) togetherWith fadeOut(KargaMotion.fade()) }, label = "automation-state") { held ->
                        KargaBadge(if (held) KargaAutomationCopy.PAUSED_BADGE else KargaAutomationCopy.ACTIVE_BADGE, success = !held)
                    }
                }
                facts.forEach { (label, value) -> Box(Modifier.padding(horizontal = 16.dp)) { KargaDetailRow(label = label, value = value) } }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = onReportsTo)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicText(KargaAutomationCopy.DELIVERS_TO, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
                    BasicText(
                        reportsTo,
                        Modifier.weight(1f),
                        style = KargaTokenType.callout.copy(color = KargaTokenColors.textPrimary, textAlign = androidx.compose.ui.text.style.TextAlign.End),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Image(painterResource(R.drawable.karga_automation_chevron), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconSecondary))
                }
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
        }
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
            if (toast != null) {
                KargaToast(message = toast, modifier = Modifier.padding(bottom = 8.dp))
                LaunchedEffect(toast) {
                    delay(4_000)
                    onToastExpired()
                }
            }
            KargaSelectionActions(
                enabled = true,
                actions = listOf(
                    KargaSelectionAction(if (paused) R.drawable.karga_icon_play else R.drawable.karga_icon_pause, if (paused) KargaAutomationCopy.RESUME else KargaAutomationCopy.PAUSE, onClick = onPauseToggle),
                    KargaSelectionAction(R.drawable.karga_chat_delete, KargaAutomationCopy.DELETE, danger = true, onClick = onDelete),
                ),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AutomationRow(item: KargaAutomation, checked: Boolean?, onOpen: () -> Unit, onLongPress: (() -> Unit)?, onToggle: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    Row(
        // No background here: the row sits inside a `KargaSettingsGroup`, which owns the card.
        Modifier
            .fillMaxWidth()
            .combinedClickable(role = if (checked != null) Role.Checkbox else Role.Button, onClick = onOpen, onLongClick = onLongPress)
            .then(if (checked != null) Modifier.semantics { toggleableState = if (checked) ToggleableState.On else ToggleableState.Off } else Modifier)
            .heightIn(min = 64.dp)
            .padding(start = 16.dp, top = 10.dp, end = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KargaRowCheck(checked)
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(item.name, style = KargaTokenType.body.copy(color = if (item.state == KargaAutomationState.Active) KargaTokenColors.textPrimary else KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(item.schedule, style = KargaTokenType.caption.copy(color = if (item.failed) KargaTokenColors.textDanger else KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (checked == null) {
            Box(
                Modifier
                    .kargaPress(press)
                    .clickable(interactionSource = press, indication = null, role = Role.Switch, onClick = onToggle)
                    .semantics { contentDescription = "Schedule for ${item.name}" },
            ) { KargaSwitch(on = item.state == KargaAutomationState.Active) }
        }
    }
}

/** The `cron.manage` action that puts a job INTO [targetPaused]: true pauses it, false resumes it. The argument is
 *  the state the caller wants, the same meaning `setAutomationPaused` gives it. It used to mean the job's CURRENT
 *  state while its only caller passed the target, so every toggle sent the opposite action and the switch never moved. */
internal fun cronActionFor(targetPaused: Boolean): String = if (targetPaused) "pause" else "resume"
