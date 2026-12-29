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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaCanvas
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader
import com.karga.android.ui.karga.kit.rememberKargaMetrics

/** Copy for the secret and password sheets (Figma F13.01–F13.03). Quoted strings are verbatim from the frames. */
internal object KargaSecretCopy {
    const val SECRET_TITLE = "Hermes needs a secret"
    const val PASSWORD_TITLE = "Administrator password"
    const val PASSWORD_SUBTITLE = "Needed to run the command below"
    const val VALUE = "Value"
    const val PASSWORD = "Password"
    const val SAVE = "Save secret"
    const val SEND = "Send password"
    const val SKIP = "Skip"
    fun secretHelper(server: String): String = "Saved by Hermes on $server. Not stored on this phone."
    fun passwordHelper(server: String): String = "Sent to Hermes on $server for this session only. Review the command first."
    fun savedToast(server: String): String = "Saved on $server. Not stored on this phone."
    const val WAITING_SECRET = "Waiting for a secret"
    const val SAVED_SECRET = "Saved secret"
    const val WAITING_PASSWORD = "Waiting for a password"
    /** Accessibility label for the reveal control. Not drawn in Figma; a decision to confirm. */
    /** DG6 §20: the reveal control names the action it takes. */
    const val SHOW_VALUE = "Show value"
    const val HIDE_VALUE = "Hide value"
    /** Mask character for the hidden value (Figma uses a run of bullets). */
    const val MASK_CHAR = '•'
}

/** Test tag for the secret value field. */
internal const val SECRET_FIELD_TAG = "secret-value-field"

/**
 * A sheet that asks for a secret or a password (Figma `Secret sheet`, F13.01 and F13.03). The value is masked until the
 * user reveals it. Skip and the primary action are both explicit; a tap outside the sheet does not discard the request.
 * The answers stack as drawn on a phone; on a wide window they share one row at the end of the sheet (K72).
 */
@Composable
fun KargaSecretSheet(
    title: String,
    subtitle: String,
    label: String,
    value: String,
    revealed: Boolean,
    helper: String,
    primaryLabel: String,
    onValueChange: (String) -> Unit,
    onToggleReveal: () -> Unit,
    onPrimary: () -> Unit,
    onSkip: () -> Unit,
    onClose: () -> Unit,
    /** DG6 §20: the value is masked again whenever the app leaves the screen. */
    onRemask: () -> Unit,
    modifier: Modifier = Modifier,
    /** A command the secret is for, with its Copy. Null, or without the copy, draws no command. */
    command: String? = null,
    onCopyCommand: (() -> Unit)? = null,
) {
    // K72: the frame's stacked pair is for a phone; a wide window keeps each answer the width of its label
    val wide = rememberKargaMetrics().wide
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) onRemask() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    KargaSheetFrame(modifier) {
        // DG6 §20: close and skip cancel without submitting, and clear the field
        KargaSheetHeader(title = title, subtitle = subtitle, onClose = { onValueChange(""); onClose() })
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (command != null && onCopyCommand != null) {
                KargaCommandBlock(command = command, onCopy = onCopyCommand)
            }
            SecretField(
                label = label,
                value = value,
                revealed = revealed,
                helper = helper,
                onValueChange = onValueChange,
                onToggleReveal = onToggleReveal,
            )
        }
        if (wide) {
            // K72: on a wide window the two answers share one row at the end of the sheet, each the width of its
            // label, the primary last, as the approval card's answers do
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, top = 20.dp, end = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                KargaButton(
                    label = KargaSecretCopy.SKIP, kind = KargaButtonKind.Secondary, onClick = { onValueChange(""); onSkip() },
                    modifier = Modifier.widthIn(min = KargaCanvas.WIDE_ACTION_MIN), fillWidth = false,
                )
                KargaButton(
                    label = primaryLabel, kind = KargaButtonKind.Primary, onClick = onPrimary,
                    modifier = Modifier.widthIn(min = KargaCanvas.WIDE_ACTION_MIN), fillWidth = false,
                )
            }
        } else {
            Column(
                Modifier.fillMaxWidth().padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 0.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KargaButton(label = primaryLabel, kind = KargaButtonKind.Primary, onClick = onPrimary)
                KargaButton(label = KargaSecretCopy.SKIP, kind = KargaButtonKind.Secondary, onClick = { onValueChange(""); onSkip() })
            }
        }
    }
}

/** The value field: a label, a 52 dp input that masks the value, a reveal control, and the helper line (Figma `Field`). */
@Composable
private fun SecretField(
    label: String,
    value: String,
    revealed: Boolean,
    helper: String,
    onValueChange: (String) -> Unit,
    onToggleReveal: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
        Row(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(KargaShapes.md)
                .background(KargaTokenColors.bgSurface, KargaShapes.md)
                .border(1.5.dp, KargaTokenColors.borderFocus, KargaShapes.md)
                .padding(start = 16.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                cursorBrush = SolidColor(KargaTokenColors.borderFocus),
                visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(KargaSecretCopy.MASK_CHAR),
                modifier = Modifier.weight(1f).testTag(SECRET_FIELD_TAG),
            )
            Box(
                Modifier
                    .size(48.dp)
                    .clickable(role = Role.Button, onClick = onToggleReveal)
                    .semantics { contentDescription = if (revealed) KargaSecretCopy.HIDE_VALUE else KargaSecretCopy.SHOW_VALUE },
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.karga_chat_eye), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
            }
        }
        BasicText(helper, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    }
}
