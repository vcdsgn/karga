package com.karga.android.ui.karga.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.quietNotice
import com.karga.android.ui.karga.brand.KargaLogoMark
import com.karga.android.ui.karga.kit.KargaIconButton
import com.karga.android.ui.karga.kit.KargaSpinner
import com.karga.android.ui.karga.kit.kargaPopIn
import com.karga.android.ui.karga.kit.kargaPress
import com.karga.android.ui.karga.kit.kargaRiseIn
import com.karga.android.ui.karga.kit.rememberKargaMetrics

/** Copy from Figma F05.03 / F06.06. */
internal object KargaChatCopy {
    const val EMPTY_HEADLINE = "What should Hermes do?"
    const val ASK = "Ask anything"
    /** karga-dev #24 (Flow 44, W1): under a message typed while a reply runs. It waits on the phone and goes as the next turn. */
    const val QUEUED_LINE = "Queued · sends after this reply"
    /** karga-dev #24 (Flow 44, W1): the Edit button under a waiting message moves it back to the composer. */
    const val EDIT_QUEUED = "Edit"
    /** TalkBack's name for that button. */
    const val EDIT_QUEUED_MESSAGE = "Edit queued message"
    /**
     * BL-11 (F44, W8): under the message that waits for the connection, and under every waiting message behind it, in
     * place of [QUEUED_LINE].
     */
    const val NOT_SENT_LINE = "Not sent yet · goes when you're connected"
    /** karga-dev #24 (Flow 44, W2): the busy composer's hint. Only a queued message can be typed during a reply. */
    const val QUEUE_A_MESSAGE = "Queue a message"
    /** karga-dev #21: above the composer, when a file is still going up as Send is pressed. */
    const val STILL_UPLOADING = "A file is still uploading. It goes with this message: send again in a moment."
    /** karga-dev #21: a picture could not be attached as its message was about to go; the message is back in the composer. */
    const val ATTACH_FAILED_NOTE = "A picture could not be attached. The message is back in the composer."
    /** karga-dev #21: after the chip's cross, when all went well. */
    const val ATTACH_REMOVED = "Removed here and on the server."
    /** karga-dev #24: on a picture that waited while the app was not showing the chat; its bytes are gone. */
    const val ATTACH_AGAIN = "This picture was not sent. Attach it again, or remove it."
    /** karga-dev #21: after the chip's cross, when the server could not be told. */
    const val ATTACH_STILL_ON_SERVER = "Removed here. The server still holds that picture, so it goes with the next message."
    /** BL-07: above the composer, when a message went into a new chat because the one it was typed in is no longer on the server. */
    const val CHAT_GONE_NEW_CHAT = "That chat is no longer on the server. This is a new one."
    /**
     * BL-21: on the tile of a picture a stored chat's rows gave, which this phone cannot send again. It was sent, so it is
     * not "not sent": it can be attached again, or removed.
     */
    const val ATTACH_AGAIN_OR_REMOVE = "Attach it again, or remove it."
    /** BL-21: above the composer after a Retry gave the message back for a picture of a stored chat's turn, which this phone cannot send again. */
    const val PICTURE_NOT_ON_PHONE_NOTE = "The picture is no longer on this phone. The message is back in the composer."
    /** BL-21 (F10.06): the branch made its chat, but another was opened meanwhile: it is not opened over that one. */
    const val BRANCHED_ELSEWHERE = "New chat started from that reply"
    /** BL-10: the banner above the composer when a stored chat could not be opened; its action is [RETRY]. */
    const val CHAT_NOT_OPENED = "Couldn’t open this chat."
    const val MENU = "Menu"
    const val CHAT_OPTIONS = "Chat options"
    const val COPY = "Copy"
    const val RETRY = "Retry"
    const val BRANCH = "Branch"
    const val MORE = "More"
    const val SEND = "Send"
    const val DICTATE = "Dictate"
    const val ATTACH = "Attach"
    /** Dictation chip label after cleanup (F07.05, F08.01). */
    const val REFINED = "Refined"
    /** Dictation chip label once the user has chosen the raw transcript (F08.03). */
    const val ORIGINAL = "Original transcript"
    /** Warning chip after cleanup failed; the whole chip retries (F09.01). */
    const val NOT_REFINED_RETRY = "Not refined · Retry"
    /** Neutral chip while a retry runs (F09.05). */
    const val REFINING = "Refining…"
    /** Provenance under a dictated user turn (F07.06, F08.04). */
    const val DICTATED_REFINED = "Dictated · refined"
    const val DICTATED_ORIGINAL = "Dictated · original"
}

