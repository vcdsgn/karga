package com.karga.android.ui.karga.chat

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import kotlin.math.roundToInt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader

/**
 * How a message sent during a busy turn is delivered (Figma F14.02). Each mode carries its own chip label, the line
 * shown in the mode sheet, and its icon. The chosen mode is what the composer's send control uses.
 */
enum class KargaBusyMode(val label: String, val detail: String, val icon: Int) {
    Steer("Steer", "Add it after the next tool call, without stopping.", R.drawable.karga_chat_steer),
    Queue("Queue", "Send it when this turn finishes.", R.drawable.karga_chat_queue),
    Interrupt("Interrupt", "Stop this turn and send it now.", R.drawable.karga_chat_stop),
    AskAside("Ask aside", "/btw: a side question that doesn't change the task.", R.drawable.karga_chat_message),
}

/** Copy for the busy-mode sheet and drafts (Figma F14.01–F14.06). Quoted strings are verbatim from the frames. */
internal object KargaBusyCopy {
    const val SHEET_TITLE = "While Hermes is working"
    const val SHEET_SUBTITLE = "What happens to your message"
    const val DEFAULT = "Default"
    fun queueDefault(host: String): String = "Use Queue by default on $host"
    const val STEER_NOW = "Steer now"
    const val REMOVE = "Remove"
    const val QUEUED = "Queued message"
    const val STOPPED = "Stopped"
    const val YOU_STOPPED = "You stopped this reply."
    /** DG6 §21: the shared default names the server. Copy is pending the Figma confirmation states. */
    fun defaultChangeTitle(host: String): String = "Change the default on $host?"
    fun defaultChangeBody(host: String, on: Boolean): String =
        if (on) "Messages you send while Hermes works will wait in the queue, unless you pick another way."
        else "Messages you send while Hermes works go back to the built-in setting, which is Queue, unless you pick another way."
    const val CONFIRM_CHANGE = "Change"
}

/**
 * DG6 §21: the mode a busy send uses. An explicit per-send choice wins, then the configured preference, then Queue.
 * Choosing a mode never sends; this only decides how the next send is delivered.
 */
fun resolveBusyMode(explicit: KargaBusyMode?, configured: KargaBusyMode?): KargaBusyMode =
    explicit ?: configured ?: KargaBusyMode.Queue

/**
 * The busy-mode chip in the composer toolbar (Figma `Busy mode`): an icon and the mode's name, in a 34 dp pill.
 * Tapping it opens the mode sheet.
 */
@Composable
internal fun BusyModeChip(mode: KargaBusyMode, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .height(34.dp)
            .clip(KargaShapes.pill)
            .background(KargaTokenColors.bgSurface, KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(painterResource(mode.icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        BasicText(mode.label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

/**
 * A message held for after the current step (Figma `Queued message`, F14.03): the text, Steer now, and Remove.
 * It sits above the composer until the turn takes it or the user removes it.
 */
@Composable
fun KargaQueuedMessage(text: String, onSteerNow: () -> Unit, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .padding(start = 12.dp, top = 6.dp, end = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(painterResource(R.drawable.karga_chat_queue), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        BasicText(
            text,
            style = KargaTokenType.caption.copy(color = KargaTokenColors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        SmallIcon(R.drawable.karga_chat_steer, KargaBusyCopy.STEER_NOW, onSteerNow)
        SmallIcon(R.drawable.karga_icon_x, KargaBusyCopy.REMOVE, onRemove)
    }
}

@Composable
private fun SmallIcon(icon: Int, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
    }
}

/**
 * The mode sheet (Figma F14.02, `List sheet`): the four ways to send during a busy turn, the chosen one ringed, and the
 * default toggle for Queue. Choosing a mode sends nothing; it only sets how the next send is delivered.
 */
@Composable
fun KargaBusyModeSheet(
    selected: KargaBusyMode,
    queueDefault: Boolean,
    host: String,
    onSelect: (KargaBusyMode) -> Unit,
    /** The host confirms a change to the shared default before it is written (DG6 §21 and §24). */
    onRequestQueueDefault: (Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = KargaBusyCopy.SHEET_TITLE, subtitle = KargaBusyCopy.SHEET_SUBTITLE, onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp)) {
            KargaBusyMode.entries.forEach { mode ->
                ModeRow(mode = mode, selected = mode == selected, onClick = { onSelect(mode) })
            }
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 16.dp, end = 4.dp, bottom = 6.dp)) {
                BasicText(KargaBusyCopy.DEFAULT, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
            }
            Row(
                Modifier.fillMaxWidth().height(56.dp).clickable(role = Role.Switch, onClick = { onRequestQueueDefault(!queueDefault) }).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    KargaBusyCopy.queueDefault(host),
                    style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                    modifier = Modifier.weight(1f),
                )
                KargaSwitch(on = queueDefault)
            }
        }
    }
}

@Composable
private fun ModeRow(mode: KargaBusyMode, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 0.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Image(painterResource(mode.icon), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(mode.label, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            BasicText(mode.detail, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        KargaRing(selected)
    }
}

/** A 48 × 28 toggle: the track fills and the knob slides across when on, with a tick where the phone gives one. */
@Composable
internal fun KargaSwitch(on: Boolean) {
    val at by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, com.karga.android.ui.karga.kit.KargaMotion.arrive(), label = "karga-switch")
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    var was by remember { mutableStateOf(on) }
    LaunchedEffect(on) {
        if (was != on) haptics.performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
        was = on
    }
    val track = androidx.compose.ui.graphics.lerp(KargaTokenColors.bgPressed, KargaTokenColors.iconPrimary, at.coerceIn(0f, 1f))
    val knob = androidx.compose.ui.graphics.lerp(KargaTokenColors.iconSecondary, KargaTokenColors.canvas, at.coerceIn(0f, 1f))
    Box(Modifier.size(width = 48.dp, height = 28.dp).clip(KargaShapes.pill).background(track, KargaShapes.pill).padding(3.dp)) {
        Box(Modifier.offset { IntOffset((20.dp.toPx() * at).roundToInt(), 0) }.size(22.dp).clip(CircleShape).background(knob, CircleShape))
    }
}
