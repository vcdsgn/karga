package com.karga.android.ui.karga.pairing

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaTopBar

/** Copy from Figma F02.02, F02.05 and F02.06. */
internal object KargaPasteCopy {
    const val TITLE = "Pair with a link"
    const val HEADLINE = "Paste the pairing link"
    const val BODY = "karga pair prints a link under the QR code. Copy it to this phone and paste it here."
    const val HELPER = "Links work once and expire after 5 minutes."
    /** Body under the error states (F02.05, F02.06). */
    const val ERROR_BODY = "Paste the full pairing code from your server, then check its address before pairing."
    const val MALFORMED = "That’s not the whole code. It starts with karga-pair://"
    const val USED_OR_EXPIRED = "That code is used up or expired. Run karga pair for a new one."
    const val CONTINUE = "Continue"
}

/** Why the paste field is in error (F02.05 malformed, F02.06 used or expired). */
enum class KargaPasteError(val message: String) {
    Malformed(KargaPasteCopy.MALFORMED),
    UsedOrExpired(KargaPasteCopy.USED_OR_EXPIRED),
}

/**
 * F02.02 paste-link: the link field and Continue. The keyboard is the system's. [error] shows the danger
 * outline, the error under the field, and the error body (F02.05, F02.06). The caller parses the link on Continue.
 */
@Composable
fun KargaPasteLinkScreen(
    value: String,
    onValueChange: (String) -> Unit,
    onBack: () -> Unit,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    error: KargaPasteError? = null,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas).windowInsetsPadding(WindowInsets.systemBars)) {
        KargaTopBar(title = KargaPasteCopy.TITLE, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(KargaPasteCopy.HEADLINE, style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary))
                BasicText(
                    if (error == null) KargaPasteCopy.BODY else KargaPasteCopy.ERROR_BODY,
                    style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .background(KargaTokenColors.bgSurface, KargaShapes.md)
                        .border(1.5.dp, if (error == null) KargaTokenColors.borderFocus else KargaTokenColors.borderDanger, KargaShapes.md)
                        .padding(start = 16.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = value,
                        onValueChange = onValueChange,
                        singleLine = true,
                        textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                        cursorBrush = SolidColor(KargaTokenColors.textPrimary),
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Pairing link" },
                    )
                    if (value.isNotEmpty()) {
                        Box(
                            Modifier
                                .size(32.dp)
                                .clickable(role = Role.Button) { onValueChange("") }
                                .semantics { contentDescription = "Clear link" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(painterResource(R.drawable.karga_icon_x), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
                        }
                    }
                }
                if (error == null) {
                    BasicText(KargaPasteCopy.HELPER, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                } else {
                    BasicText(error.message, style = KargaTokenType.caption.copy(color = KargaTokenColors.textDanger))
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 8.dp)) {
            KargaButton(label = KargaPasteCopy.CONTINUE, kind = KargaButtonKind.Primary, onClick = onContinue)
        }
    }
}
