package com.karga.android.ui.karga.kit

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenSpace
import com.karga.android.theme.KargaTokenType

/** Pills are `radius/full`: half the height. Kept in one place so the one guard allowlist entry covers it. */
val KargaPill = KargaShapes.pill

/** Top bar: back (or close) icon button, 48 dp, then the title. Figma `Top bar` (31:723), 56 dp high. */
@Composable
fun KargaTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    backIcon: Int = R.drawable.karga_icon_back,
    backLabel: String = "Back",
    /** Under the title, in secondary text (Figma `Top bar` with a subtitle, F15.05). */
    subtitle: String? = null,
) {
    Row(
        modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KargaIconButton(icon = backIcon, label = backLabel, onClick = onBack)
        Spacer(Modifier.width(4.dp))
        Column {
            BasicText(title, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
            if (subtitle != null) BasicText(subtitle, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
    }
}

/** Icon-only button, 48 dp hit area, 24 dp glyph (Figma `Icon button`). */
@Composable
fun KargaIconButton(icon: Int, label: String?, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = KargaTokenColors.iconPrimary) {
    val press = remember { MutableInteractionSource() }
    Box(
        modifier
            .size(48.dp)
            .kargaPress(press)
            .clip(KargaPill)
            .clickable(interactionSource = press, indication = androidx.compose.foundation.LocalIndication.current, role = Role.Button, onClick = onClick)
            .semantics { if (label != null) contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(KargaTokenSpace.icon),
            colorFilter = ColorFilter.tint(tint),
        )
    }
}

/** Badge: small status label (Figma `Badge`, 25:184). */
/** [success] is the success treatment (DG6 §22, a finished task); otherwise the badge is neutral. */
@Composable
fun KargaBadge(text: String, success: Boolean = false) {
    BasicText(
        text,
        modifier = Modifier
            .clip(KargaPill)
            .background(KargaTokenColors.bgSurface, KargaPill)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        style = KargaTokenType.micro.copy(color = if (success) KargaTokenColors.statusOk else KargaTokenColors.textSecondary),
    )
}

/**
 * Copy for a server fact the pairing does not carry (designer rule, requests §5): the value reads
 * "Not shared", never a guess and never a dash.
 */
const val KARGA_NOT_SHARED = "Not shared"

/** A facts value still being read: [KargaDetailRow] draws a placeholder for it. Never shown as text. */
const val KARGA_LOADING_VALUE = "\u0000loading"

/** Key/value line inside a summary card (Figma `Detail row`, 29:260). A missing value reads [KARGA_NOT_SHARED]. */
@Composable
fun KargaDetailRow(label: String, value: String?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicText(label, Modifier.width(120.dp), style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
        if (value == KARGA_LOADING_VALUE) {
            // the value is on its way from the server: a placeholder at the value's end of the row
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { KargaSkeletonLine(width = 120.dp, height = 14.dp) }
        } else {
            BasicText(
                value ?: KARGA_NOT_SHARED,
                Modifier.weight(1f),
                style = KargaTokenType.callout.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.End),
            )
        }
    }
}

/**
 * Titled key/value card (Figma `Summary card`, 37:734). Rows are exposed as a list of
 * pairs, so the caller decides what is known; unknown values read [KARGA_NOT_SHARED].
 */
@Composable
fun KargaSummaryCard(
    title: String,
    icon: Int,
    rows: List<Pair<String, String?>>,
    badge: String? = null,
    modifier: Modifier = Modifier,
    badgeSuccess: Boolean = false,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurface, KargaShapes.lg)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(painterResource(icon), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
            BasicText(title, Modifier.weight(1f), style = KargaTokenType.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, color = KargaTokenColors.textPrimary))
            if (badge != null) KargaBadge(badge, success = badgeSuccess)
        }
        rows.forEach { (label, value) -> KargaDetailRow(label, value) }
    }
}

/** Single-line input with a caption label above (Figma `Text field`, 28:246). */
@Composable
fun KargaTextField(label: String, value: String, onValueChange: (String) -> Unit, helper: String? = null, readOnly: Boolean = false, modifier: Modifier = Modifier, autoFocus: Boolean = false) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
        Box(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(KargaShapes.md)
                .background(KargaTokenColors.bgSurface, KargaShapes.md)
                .border(1.dp, KargaTokenColors.borderSubtle, KargaShapes.md)
                .padding(start = 16.dp, end = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            // the field holds its own selection, so one that takes the focus as it opens starts with its text selected:
            // typing replaces it, a tap edits it
            var field by remember { mutableStateOf(TextFieldValue(value, if (autoFocus) TextRange(0, value.length) else TextRange(value.length))) }
            if (field.text != value) field = TextFieldValue(value, TextRange(value.length))
            val focus = remember { FocusRequester() }
            if (autoFocus) LaunchedEffect(Unit) { focus.requestFocus() }
            BasicTextField(
                value = field,
                onValueChange = {
                    val typed = it.text != field.text
                    field = it
                    if (typed) onValueChange(it.text)
                },
                singleLine = true,
                readOnly = readOnly,
                textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                cursorBrush = SolidColor(KargaTokenColors.textPrimary),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label },
            )
        }
        if (helper != null) BasicText(helper, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    }
}

