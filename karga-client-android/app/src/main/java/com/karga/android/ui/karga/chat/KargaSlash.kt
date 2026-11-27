package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/**
 * One slash command the composer offers (Figma F20.01): its name with the slash, what it does in one line (Hermes'
 * own description), and "skill" or "command" when the server says.
 */
data class KargaCommand(val name: String, val description: String, val kind: String? = null)

/** One palette row's height (F20.01: 10 above and 10 below a 20-high name); six rows fill the palette. */
private val COMMAND_ROW_HEIGHT = 40.dp
private val COMMAND_ROWS_SHOWN = 6

/**
 * DG6 §27: Send (and Enter) with the palette open fills the first match, exactly as a tap does, followed by a space
 * that closes the palette. It never executes; Send is the only way to run a command. Null when there is nothing to fill.
 */
fun fillCommandOnEnter(commands: List<KargaCommand>): String? = commands.firstOrNull()?.let { "${it.name} " }

/**
 * The slash-command palette above the composer (Figma `Command palette`, F20.01 and F20.02). The highlighted row is
 * the first match, the one Send completes to. Six rows show; the rest scroll. Tapping a row fills the composer with
 * that command and a space; nothing is sent.
 */
@Composable
fun KargaCommandPalette(commands: List<KargaCommand>, onPick: (KargaCommand) -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            // Elevation/Float: a 1 px haze and a 2 px shadow (Figma), in the composer shadow's colour
            .shadow(
                elevation = 2.dp,
                shape = KargaShapes.lg,
                ambientColor = KargaTokenColors.shadowComposer.copy(alpha = 0.04f),
                spotColor = KargaTokenColors.shadowComposer.copy(alpha = 0.08f),
            )
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.lg)
            .border(1.dp, KargaTokenColors.borderSubtle, KargaShapes.lg)
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        Column(
            Modifier
                .heightIn(max = COMMAND_ROW_HEIGHT * COMMAND_ROWS_SHOWN)
                .verticalScroll(rememberScrollState()),
        ) {
            commands.forEachIndexed { index, command ->
                KargaCommandRow(command, highlighted = index == 0, onClick = { onPick(command) })
            }
        }
    }
}

/** One row of the palette (Figma `Command row`): the name in the code style, the description in one line. */
@Composable
private fun KargaCommandRow(command: KargaCommand, highlighted: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = COMMAND_ROW_HEIGHT)
            .clip(KargaShapes.sm)
            .background(if (highlighted) KargaTokenColors.bgPressed else Color.Transparent, KargaShapes.sm)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Karga/Code strong: the mono face at medium weight, in the primary colour
        BasicText(
            command.name,
            style = KargaTokenType.code.copy(fontWeight = FontWeight.Medium, color = KargaTokenColors.textPrimary),
        )
        BasicText(
            command.description,
            style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** The banner's text lines are the style's line boxes, not the font's own height (as the drawer's text boxes do it). */
private val BannerPlatform = PlatformTextStyle(includeFontPadding = false)
private val BannerLines = LineHeightStyle(alignment = LineHeightStyle.Alignment.Proportional, trim = LineHeightStyle.Trim.None)

/** The banner's tint (Figma `Banner`): a notice is neutral; a refusal is danger; an unconfirmed write is a warning. */
enum class KargaNoticeTone { Neutral, Danger, Warning }

/**
 * A notice above the composer with one action (Figma `Banner`): the connection, the goal and its Pause (F20.04), or
 * the context usage with Details (F21.01). [glyphTint] is the glyph's colour when the frame gives it its own: the
 * goal banner's glyph is text/secondary.
 */
@Composable
fun KargaNoticeBanner(
    text: String,
    action: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    tone: KargaNoticeTone = KargaNoticeTone.Neutral,
    glyphTint: Color = KargaTokenColors.textPrimary,
    /** The banner's glyph when it is not the tone's own (F32: wifi-off for a lost connection, info for the saved take). */
    glyph: Int? = null,
) {
    val surface = when (tone) {
        KargaNoticeTone.Neutral -> KargaTokenColors.bgSurface
        KargaNoticeTone.Danger -> KargaTokenColors.bgDangerSoft
        KargaNoticeTone.Warning -> KargaTokenColors.bgWarningSoft
    }
    // the banner's own triangle glyph for both alerted tones (Figma `Banner` 27:223); the neutral
    // notice keeps the background glyph it always had
    val shownGlyph = glyph ?: when (tone) {
        KargaNoticeTone.Neutral -> R.drawable.karga_chat_background
        KargaNoticeTone.Danger, KargaNoticeTone.Warning -> R.drawable.karga_banner_alert
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(surface, KargaShapes.md)
            .padding(start = 14.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(painterResource(shownGlyph), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(glyphTint))
        BasicText(
            text,
            // the caption's line box is the frame's 18 dp on every line, a wrapped banner included (F20.04: 56 dp for two).
            // No line cap: the component (52:6563) is auto-height, so a long goal title grows the banner
            style = KargaTokenType.caption.copy(
                color = KargaTokenColors.textPrimary,
                platformStyle = BannerPlatform,
                lineHeightStyle = BannerLines,
            ),
            modifier = Modifier.weight(1f),
        )
        if (action != null) {
            Box(
                Modifier.clip(KargaShapes.xs).clickable(role = Role.Button, onClick = onAction).padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(action, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
            }
        }
    }
}