/** The three dictation chip looks (Figma `Dictation chip`): refined accent, original neutral, warning. */
enum class KargaChipTone { Refined, Original, Warning, Refining }

/** Top bar of the chat (Figma `Top bar`, 31:723): menu · model and connection · the chat's own actions. */
@Composable
internal fun KargaChatTopBar(
    model: String,
    subtitle: String,
    connection: ConnectionNote = ConnectionNote.Online,
    onMenu: () -> Unit,
    // null: the model cannot be changed yet, so the title has no tap target and no chevron
    onModel: (() -> Unit)?,
    /** Opens the actions of the chat on screen; null on a new, empty chat, which has nothing to act on. */
    onOptions: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** The status dot's colour when it is not the connection's (K58: the demo says "Demo" over a neutral dot). */
    statusDot: Color? = null,
    /** F39.01: another bot needs you — an 8 dp warning badge on the menu button. */
    menuBadge: Boolean = false,
) {
    Row(
        modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            KargaIconButton(icon = R.drawable.karga_chat_menu, label = KargaChatCopy.MENU, onClick = onMenu)
            if (menuBadge) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 14.dp, end = 10.dp)
                        .size(8.dp)
                        .background(KargaTokenColors.iconWarning, androidx.compose.foundation.shape.CircleShape),
                )
            }
        }
        Column(
            Modifier.weight(1f).then(if (onModel != null) Modifier.clickable(role = Role.Button, onClick = onModel) else Modifier),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // an empty name is one not read yet: a placeholder the size of a model name, not a guess
                if (model.isEmpty()) {
                    com.karga.android.ui.karga.kit.KargaSkeletonLine(width = 110.dp, height = 14.dp)
                } else {
                    BasicText(model, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary))
                }
                if (onModel != null && model.isNotEmpty()) {
                    Spacer(Modifier.width(4.dp))
                    Image(painterResource(R.drawable.karga_chat_chevron), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(8.dp).background(
                        statusDot ?: topBarStatusDot(connection) ?: KargaTokenColors.statusOk,
                        CircleShape,
                    ),
                )
                Spacer(Modifier.width(6.dp))
                BasicText(subtitle, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            }
        }
        // the title stays centred: the slot keeps its place while it is empty
        Box(Modifier.size(48.dp)) {
            androidx.compose.animation.AnimatedVisibility(
                visible = onOptions != null,
                enter = androidx.compose.animation.fadeIn(com.karga.android.ui.karga.kit.KargaMotion.fade()),
                exit = androidx.compose.animation.fadeOut(com.karga.android.ui.karga.kit.KargaMotion.fade()),
            ) {
                KargaIconButton(icon = R.drawable.karga_chat_more, label = KargaChatCopy.CHAT_OPTIONS, onClick = onOptions ?: {})
            }
        }
    }
}

/**
 * A line under a turn that Hermes wrote, not V: a background review summary, or a machine notice the transcript keeps
 * (a finished process, a system note). One quiet line; one too long for the row ends in an ellipsis. Where there is
 * more to read (the rest of the notice, or the whole text when only the line was too long), a chevron opens it beside
 * a 2 dp rule, like the reasoning row (Figma `Reasoning row`, 26:271). It carries no prompt actions.
 * Shown as the server sends it. Decision to confirm: the look (no frame yet).
 */
