package com.karga.android.ui.karga.chat

import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.getValue
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaThemeMode
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader
import com.karga.android.ui.karga.kit.KargaTopBar
import kotlinx.coroutines.delay

/**
 * What a settings row holds besides its two texts: the padding (16 dp a side), the icon (22 dp) and the two gaps
 * (14 dp each, around the label's column). The label's line and the value share the rest, with nothing between them.
 */
private val SETTINGS_ROW_FIXED_WIDTH = 82.dp

/** A segmented control (Figma `Segmented`): equal segments in a pill; the chosen one is filled. */
@Composable
fun KargaSegmentedControl(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    // the chosen one's pill slides to the next, so the eye follows the choice
    val at by androidx.compose.animation.core.animateFloatAsState(selected.toFloat(), com.karga.android.ui.karga.kit.KargaMotion.arrive(), label = "karga-segment")
    val pill = KargaTokenColors.bgPressed
    val gap = 2.dp
    val chosen = selected
    Row(
        modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(KargaShapes.pill)
            .background(KargaTokenColors.bgSurface, KargaShapes.pill)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .drawBehind {
                val width = (size.width - gap.toPx() * (options.size - 1)) / options.size
                val step = (width + gap.toPx()) * at
                val x = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - width - step else step
                drawRoundRect(pill, topLeft = Offset(x, 0f), size = Size(width, size.height), cornerRadius = CornerRadius(size.height / 2))
            },
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        options.forEachIndexed { index, label ->
            val color by androidx.compose.animation.animateColorAsState(if (index == selected) KargaTokenColors.textPrimary else KargaTokenColors.textSecondary, label = "karga-segment-text")
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clip(KargaShapes.pill)
                    .semantics { this.selected = index == chosen }
                    .clickable(role = Role.Tab, onClick = { onSelect(index) }),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(label, style = KargaTokenType.captionStrong.copy(color = color), maxLines = 1)
            }
        }
    }
}

/** How a settings row ends: a value (Manual), a switch (on or off), or nothing. */
sealed interface KargaSettingEnd {
    data class Value(val text: String) : KargaSettingEnd
    data class Toggle(val on: Boolean) : KargaSettingEnd
    /** Nothing at the end: the row's detail line carries the state (F25.01). */
    data object None : KargaSettingEnd
    /** DG6 §30: a state the server has not reported. Read-only and never shown as off. */
    data object Unknown : KargaSettingEnd
    /** The value is being read from the server: a placeholder the size of a short value. */
    data object Loading : KargaSettingEnd
}

/**
 * One row in a settings group (Figma `Row`): the icon, the label, an optional detail, and how it ends.
 * [onClick] `null` is a row that only reports a value (the version): no button role, no press, nothing to tap.
 *
 * A value gives way before the label does: the label keeps its one line, and a value with no room for itself
 * after it (a bot's model, karga-dev #27) ends in an ellipsis. The value is drawn after the label's line is
 * measured, so a value that fits is drawn whole, as the frames have it.
 */
