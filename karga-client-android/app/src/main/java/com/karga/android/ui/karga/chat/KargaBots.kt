package com.karga.android.ui.karga.chat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.karga.android.R
import com.karga.android.net.BotMark
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.brand.KargaLogoMark
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader
import com.karga.android.ui.karga.kit.KargaTopBar

/** One bot as the screens show it (Flows 37–43). */
data class KargaBotRow(
    val name: String,
    val isDefault: Boolean = false,
    val pinned: Boolean = false,
    val hidden: Boolean = false,
    val muted: Boolean = false,
    /** The gateway serves it; false is "not running" (F41): its picture is faded. */
    val running: Boolean = true,
    /** Needs you, Unread or Working, counting only what waits outside the chat on screen (A4); none for a hidden bot (A6). */
    val mark: BotMark? = null,
)

/** The bots of the server the app is on, as the drawer, the top bar and Settings show them. */
data class KargaBotsUi(
    /** The server's name as the app shows it ("studio"). */
    val server: String,
    /** The bot on screen. */
    val active: String,
    /** What the rail shows, in order (A1, A3, A7). */
    val rail: List<KargaBotRow>,
    /** Every bot, in order, for Settings › Bots. */
    val all: List<KargaBotRow>,
    /** Another bot needs you: the menu button's badge (F39.01). */
    val otherNeedsYou: Boolean = false,
    /** The marks of the drawer's chat rows, by stored id. */
    val chatMarks: Map<String, BotMark> = emptyMap(),
    /**
     * BL-14: true once the server named its bots (K79); false while the one bot shown is the profile stored at
     * pairing. A request for a bot waits for this, and goes with no effect once a roster that is known has no such bot.
     */
    val rosterKnown: Boolean = true,
) {
    val several: Boolean get() = all.size > 1
    val activeRow: KargaBotRow? get() = all.firstOrNull { it.name == active }
    val defaultName: String get() = all.firstOrNull { it.isDefault }?.name ?: active
}

/** Copy for bots (Flows 37–43). Quoted strings are verbatim from the frames and DESIGN.md §3. */
internal object KargaBotsCopy {
    const val BOTS = "Bots"
    const val PIN = "Pin to top"
    const val UNPIN = "Unpin"
    const val NOTIFICATIONS = "Notifications"
    const val NOTIFICATIONS_ON = "Approvals, questions and replies"
    const val NOTIFICATIONS_OFF = "Muted on this phone"
    const val HIDE = "Hide from the rail"
    const val SHOW = "Show on the rail"
    const val ON_THE_RAIL = "On the rail"
    const val HIDDEN = "Hidden"
    const val DEFAULT_BOT = "Default bot"
    const val PINNED = "Pinned"
    const val TRY_AGAIN = "Try again"
    const val UNDO = "Undo"
    const val NOTIFICATIONS_OFF_LINE = "notifications off"
    fun profileLine(bot: String, server: String) = "Hermes profile $bot on $server"
    fun defaultLine(bot: String, server: String) = "$DEFAULT_BOT · ${profileLine(bot, server)}"
    fun hiddenLine(bot: String, server: String) = "${profileLine(bot, server)} · hidden"
    fun hiddenToast(bot: String) = "$bot is hidden. Find it in Settings › Bots."
    fun settingsIntro(server: String) =
        "The Hermes profiles on $server. Pin, hide or mute them here, or long-press one on the rail. It only changes this phone."
    fun notRunningTitle(bot: String) = "$bot isn’t running"
    fun notRunningBody(bot: String, server: String) =
        "$server knows the Hermes profile $bot, but nothing answers for it. Karga can’t start it for you: start $bot on $server, then try again."
    fun backTo(bot: String) = "Back to $bot"
    fun leftToast(bot: String, server: String, backTo: String) = "$bot is no longer on $server. You’re back in $backTo."
    fun newChatHeadline(bot: String) = "What should $bot do?"
    fun notRunning(server: String) = "not running on $server"
    /** The footer's line: the bot on screen and the connection ("karga · Online"). */
    fun footer(bot: String, status: String) = "$bot · $status"
    /** The top bar's line: the server and the bot on screen ("studio · ops"). */
    fun topBar(server: String, bot: String) = "$server · $bot"
    fun railLabel(bot: String) = "Switch to $bot"

    /** A row's line in Settings › Bots (F40.05, F42.04). */
    fun rowLine(row: KargaBotRow, server: String): String {
        val base = when {
            row.isDefault -> DEFAULT_BOT
            row.hidden -> HIDDEN + if (row.running) "" else " · ${notRunning(server)}"
            row.pinned -> PINNED
            else -> null // the section already says it is on the rail
        }
        return listOfNotNull(base, notRunning(server).takeIf { !row.running && !row.hidden }, NOTIFICATIONS_OFF_LINE.takeIf { row.muted })
            .joinToString(" · ").replaceFirstChar { it.uppercase() }
    }
}