@Composable
fun KargaReviewNotice(text: String, modifier: Modifier = Modifier) {
    val notice = remember(text) { quietNotice(text) }
    var open by rememberSaveable(text) { mutableStateOf(false) }
    // A notice that is one line but longer than the row keeps its whole text for the tap.
    var clipped by remember(text) { mutableStateOf(false) }
    val detail = notice.detail ?: notice.headline.takeIf { clipped }
    Column(modifier.animateContentSize(com.karga.android.ui.karga.kit.KargaMotion.resize()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier
                .clip(KargaShapes.md)
                .let { if (detail == null) it else it.clickable(role = Role.Button) { open = !open } }
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicText(
                notice.headline,
                modifier = Modifier.weight(1f),
                style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { clipped = it.hasVisualOverflow },
            )
            if (detail != null) {
                Image(
                    painterResource(if (open) R.drawable.karga_chat_chevup else R.drawable.karga_chat_chevdown),
                    null,
                    Modifier.size(14.dp),
                    colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary),
                )
            }
        }
        if (open && detail != null) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Box(Modifier.width(2.dp).fillMaxHeight().background(KargaTokenColors.borderDefault))
                BasicText(
                    detail,
                    modifier = Modifier.weight(1f).padding(start = 12.dp),
                    style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                )
            }
        }
    }
}

/**
 * The time of day's greeting for the empty chat (Figma F05.03 "Good evening"). A few variants per part of the day;
 * [day] picks one so it stays the same all day instead of changing on every open.
 */
internal fun kargaGreeting(hour: Int, day: Int): String {
    val options = when (hour) {
        // short enough for one line on a 360 dp phone, like the frame's "Good evening"
        in 5..11 -> listOf("Good morning", "Morning. What's first?", "Fresh start?")
        in 12..16 -> listOf("Good afternoon", "Afternoon. What's next?", "Back at it?")
        in 17..21 -> listOf("Good evening", "Evening. What's left?", "Winding down?")
        else -> listOf("Working late?", "Still up?", "Late one tonight?")
    }
    return options[Math.floorMod(day, options.size)]
}

/** Test handle for the greeting, whose words depend on the clock. */
internal const val KARGA_GREETING_TAG = "karga-greeting"

/** The greeting for now, refreshed each minute so a chat left open crosses into the evening on its own. */
@Composable
internal fun rememberKargaGreeting(): String {
    var now by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(java.util.Calendar.getInstance()) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(60_000)
            now = java.util.Calendar.getInstance()
        }
    }
    return kargaGreeting(now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.DAY_OF_YEAR))
}

/** The empty chat (Figma F05.03, 221:28919): the mark and one greeting for the time of day, centred. */
@Composable
fun KargaChatEmpty(modifier: Modifier = Modifier, greeting: String = rememberKargaGreeting()) {
    val metrics = rememberKargaMetrics()
    Column(
        modifier.fillMaxWidth().padding(horizontal = metrics.gutter(16.dp)),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KargaLogoMark(Modifier.size(56.dp).kargaPopIn(0.94f))
        BasicText(
            greeting,
            style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center),
            modifier = Modifier.kargaRiseIn(8f).testTag(KARGA_GREETING_TAG),
        )
    }
}

/**
 * The composer (Figma `Composer`, 31:639, frames F05.03/04, F06.01–F06.06). Four variants:
 * - idle, empty, dictation on (F06.01): the white mic is the primary action;
 * - idle, typed (F05.04, F06.02): the field grows and the toolbar sits below the text,
 *   with send as the white action (and the plain mic when dictation is on);
 * - busy (F06.03–F06.05): "Queue a message" (Flow 44, W2, over F06.03's "Steer or queue a message": the build only
 *   queues), plain mic, and the white Stop when empty;
 * - idle, empty, dictation off (F05.03): one row, the send arrow.
 */