@Composable
fun KargaSettingsRow(icon: Int?, label: String, end: KargaSettingEnd, onClick: (() -> Unit)? = null, detail: String? = null, modifier: Modifier = Modifier, detailMaxLines: Int = Int.MAX_VALUE, busy: Boolean = false) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val textMeasurer = rememberTextMeasurer()
        val density = LocalDensity.current
        // what is left of the row is the label's line and the value's; the most a value may take is all of it but the
        // line, so a long value is cut and the label never is (karga-dev #27)
        val valueMaxWidth = remember(label, maxWidth) {
            val texts = (maxWidth - SETTINGS_ROW_FIXED_WIDTH).coerceAtLeast(0.dp)
            val labelLine = with(density) { textMeasurer.measure(AnnotatedString(label), style = KargaTokenType.body, maxLines = 1).size.width.toDp() }
            (texts - labelLine.coerceAtMost(texts)).coerceAtLeast(0.dp)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (icon != null) Image(painterResource(icon), null, Modifier.size(22.dp).kargaTurning(busy), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    label,
                    style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                    // its line is measured for it above; on a row too narrow for both, a cut shows as an ellipsis, never
                    // as a word gone
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail != null) BasicText(
                    detail,
                    style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                    maxLines = detailMaxLines,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            when (end) {
                is KargaSettingEnd.Value -> BasicText(
                    end.text,
                    modifier = Modifier.widthIn(max = valueMaxWidth),
                    style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                is KargaSettingEnd.Toggle -> KargaSwitch(on = end.on)
                KargaSettingEnd.None -> Unit
                KargaSettingEnd.Unknown -> BasicText(KargaSettingsCopy.NOT_REPORTED, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                KargaSettingEnd.Loading -> com.karga.android.ui.karga.kit.KargaSkeletonLine(width = 64.dp, height = 12.dp)
            }
        }
    }
}

/** Turns the glyph while [turning], and lets it finish its round when the work is done. */
@Composable
private fun Modifier.kargaTurning(turning: Boolean): Modifier {
    val angle = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(turning) {
        val round = androidx.compose.animation.core.tween<Float>(900, easing = androidx.compose.animation.core.LinearEasing)
        while (turning) {
            angle.snapTo(angle.value % 360f)
            angle.animateTo(360f, round)
        }
        if (angle.value % 360f != 0f) angle.animateTo(360f)
        angle.snapTo(0f)
    }
    return if (turning || angle.isRunning) graphicsLayer { rotationZ = angle.value } else this
}

/** A labelled group of rows (Figma `Section header` + `Settings group`). */
@Composable
fun KargaSettingsGroup(label: String?, action: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        if (label != null) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = if (action == null) 16.dp else 8.dp, end = if (action == null) 4.dp else 0.dp, bottom = if (action == null) 6.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(label, Modifier.weight(1f), style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
                action?.invoke()
            }
        }
        Column(Modifier.fillMaxWidth().clip(KargaShapes.md).background(KargaTokenColors.bgSurface, KargaShapes.md)) {
            content()
        }
    }
}

/** The server card at the top of settings (Figma `Server card`): the name, its status and version, and the server glyph. */
@Composable
fun KargaServerCard(name: String, status: String, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .padding(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(36.dp).clip(KargaShapes.sm).background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sm), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.karga_icon_server), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(name, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            BasicText(status, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Copy for settings and capabilities (Figma F23.01–F24.04). Quoted strings are verbatim from the frames. */
internal object KargaSettingsCopy {
    const val SETTINGS = "Settings"
    const val CANCEL = "Cancel"
    /** DG6 §30: names the server, the old and new mode, and the effect on future approvals. Copy pending Figma. */
    fun approvalChangeTitle(server: String): String = "Change approval mode on $server?"
    fun approvalChangeBody(server: String, from: String, to: String): String =
        "It goes from $from to $to for every command from now on. What has already run stays as it is."
    const val CHAT = "Chat"
    const val APPROVALS = "Approvals"
    const val WHILE_WORKING = "While Hermes is working"
    const val SHOW_REASONING = "Show reasoning"
    const val DICTATION = "Dictation"
    const val CLEAN_UP = "Clean up dictation"
    fun cleanUpDetail(server: String): String = "Fix punctuation and filler words on $server"
    const val LANGUAGE = "Language"
    const val APP = "App"
    const val SERVER = "Server"
    const val THEME = "Theme"
    const val NOTIFICATIONS = "Notifications"
    /** DG6 §30: a state the server has not reported. Read-only and never shown as off. */
    const val NOT_REPORTED = "Unknown"
    const val ABOUT = "About Karga"
    const val VERSION = "1.0.0"
    const val APPROVAL_MODE = "Approval mode"
    /** Names the connected server. The frames' "studio" was a fixture; the app passes the server it is on. */
    fun approvalModeDetail(host: String): String = if (host.isBlank()) "When a command looks dangerous" else "When a command looks dangerous on $host"
    fun serverStatus(version: String): String = "karga · Online · Hermes $version"
}

/**
 * The settings screen (Figma F24.02): the server card, then the groups for chat, dictation, language, the app and
 * the version. A group's rows are passed in, so the screen stays a layout.
 */
@Composable
fun KargaSettingsScreen(
    /** Kept for callers; the server card moved to Servers (V, 2026-11-25: it duplicated the Servers row). */
    @Suppress("UNUSED_PARAMETER") server: String = "",
    @Suppress("UNUSED_PARAMETER") status: String = "",
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** A transient word over the content (the chat's toast, here too): a setting that was changed, or one the server refused. Clears after 4 s. */
    toast: String? = null,
    /** Says the toast is gone, so the caller drops it. */
    onToastExpired: () -> Unit,
    body: @Composable () -> Unit,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaSettingsCopy.SETTINGS, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            body()
        }
        // the screen sits over the chat, so the chat's own toast would never be seen from here
        if (toast != null) {
            KargaToast(message = toast, modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp))
            LaunchedEffect(toast) {
                delay(4_000)
                onToastExpired()
            }
        }
    }
}

