package com.karga.android.ui.karga.chat

import androidx.compose.runtime.getValue
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/** Copy for the clarify card (Figma F12.01–F12.03). Quoted strings are verbatim from the frames. */
internal object KargaClarifyCopy {
    const val ASKED = "Hermes has a question"
    const val ANSWERED = "Answered"
    const val PICK_ONE = "Pick one"
    const val OTHER = "Something else"
    const val SKIP = "Skip"
    const val CONFIRM = "Confirm and continue"
    fun progress(index: Int, total: Int): String = "$index of $total"
}

/** What the user has chosen on a clarify card: one of the offered options, or their own typed answer. */
sealed interface KargaClarifySelection {
    data class Option(val index: Int) : KargaClarifySelection
    data object Other : KargaClarifySelection
}

/**
 * The pending clarify card (Figma `Clarify card`, F12.01 and F12.02). Confirm needs a selection; when the own-answer
 * row is chosen it also needs text. An unselected Confirm is drawn disabled, which is a decision to confirm.
 */
@Composable
fun KargaClarifyCard(
    question: String,
    options: List<String>,
    selection: KargaClarifySelection?,
    otherText: String,
    onSelect: (KargaClarifySelection) -> Unit,
    onOtherText: (String) -> Unit,
    onSkip: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    progress: String = KargaClarifyCopy.progress(1, 1),
) {
    val canConfirm = when (selection) {
        null -> false
        KargaClarifySelection.Other -> otherText.isNotBlank()
        is KargaClarifySelection.Option -> true
    }
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.lg)
            .border(1.dp, KargaTokenColors.borderStrong, KargaShapes.lg)
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Image(painterResource(R.drawable.karga_chat_message), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconAccent))
            BasicText(KargaClarifyCopy.ASKED, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
            Spacer(Modifier.weight(1f))
            BasicText(progress, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        BasicText(question, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary))
        // "Pick one" names a choice; a question Hermes offers no choices to is answered in the field below
        if (options.isNotEmpty()) {
            BasicText(KargaClarifyCopy.PICK_ONE, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        Column(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, title ->
                val chosen = selection == KargaClarifySelection.Option(index)
                OptionRow(title = title, selected = chosen, onClick = { onSelect(KargaClarifySelection.Option(index)) })
            }
        }
        OtherInput(
            text = otherText,
            selected = selection == KargaClarifySelection.Other,
            onSelect = { onSelect(KargaClarifySelection.Other) },
            onText = onOtherText,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            ClarifyPill(KargaClarifyCopy.SKIP, primary = false, enabled = true, onClick = onSkip)
            Spacer(Modifier.width(8.dp))
            ClarifyPill(KargaClarifyCopy.CONFIRM, primary = true, enabled = canConfirm, onClick = onConfirm)
        }
    }
}

/** The answered card (Figma F12.03): the check, the question, and the chosen answer in secondary text. */
@Composable
fun KargaClarifyAnswered(
    question: String,
    answer: String,
    modifier: Modifier = Modifier,
    progress: String = KargaClarifyCopy.progress(1, 1),
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.lg)
            .border(1.dp, KargaTokenColors.borderStrong, KargaShapes.lg)
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Image(painterResource(R.drawable.karga_approval_check), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.statusOk))
            BasicText(KargaClarifyCopy.ANSWERED, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
            Spacer(Modifier.weight(1f))
            BasicText(progress, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        BasicText(question, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary))
        BasicText(answer, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
    }
}

/**
 * One offered answer: at least 56 dp, the title, and a 22 dp ring that fills when chosen (Figma `Option`, `Trailing`).
 * The frame draws one line with 16 dp of air above and below it (16 + 24 + 16 = 56). A title too long for the row wraps
 * and the row grows with it, a line at a time, instead of spilling into the next option (V, 2026-12-02).
 */
@Composable
private fun OptionRow(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        BasicText(title, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary), modifier = Modifier.weight(1f))
        KargaRing(selected)
    }
}

/** The 22 dp selection ring: 1.5 dp grey when open, a 7 dp white ring when chosen (Figma `ring`). */
@Composable
internal fun KargaRing(selected: Boolean) {
    val at by androidx.compose.animation.core.animateFloatAsState(if (selected) 1f else 0f, com.karga.android.ui.karga.kit.KargaMotion.arrive(), label = "karga-ring")
    val color = androidx.compose.ui.graphics.lerp(KargaTokenColors.borderStrong, KargaTokenColors.iconPrimary, at.coerceIn(0f, 1f))
    Box(Modifier.size(22.dp).border((1.5f + 5.5f * at).dp, color, CircleShape))
}

/** Test tag for the own-answer text field. */
internal const val OTHER_FIELD_TAG = "clarify-other-field"

/** The own-answer row (Figma `Other`): tapping it selects it and opens typing; the accent border marks it chosen. */
@Composable
private fun OtherInput(text: String, selected: Boolean, onSelect: () -> Unit, onText: (String) -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) KargaTokenColors.borderFocus else KargaTokenColors.borderSubtle, KargaShapes.md)
            .clickable(role = Role.Button, onClick = onSelect)
            .padding(start = 16.dp, end = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (text.isEmpty() && !selected) {
            BasicText(KargaClarifyCopy.OTHER, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
        }
        BasicTextField(
            value = text,
            onValueChange = onText,
            singleLine = true,
            textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
            cursorBrush = SolidColor(KargaTokenColors.borderFocus),
            modifier = Modifier.fillMaxWidth().testTag(OTHER_FIELD_TAG).onFocusChanged { if (it.isFocused) onSelect() },
        )
    }
}

/** Skip (no fill) and Confirm (inverse, or muted while disabled), 40 dp high (Figma `Skip`, `Confirm`). */
@Composable
private fun ClarifyPill(label: String, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val fill = when {
        !primary -> KargaTokenColors.canvas.copy(alpha = 0f)
        enabled -> KargaTokenColors.bgInverse
        else -> KargaTokenColors.bgPressed
    }
    val ink = when {
        !primary -> KargaTokenColors.textPrimary
        enabled -> KargaTokenColors.textInverse
        else -> KargaTokenColors.textSecondary
    }
    Box(
        Modifier
            .height(40.dp)
            .clip(KargaShapes.pill)
            .background(fill, KargaShapes.pill)
            .clickable(enabled = enabled || !primary, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = KargaTokenType.label.copy(color = ink), maxLines = 1)
    }
}