@Composable
fun KargaComposer(
    value: String,
    onValueChange: (String) -> Unit,
    dictationOn: Boolean,
    onSend: () -> Unit,
    onDictate: () -> Unit,
    onAttach: () -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    onStop: () -> Unit = {},
    /** The busy-mode chip (F14): shown while a turn runs and a mode is chosen. Null hides it. */
    busyMode: KargaBusyMode? = null,
    onBusyMode: () -> Unit = {},
    /** DG6 §26: a draft attachment sits inside the composer shell, above the text. */
    attachment: KargaAttachment? = null,
    onRemoveAttachment: () -> Unit = {},
    /** How many lines the draft wraps to at this width (F33.01: a long draft offers Expand draft). */
    onLineCount: (Int) -> Unit = {},
) {
    val metrics = rememberKargaMetrics()
    val density = LocalDensity.current
    val typed = value.isNotBlank()
    val placeholder = if (busy) KargaChatCopy.QUEUE_A_MESSAGE else KargaChatCopy.ASK
    // F05.04 / F06.02: text on top, toolbar below. F14.01 / F14.05: a busy turn with a mode chip (or typed text)
    // uses the same stacked toolbar, with the chip and send; the stop control stays for an empty busy draft.
    val stacked = (typed && !busy) || (busy && (typed || busyMode != null)) || attachment != null
    // The attachment strip's measured height moves the stacked field below it.
    var stripHeightPx by remember { mutableIntStateOf(0) }
    val stripGap = if (attachment != null) with(density) { stripHeightPx.toDp() } + 4.dp else 0.dp
    // One box holds both layouts. Every child is placed by alignment, and the field is always the first child, so it
    // keeps its place and focus when the layout changes. The old layouts rebuilt the field on the first keystroke and
    // lost focus, so later keys went to the Menu button (todo #38).
    val field: @Composable (Modifier) -> Unit = { fieldModifier ->
        Box(fieldModifier, contentAlignment = Alignment.CenterStart) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                cursorBrush = SolidColor(KargaTokenColors.textPrimary),
                maxLines = 5,
                onTextLayout = { layout -> onLineCount(if (value.isEmpty()) 0 else layout.lineCount) },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = KargaChatCopy.ASK },
                decorationBox = { inner ->
                    if (value.isEmpty()) {
                        BasicText(placeholder, style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                },
            )
        }
    }
    val attach: @Composable (Modifier) -> Unit = { place ->
        Box(
            place.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onAttach).semantics { contentDescription = KargaChatCopy.ATTACH },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_chat_attach), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
        }
    }
    val plainMic: @Composable (Modifier) -> Unit = { place ->
        Box(
            place.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onDictate).semantics { contentDescription = KargaChatCopy.DICTATE },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_chat_mic), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
        }
    }
    val whiteMic: @Composable (Modifier) -> Unit = { place ->
        Box(
            place.size(40.dp).clip(CircleShape).background(KargaTokenColors.bgInverse, CircleShape)
                .clickable(role = Role.Button, onClick = onDictate).semantics { contentDescription = KargaChatCopy.DICTATE },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_chat_mic), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textInverse))
        }
    }
    val whiteSend: @Composable (Modifier) -> Unit = { place ->
        Box(
            place.size(40.dp).clip(CircleShape).background(KargaTokenColors.bgInverse, CircleShape)
                .clickable(enabled = typed, role = Role.Button, onClick = onSend).semantics { contentDescription = KargaChatCopy.SEND },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_chat_send), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textInverse))
        }
    }
    val pressedSend: @Composable (Modifier) -> Unit = { place ->
        Box(
            // an empty draft: the send control is shown but disabled (no text to send)
            place.size(40.dp).clip(CircleShape).background(KargaTokenColors.bgPressed, CircleShape)
                .clickable(enabled = false, role = Role.Button, onClick = {}).semantics { contentDescription = KargaChatCopy.SEND },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_chat_send), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        }
    }
    val whiteStop: @Composable (Modifier) -> Unit = { place ->
        Box(
            place.size(40.dp).clip(CircleShape).background(KargaTokenColors.bgInverse, CircleShape)
                .clickable(role = Role.Button, onClick = onStop).semantics { contentDescription = "Stop" },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_chat_stop), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textInverse))
        }
    }

    Box(modifier.fillMaxWidth().padding(start = metrics.gutter(12.dp), end = metrics.gutter(12.dp), top = 6.dp, bottom = 8.dp)) {
        val shell = Modifier
            .fillMaxWidth()
            // the shell grows and shrinks with the text (one line, stacked, more lines) on a spring, never in a jump
            .animateContentSize(com.karga.android.ui.karga.kit.KargaMotion.resize())
            .shadow(elevation = 4.dp, shape = KargaShapes.xl, ambientColor = KargaTokenColors.shadowComposer, spotColor = KargaTokenColors.shadowComposer)
            .clip(KargaShapes.xl)
            .background(KargaTokenColors.bgGlass, KargaShapes.xl)
            .border(1.dp, KargaTokenColors.borderComposer, KargaShapes.xl)
        Box(
            shell.padding(if (stacked) PaddingValues(start = 6.dp, end = 6.dp, top = 10.dp, bottom = 6.dp) else PaddingValues(6.dp)),
        ) {
            // the field first, always: its position in the tree does not depend on the layout
            field(
                if (stacked) {
                    // the toolbar sits in the 40 dp at the bottom, with its 4 dp gap and the field's own 4 dp padding
                    Modifier.align(Alignment.TopStart).fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp + stripGap, bottom = 48.dp)
                } else {
                    // attach (40) + gap (4) + field inset (2) on the left; the action (and the mic, when busy) on the right
                    Modifier.align(Alignment.CenterStart).fillMaxWidth().padding(start = 46.dp, end = if (busy) 90.dp else 46.dp)
                },
            )
            if (attachment != null) {
                KargaAttachmentStrip(
                    attachment = attachment,
                    onRemove = onRemoveAttachment,
                    modifier = Modifier.align(Alignment.TopStart).onSizeChanged { stripHeightPx = it.height }.padding(horizontal = 4.dp),
                )
            }
            if (stacked) {
                attach(Modifier.align(Alignment.BottomStart))
                if (busy && busyMode != null) {
                    Box(Modifier.align(Alignment.BottomStart).padding(start = 44.dp).height(40.dp), contentAlignment = Alignment.CenterStart) {
                        BusyModeChip(mode = busyMode, onClick = onBusyMode)
                    }
                }
                if (dictationOn) plainMic(Modifier.align(Alignment.BottomEnd).padding(end = 44.dp))
                whiteSend(Modifier.align(Alignment.BottomEnd))
            } else {
                attach(Modifier.align(Alignment.CenterStart))
                when {
                    busy -> {
                        plainMic(Modifier.align(Alignment.CenterEnd).padding(end = 44.dp))
                        whiteStop(Modifier.align(Alignment.CenterEnd))
                    }
                    dictationOn -> whiteMic(Modifier.align(Alignment.CenterEnd))
                    else -> pressedSend(Modifier.align(Alignment.CenterEnd))
                }
            }
        }
    }
}