/** A short memory item (Figma `Memory item`): the fact, where it came from, and Discard or Keep for a pending one. */
@Composable
fun KargaMemoryItem(text: String, source: String, pending: Boolean, onDiscard: () -> Unit, onKeep: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BasicText(text, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
        BasicText(source, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        if (pending) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                BasicText("Discard", style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.clickable(role = Role.Button, onClick = onDiscard).padding(horizontal = 10.dp, vertical = 6.dp))
                BasicText("Keep", style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary), modifier = Modifier.clickable(role = Role.Button, onClick = onKeep).padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }
    }
}

/**
 * The approval-mode sheet (Figma F24.03): Manual, Smart, Off, each with its rule, the chosen one ringed. DG6 §30: a
 * change is requested, not written; the host confirms it by naming the server and the old and new mode.
 */
@Composable
fun KargaApprovalModeSheet(selected: Int, onRequestSelect: (Int) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier, host: String = "") {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = KargaSettingsCopy.APPROVAL_MODE, subtitle = KargaSettingsCopy.approvalModeDetail(host), onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            listOf(
                "Manual" to "Asks before anything risky",
                "Smart" to "Judges each command, and asks when in doubt",
                "Off" to "Never asks, just runs",
            ).forEachIndexed { index, (name, rule) ->
                ChoiceRow(title = name, detail = rule, selected = index == selected, onClick = { if (index != selected) onRequestSelect(index) })
            }
        }
    }
}

/** Hermes's approval modes, in the sheet's order (F24.03), as the gateway spells them. */
val KARGA_APPROVAL_MODES: List<String> = listOf("manual", "smart", "off")

/** The words around a change of the approval mode (K42). Decision to confirm: the confirmation step before the write. */
internal object KargaApprovalModeCopy {
    const val CONFIRM_TITLE = "Change the approval mode?"
    /** DG6 §30: the host confirms it by naming the server and the old and new mode. */
    fun confirmBody(host: String, old: String?, new: String): String =
        "On $host, from ${old ?: "an unknown mode"} to $new. " + if (new == "Off") "Hermes will run commands without asking, in every chat on that server." else "It counts for every chat on that server."
    const val CHANGE = "Change"
    fun changed(host: String, old: String?, new: String): String = "$host: approval mode ${old ?: "unknown"} → $new"
    const val REFUSED = "Hermes didn’t accept that mode. Try again."
    const val NO_REPLY = "No word back from Hermes. Check the mode before changing it again."
}

/** The theme sheet (Figma F24.04): System, Light and Dark, the chosen one ringed. */
@Composable
fun KargaThemeSheet(selected: Int, onSelect: (Int) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = KargaSettingsCopy.THEME, subtitle = null, onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            KargaThemeMode.entries.forEachIndexed { index, mode ->
                ChoiceRow(title = mode.label, detail = null, selected = index == selected, onClick = { onSelect(index) })
            }
        }
    }
}

@Composable
internal fun ChoiceRow(title: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (detail == null) 56.dp else 70.dp)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(title, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            if (detail != null) BasicText(detail, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        KargaRing(selected)
    }
}

/** A card of facts under a badge (Figma `Summary card`, F22.02 and F27.02): the badge, then key and value rows. */
@Composable
fun KargaFactsCard(badge: String?, rows: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurface, KargaShapes.lg)
            .padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (badge != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            com.karga.android.ui.karga.kit.KargaBadge(badge)
        }
        rows.forEach { (label, value) -> com.karga.android.ui.karga.kit.KargaDetailRow(label = label, value = value) }
    }
}

/**
 * A confirmation for a supported persistent change (DG6 §24 and §30). It names the server or profile and what changes;
 * only Confirm writes. Cancel, the scrim, or no acknowledgement keeps the previous state.
 */
@Composable
fun KargaChangeOverlay(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        KargaScrim(onDismiss = onCancel)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            KargaDialog(
                title = title,
                body = body,
                confirmLabel = confirmLabel,
                onConfirm = onConfirm,
                cancelLabel = KargaSettingsCopy.CANCEL,
                onCancel = onCancel,
            )
        }
    }
}
