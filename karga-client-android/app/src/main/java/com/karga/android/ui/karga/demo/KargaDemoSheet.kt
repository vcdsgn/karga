package com.karga.android.ui.karga.demo

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.KargaWelcomeCopy
import com.karga.android.ui.karga.brand.KargaLogoMark
import com.karga.android.ui.karga.kit.KargaPill
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSheetFrame

/**
 * The demo's call-to-action sheet (K58; Figma `CTA`, 248:15878): what opens whenever the user tries something that
 * needs a server. The crow mark, "Start using Karga", the welcome's one sentence, and then the welcome's own two
 * ways to pair. Either leaves the demo for real pairing at that step. The scrim, a swipe or Back closes it.
 */
@Composable
internal fun KargaDemoSheet(
    onScan: () -> Unit,
    onPaste: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onDismiss)
    KargaScrim(onDismiss = onDismiss)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        KargaSheetFrame {
            // the grabber area of every sheet (Figma `Notice sheet`)
            Box(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 20.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(width = 36.dp, height = 4.dp).background(KargaTokenColors.borderStrong, KargaPill))
            }
            Column(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // `Logo / Mark` (22:38) at the frame's 56 dp, by its own rule: ink follows text/primary, paper follows bg/canvas
                KargaLogoMark(Modifier.size(56.dp))
                BasicText(KargaDemoCopy.SHEET_TITLE, style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center))
                BasicText(
                    KargaWelcomeCopy.SUPPORT,
                    style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
                )
            }
            Column(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KargaButton(
                    label = KargaWelcomeCopy.SCAN,
                    kind = KargaButtonKind.Primary,
                    onClick = onScan,
                    leadingIcon = R.drawable.karga_icon_scan,
                )
                KargaButton(
                    label = KargaWelcomeCopy.PASTE,
                    kind = KargaButtonKind.Secondary,
                    onClick = onPaste,
                )
                BasicText(
                    KargaWelcomeCopy.HINT,
                    style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
                    modifier = Modifier.fillMaxWidth().wrapContentHeight(),
                )
            }
        }
    }
}