/** A bot's picture (`Bot avatar`): a circle with its initial, 40 on the rail and 32 in a row. */
@Composable
fun KargaBotAvatar(name: String, size: Dp = 40.dp, faded: Boolean = false, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(size)
            .alpha(if (faded) 0.4f else 1f)
            .clip(CircleShape)
            .background(KargaTokenColors.bgSurfaceRaised, CircleShape)
            .border(1.dp, KargaTokenColors.borderDefault, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            name.trim().take(1).uppercase(),
            style = (if (size >= 40.dp) KargaTokenType.bodyStrong else KargaTokenType.captionStrong)
                .copy(color = KargaTokenColors.textPrimary, fontSize = if (size >= 40.dp) 16.sp else 13.sp),
        )
    }
}

/** The 14 dp badge on `bg/surface` holding an 8 dp dot: Needs you in warning, Unread in primary. */
@Composable
private fun MarkBadge(mark: BotMark, modifier: Modifier = Modifier) {
    Box(modifier.size(14.dp).clip(CircleShape).background(KargaTokenColors.bgSurface, CircleShape), contentAlignment = Alignment.Center) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (mark == BotMark.NeedsYou) KargaTokenColors.iconWarning else KargaTokenColors.iconPrimary, CircleShape))
    }
}

/** Working: a 2 dp `icon/primary` arc on a `border/default` track, 4 dp outside the picture, once every 1.2 s. */
@Composable
private fun WorkingArc(diameter: Dp) {
    val transition = rememberInfiniteTransition(label = "bot-working")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1200, easing = LinearEasing), RepeatMode.Restart),
        label = "bot-working-angle",
    )
    val track = KargaTokenColors.borderDefault
    val arc = KargaTokenColors.iconPrimary
    Canvas(Modifier.size(diameter).rotate(angle)) {
        val stroke = 2.dp.toPx()
        val topLeft = Offset(stroke / 2, stroke / 2)
        val arcSize = Size(size.width - stroke, size.height - stroke)
        drawArc(track, 0f, 360f, false, topLeft, arcSize, style = Stroke(stroke))
        drawArc(arc, -90f, 120f, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
    }
}

/**
 * One cell of the rail (`Rail item`, F37.02): 56 × 52, the picture, the bot on screen's 4 × 28 bar at the rail's
 * edge, and one mark. A tap switches; a long-press opens the bot menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KargaRailItem(row: KargaBotRow, active: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Box(
        Modifier
            .width(64.dp)
            .height(52.dp)
            .semantics {
                selected = active
                contentDescription = KargaBotsCopy.railLabel(row.name)
                customActions = listOf(CustomAccessibilityAction(KargaBotsCopy.BOTS) { onLongClick(); true })
            }
            .combinedClickable(role = Role.Tab, onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
    ) {
        if (active) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .size(width = 4.dp, height = 28.dp)
                    .clip(RoundedCornerShape(topEnd = 2.dp, bottomEnd = 2.dp))
                    .background(KargaTokenColors.iconPrimary),
            )
        }
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            if (row.mark == BotMark.Working) WorkingArc(48.dp)
            KargaBotAvatar(row.name, 40.dp, faded = !row.running)
            if (row.mark == BotMark.NeedsYou || row.mark == BotMark.Unread) {
                MarkBadge(row.mark, Modifier.align(Alignment.TopEnd).offset(x = (-2).dp, y = 2.dp))
            }
        }
    }
}

/**
 * The rail at the drawer's left edge (F37.01, F37.02): 64 wide, the Karga mark at the top (a mark, not a button), a
 * 24 × 1 divider, then one cell per visible bot, 8 apart. More bots than fit scroll; the mark and divider stay (A7).
 */
@Composable
fun KargaBotRail(bots: KargaBotsUi, onSwitch: (String) -> Unit, onMenu: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.width(64.dp).fillMaxHeight().padding(top = 58.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        KargaLogoMark(Modifier.size(32.dp))
        Spacer(Modifier.height(8.dp))
        Box(Modifier.size(width = 24.dp, height = 1.dp).background(KargaTokenColors.borderSubtle))
        Spacer(Modifier.height(8.dp))
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            bots.rail.forEach { row ->
                KargaRailItem(row, row.name == bots.active, onClick = { onSwitch(row.name) }, onLongClick = { onMenu(row.name) })
            }
        }
    }
}