/**
 * A user turn: right-aligned bubble, at most 300 dp wide (Figma `Message / User`). A dictated turn
 * shows its [provenance] under the bubble, e.g. "Dictated · refined", so cleanup is never invisible.
 * A message that [waits] for its turn (karga-dev #24, #21; Flow 44, W1) is drawn at 45 % of its fill, with one line
 * under it, flush right as the bubble is: the clock and [line] ("Queued · sends after this reply", or BL-11's "Not sent
 * yet" under a message that waits for the connection), then the Edit button, which moves the message back to the
 * composer ([onEdit]; where nothing can be edited, there is no button).
 */
@Composable
fun KargaUserMessage(
    text: String,
    modifier: Modifier = Modifier,
    provenance: String? = null,
    waits: Boolean = false,
    line: String = KargaChatCopy.QUEUED_LINE,
    onEdit: (() -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // the message as typed, its addresses tappable, and selectable like a reply
        androidx.compose.foundation.text.selection.SelectionContainer {
            BasicText(
                linkAnnotated(text),
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .clip(KargaShapes.lg)
                    .background(
                        if (waits) KargaTokenColors.bgBubbleUser.copy(alpha = 0.45f) else KargaTokenColors.bgBubbleUser,
                        KargaShapes.lg,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
            )
        }
        if (waits) {
            // the row ends with the bubble's edge, so the Edit button's right edge lines up with it (F44.01)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Image(painterResource(R.drawable.karga_chat_clock), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconSecondary))
                    BasicText(line, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                }
                onEdit?.let { edit ->
                    // the target is 48 high and reaches 8 dp past the glyph on its left, and nowhere else
                    val press = remember { MutableInteractionSource() }
                    Row(
                        Modifier
                            .height(48.dp)
                            .kargaPress(press)
                            .clip(KargaShapes.pill)
                            .clickable(interactionSource = press, indication = LocalIndication.current, role = Role.Button, onClick = edit)
                            .padding(start = 8.dp)
                            .semantics { contentDescription = KargaChatCopy.EDIT_QUEUED_MESSAGE },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Image(painterResource(R.drawable.karga_chat_pencil), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
                        BasicText(KargaChatCopy.EDIT_QUEUED, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
                    }
                }
            }
        }
        provenance?.let { label ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Image(painterResource(R.drawable.karga_chat_mic_small), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                BasicText(label, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            }
        }
    }
}

/**
 * The dictation chip above the composer while a dictated draft is open (Figma `Dictation chip`, 26:310).
 * Refined (F07.05, F08.01): accent pill, wand and chevron. Original (F08.03): neutral surface, microphone
 * and chevron. Not refined (F09.01): warning pill with the alert icon. Refined opens the review sheet and
 * the warning chip retries; the original chip has no tap action drawn yet, so it is inert unless a
 * handler is passed.
 */
@Composable
fun KargaDictationChip(label: String, tone: KargaChipTone, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val background = when (tone) {
        KargaChipTone.Refined -> KargaTokenColors.bgAccentSoft
        KargaChipTone.Original, KargaChipTone.Refining -> KargaTokenColors.bgSurface
        KargaChipTone.Warning -> KargaTokenColors.bgWarningSoft
    }
    val textColor = when (tone) {
        KargaChipTone.Refined -> KargaTokenColors.textAccent
        KargaChipTone.Original, KargaChipTone.Refining -> KargaTokenColors.textSecondary
        KargaChipTone.Warning -> KargaTokenColors.textWarning
    }
    val iconTint = when (tone) {
        KargaChipTone.Refined -> KargaTokenColors.iconAccent
        KargaChipTone.Original, KargaChipTone.Refining -> KargaTokenColors.iconSecondary
        KargaChipTone.Warning -> KargaTokenColors.iconWarning
    }
    val leading = when (tone) {
        KargaChipTone.Refined, KargaChipTone.Refining -> R.drawable.karga_chat_wand
        KargaChipTone.Original -> R.drawable.karga_chat_mic_small
        KargaChipTone.Warning -> R.drawable.karga_chat_alert
    }
    val pill: @Composable () -> Unit = {
        Row(
            Modifier
                .clip(KargaShapes.pill)
                .background(background, KargaShapes.pill)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Image(painterResource(leading), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(iconTint))
            BasicText(label, style = KargaTokenType.captionStrong.copy(color = textColor))
            // the chevron invites a tap: refined and original reopen the review; warning and refining have none
            if (tone == KargaChipTone.Refined || tone == KargaChipTone.Original) {
                Image(painterResource(R.drawable.karga_chat_chevdown), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(iconTint))
            }
        }
    }
    if (onClick == null) {
        Box(modifier) { pill() }
    } else {
        // the visible pill stays compact; the tappable area is at least 48 dp tall (design requests, section 15)
        Box(
            modifier
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { pill() }
    }
}

/**
 * Reasoning row (Figma `Reasoning row`, 26:271). Collapsed it reads the summary ("Thought for 6s") with a chevron
 * down. Open it reads "Thinking", with the detail beside a 2 dp rule (F10.02). Tapping toggles it.
 */
@Composable
fun KargaReasoningRow(summary: String, detail: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.animateContentSize(com.karga.android.ui.karga.kit.KargaMotion.resize()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.clip(KargaShapes.md).clickable(role = Role.Button, onClick = onToggle).padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Image(painterResource(R.drawable.karga_chat_bulb), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
            BasicText(
                if (expanded) KargaAgentCopy.THINKING else summary,
                style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
            )
            Image(
                painterResource(if (expanded) R.drawable.karga_chat_chevup else R.drawable.karga_chat_chevdown),
                null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary),
            )
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Box(Modifier.width(2.dp).fillMaxHeight().background(KargaTokenColors.borderDefault))
                BasicText(
                    detail,
                    modifier = Modifier.weight(1f).padding(start = 12.dp),
                    style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                )
            }
        }
    }
}

/**
 * Status of one tool call: running shows a spinner, done shows a check (Figma `Tool row`). Waiting is the
 * approval-pending state (F11.01) and shows the warning clock.
 */
enum class KargaToolStatus { Running, Waiting, Done, Stopped }

/** One tool call (Figma `Tool row`): a lead tile, the tool's name, its target in mono, and its status. */
@Composable
fun KargaToolRow(
    icon: Int,
    title: String,
    target: String,
    status: KargaToolStatus,
    modifier: Modifier = Modifier,
    /** The target is a command or a path; a query or a question reads in the text face. */
    mono: Boolean = true,
    /** Set when the call has a detail to show (F10.03); a call without one does not open. */
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(28.dp).clip(KargaShapes.xs).background(KargaTokenColors.bgSurface, KargaShapes.xs), contentAlignment = Alignment.Center) {
            Image(painterResource(icon), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        }
        Column(Modifier.weight(1f)) {
            BasicText(title, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
            // a call with nothing to name is one line, not a line and a gap
            if (target.isNotBlank()) {
                BasicText(target, style = (if (mono) KargaTokenType.code else KargaTokenType.caption).copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        // the spinner crossfades to its check (DESIGN.md Motion: tool row done)
        androidx.compose.animation.Crossfade(status, animationSpec = com.karga.android.ui.karga.kit.KargaMotion.fade(), label = "karga-tool-status") { status ->
        when (status) {
            KargaToolStatus.Running -> KargaSpinner(size = 16.dp)
            KargaToolStatus.Waiting -> Image(painterResource(R.drawable.karga_approval_waiting), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconWarning))
            KargaToolStatus.Stopped -> Image(painterResource(R.drawable.karga_chat_stop), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
            KargaToolStatus.Done -> Image(painterResource(R.drawable.karga_chat_check), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        }
        }
    }
}

/**
 * Thinking dots (Figma `Thinking dots`, 25:206): three 7 dp dots that breathe in turn while the
 * assistant has not produced its first token. Positions and base opacities follow the frame.
 */
@Composable
fun KargaThinkingDots(modifier: Modifier = Modifier) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "karga-thinking")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(durationMillis = com.karga.android.ui.karga.kit.KargaMotion.THINKING_PERIOD_MS, easing = androidx.compose.animation.core.LinearEasing),
            androidx.compose.animation.core.RepeatMode.Restart,
        ),
        label = "karga-thinking-phase",
    )
    Canvas(modifier.size(width = 29.dp, height = 7.dp).semantics { contentDescription = "Thinking" }) {
        val radius = 3.5.dp.toPx()
        val centres = listOf(3.5f, 14.5f, 25.5f)
        centres.forEachIndexed { index, x ->
            // a soft wave: each dot rises 1.5 dp and brightens a third of a cycle after the one before it
            // (DESIGN.md Motion: thinking), on a sine rather than a linear blink
            val b = com.karga.android.ui.karga.kit.breathe(phase, index / 3f)
            drawCircle(
                color = KargaTokenColors.iconPrimary.copy(alpha = 0.3f + 0.7f * b),
                radius = radius * (0.86f + 0.14f * b),
                center = Offset(x.dp.toPx(), 3.5.dp.toPx() + 1.5.dp.toPx() * (1f - b) - 0.75.dp.toPx()),
            )
        }
    }
}

/** Test handle on the line that says the agent is still working. */
const val KARGA_WORKING_TAG = "karga-working"

/**
 * The agent is still on this turn (V, 2026-11-26: the dots vanished after the first token or tool, and a quiet
 * agent looked finished). "Thinking", with a light passing over it, sits at the end of the turn for as long as the
 * reply runs, except while a tool row already shows its own spinner or while the text is streaming.
 */
@Composable
fun KargaWorkingLine(modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(
        modifier.height(24.dp).semantics { contentDescription = KargaAgentCopy.THINKING }.testTag(KARGA_WORKING_TAG),
        contentAlignment = Alignment.CenterStart,
    ) {
        com.karga.android.ui.karga.kit.KargaShimmerText(KargaAgentCopy.THINKING, style = KargaTokenType.body)
    }
}

/** Semantics tag of the line that says what Hermes is waiting on (karga-dev #13), in the working line's place. */
const val KARGA_WAITING_TAG = "karga-waiting"

/**
 * Hermes' own line about a wait, while it waits (karga-dev #13): a rate-limit retry ("⏳ Rate limited — retrying in
 * 30s (attempt 2/5)"), a provider it is reconnecting to, a fallback model it switched to. Sits exactly where
 * [KargaWorkingLine] sits, for as long as the wait lasts: text streaming again, or the turn ending, takes it away.
 * Caption style, up to two lines, so the wait and the attempt count can be read without opening anything.
 * Assumption to confirm in DESIGN.md §6: no Figma frame for it yet.
 */
@Composable
fun KargaWaitingLine(text: String, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(
        modifier.heightIn(min = 24.dp).semantics { contentDescription = text }.testTag(KARGA_WAITING_TAG),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicText(
            text,
            style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * An assistant turn: full-width prose with no bubble, then what it sends, then copy, retry, branch and more (Figma
 * `Message / Assistant`).
 */
@Composable
fun KargaAssistantMessage(
    paragraphs: List<String>,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onBranch: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    /** Actions are hidden while the reply streams (Figma: "Hidden while streaming"). */
    showActions: Boolean = true,
    /** What the reply sends (`MEDIA:` tags): its pictures and files, 14 dp under the prose (Flow 36) and above the action row (A3). */
    mediaBlocks: (@Composable () -> Unit)? = null,
    /** BL-21: whether Branch can be offered under this reply (it has a row the server keeps, on a wire that branches at rows): else the icon is not drawn. */
    branch: Boolean = true,
    /** BL-14: whether there is a message to send again: a turn the bot began by itself has none, and no Retry icon. */
    retry: Boolean = true,
) {
    Column(modifier.fillMaxWidth()) {
        // a reply can be selected and copied in part (V, 2026-11-26: "links are not selectable")
        androidx.compose.foundation.text.selection.SelectionContainer {
            // the paragraphs joined back are the reply as sent: a fenced block that held blank lines is whole again (F34)
            KargaReplyParts(replyTrace("KargaReplyJoin") { paragraphs.joinToString("\n\n") })
        }
        if (mediaBlocks != null) {
            androidx.compose.foundation.layout.Spacer(Modifier.height(14.dp))
            mediaBlocks()
        }
        if (showActions) {
            // the row keeps its 8 dp under whatever stands above it, the prose or the last block
            androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ActionIcon(R.drawable.karga_chat_copy, KargaChatCopy.COPY, onCopy)
                if (retry) ActionIcon(R.drawable.karga_chat_retry, KargaChatCopy.RETRY, onRetry)
                if (branch) ActionIcon(R.drawable.karga_chat_branch, KargaChatCopy.BRANCH, onBranch)
                ActionIcon(R.drawable.karga_chat_more, KargaChatCopy.MORE, onMore)
            }
        }
    }
}

@Composable
private fun ActionIcon(icon: Int, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(32.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(icon), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
    }
}