/**
 * Full-screen dim behind dialogs and sheets (Figma `Scrim`, 25:210). It consumes taps, so nothing
 * behind a modal can be pressed through it. Pass [onDismiss] where a tap outside should close the modal.
 */
@Composable
fun KargaScrim(modifier: Modifier = Modifier, onDismiss: (() -> Unit)? = null) {
    // fades in (DESIGN.md Motion: sheets and scrim)
    val shown = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) { shown.animateTo(1f, KargaMotion.fade()) }
    Box(
        modifier.fillMaxSize().graphicsLayer { alpha = shown.value }.background(KargaTokenColors.scrim)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss ?: {}),
    )
}

/** Centred confirmation (Figma `Dialog`, 32:578). Use only for permanent or irreversible choices. */
@Composable
fun KargaDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    cancelLabel: String,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    /** The confirm button is the destructive action (Figma Dialog "Delete"). */
    confirmDanger: Boolean = false,
) {
    val metrics = rememberKargaMetrics()
    val fits = rememberFitsSideBySide(listOf(cancelLabel, confirmLabel), KargaTokenType.label, horizontalPadding = 16.dp, gap = 8.dp)
    Column(
        modifier
            .widthIn(max = 340.dp)
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.lg)
            .padding(start = metrics.gutter(24.dp), end = metrics.gutter(24.dp), top = 24.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(title, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
        BasicText(body, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
        // side by side when both labels fit on one line each; otherwise stacked full width, confirm first
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            if (fits(maxWidth)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    SmallPill(label = cancelLabel, primary = false, onClick = onCancel)
                    Spacer(Modifier.width(8.dp))
                    SmallPill(label = confirmLabel, primary = true, onClick = onConfirm, danger = confirmDanger)
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallPill(label = confirmLabel, primary = true, onClick = onConfirm, modifier = Modifier.fillMaxWidth(), danger = confirmDanger)
                    SmallPill(label = cancelLabel, primary = false, onClick = onCancel, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun SmallPill(label: String, primary: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, danger: Boolean = false) {
    // a danger pill is the destructive confirmation (Figma Dialog "Delete": danger soft fill, danger text)
    val fill = when {
        danger -> KargaTokenColors.bgDangerSoft
        primary -> KargaTokenColors.bgInverse
        else -> Color.Transparent
    }
    val ink = when {
        danger -> KargaTokenColors.textDanger
        primary -> KargaTokenColors.textInverse
        else -> KargaTokenColors.textPrimary
    }
    Box(
        modifier
            .height(KargaTokenSpace.buttonSmallHeight)
            .clip(KargaPill)
            .background(fill, KargaPill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = KargaTokenType.label.copy(color = ink))
    }
}

/** Outlined secondary pill on the scanner (Figma `Button`, 39:160). */
@Composable
fun KargaOutlinedPill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    KargaOutlinedPill(label, onClick, modifier, selected = false)
}

/**
 * The outlined pill as a choice (K35 pickers). [selected] fills it with the pressed tint so the
 * user can see which option they picked; the default keeps every earlier caller unchanged.
 */
@Composable
fun KargaOutlinedPill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, selected: Boolean) {
    Box(
        modifier
            .fillMaxWidth()
            .height(KargaTokenSpace.buttonHeight)
            .clip(KargaPill)
            .background(if (selected) KargaTokenColors.bgPressed else KargaTokenColors.bgSurface, KargaPill)
            .border(1.dp, KargaTokenColors.borderDefault, KargaPill)
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

/**
 * Indeterminate spinner (Figma `Spinner`, 25:203): a 20 dp track with a short bright arc
 * that turns continuously. Used only when no better progress exists.
 */
@Composable
fun KargaSpinner(modifier: Modifier = Modifier, size: Dp = 20.dp) {
    val transition = rememberInfiniteTransition(label = "karga-spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing), RepeatMode.Restart),
        label = "karga-spinner-angle",
    )
    Canvas(modifier.size(size).rotate(angle)) {
        val stroke = size.toPx() * 0.12f
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
        drawArc(
            color = KargaTokenColors.spinnerTrack,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = KargaTokenColors.iconPrimary,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round),
        )
    }
}

/**
 * Scanner scene (Figma `Scanner`, 36:729): always dark, with the approved viewfinder over
 * the live camera [preview]. The QR is a short-lived invitation and never carries keys.
 */
@Composable
fun KargaScannerScene(
    instruction: String,
    expiry: String,
    modifier: Modifier = Modifier,
    preview: @Composable () -> Unit = {},
) {
    Column(
        modifier.fillMaxSize().background(KargaTokenColors.bgBrand),
        verticalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(instruction, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.gray0))
        Box(Modifier.size(KargaTokenSpace.viewfinder), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxSize()) { preview() }
            Image(painterResource(R.drawable.karga_viewfinder), null, Modifier.fillMaxSize())
        }
        BasicText(expiry, style = KargaTokenType.caption.copy(color = KargaTokenColors.gray0.copy(alpha = 0.7f)))
    }
}