/** A sheet row with an icon, a label, an optional line, and an optional switch at its end. */
@Composable
private fun BotMenuRow(icon: Int, label: String, detail: String? = null, toggle: Boolean? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = if (toggle != null) Role.Switch else Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Image(painterResource(icon), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(label, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            detail?.let { BasicText(it, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary)) }
        }
        toggle?.let { KargaSwitch(on = it) }
    }
}

/**
 * The bot menu (F40.01, F40.03, F40.06, F42.03), the `List sheet`: the bot's name and one line, then Pin to top or
 * Unpin, Notifications with its switch, and Hide from the rail. The default bot has Notifications only; a hidden
 * bot has Show on the rail and Notifications.
 */
@Composable
fun KargaBotMenuSheet(
    row: KargaBotRow,
    server: String,
    onPin: () -> Unit,
    onNotifications: () -> Unit,
    onHide: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val line = when {
        row.isDefault -> KargaBotsCopy.defaultLine(row.name, server)
        row.hidden -> KargaBotsCopy.hiddenLine(row.name, server)
        else -> KargaBotsCopy.profileLine(row.name, server)
    }
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = row.name, subtitle = line, onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            if (row.hidden && !row.isDefault) {
                BotMenuRow(R.drawable.karga_chat_eye, KargaBotsCopy.SHOW, onClick = onHide)
            } else if (!row.isDefault) {
                BotMenuRow(R.drawable.karga_chat_pin, if (row.pinned) KargaBotsCopy.UNPIN else KargaBotsCopy.PIN, onClick = onPin)
            }
            BotMenuRow(
                R.drawable.karga_icon_bell,
                KargaBotsCopy.NOTIFICATIONS,
                if (row.muted) KargaBotsCopy.NOTIFICATIONS_OFF else KargaBotsCopy.NOTIFICATIONS_ON,
                toggle = !row.muted,
                onClick = onNotifications,
            )
            if (!row.isDefault && !row.hidden) {
                BotMenuRow(R.drawable.karga_chat_eye, KargaBotsCopy.HIDE, onClick = onHide)
            }
        }
    }
}

/** A chat row's or a bot row's mark at its end: an 8 dp warning dot, a primary dot, or the spinner. */
@Composable
fun KargaRowMark(mark: BotMark?) {
    when (mark) {
        BotMark.NeedsYou -> Box(Modifier.size(8.dp).clip(CircleShape).background(KargaTokenColors.iconWarning, CircleShape))
        BotMark.Unread -> Box(Modifier.size(8.dp).clip(CircleShape).background(KargaTokenColors.iconPrimary, CircleShape))
        BotMark.Working -> com.karga.android.ui.karga.kit.KargaSpinner(size = 14.dp)
        null -> Unit
    }
}

/** One `Bot row` of Settings › Bots: the picture at 32, the name and its line, the check for the bot on screen, the mark. */
@Composable
private fun KargaBotSettingsRow(row: KargaBotRow, server: String, active: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(58.dp)
            .clip(KargaShapes.md)
            .then(if (active) Modifier.background(KargaTokenColors.bgPressed, KargaShapes.md) else Modifier)
            .semantics { selected = active }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp)
            .alpha(if (row.hidden) 0.5f else 1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        KargaBotAvatar(row.name, 32.dp, faded = !row.running && !row.hidden)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(row.name, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = KargaBotsCopy.rowLine(row, server)
            if (line.isNotEmpty()) BasicText(line, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        KargaRowMark(row.mark)
        if (active) {
            Image(painterResource(R.drawable.karga_chat_check), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
        }
    }
}

/** Settings › Bots (F40.05, F42.04): one line of text, then "On the rail" and "Hidden". A tap opens that bot's menu. */
@Composable
fun KargaBotsSettingsScreen(bots: KargaBotsUi, onBack: () -> Unit, onBot: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaBotsCopy.BOTS, onBack = onBack)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            BasicText(
                KargaBotsCopy.settingsIntro(bots.server),
                Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary),
            )
            val shown = bots.all.filter { !it.hidden || it.isDefault }
            val hidden = bots.all.filter { it.hidden && !it.isDefault }
            Section(KargaBotsCopy.ON_THE_RAIL)
            shown.forEach { KargaBotSettingsRow(it, bots.server, it.name == bots.active) { onBot(it.name) } }
            if (hidden.isNotEmpty()) {
                Section(KargaBotsCopy.HIDDEN)
                hidden.forEach { KargaBotSettingsRow(it, bots.server, it.name == bots.active) { onBot(it.name) } }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Section(label: String) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 12.dp, end = 4.dp, bottom = 6.dp)) {
        BasicText(label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
    }
}
