package com.karga.android.ui.karga

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenSpace
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.brand.KargaAppIcon
import com.karga.android.ui.karga.kit.KargaPill

/** Copy from Figma F01.01 / welcome. Changing it is a design change, not a code change. */
internal object KargaWelcomeCopy {
    const val HEADLINE = "Your Hermes, in your pocket"
    const val SUPPORT = "Karga connects to the Hermes agent you already run. Your chats, audio and keys stay on your server."
    const val SCAN = "Scan pairing code"
    const val PASTE = "Paste a pairing link"
    const val HINT = "On your server, run karga pair to show a code."
    /** From Figma `Demo` (248:15752): the top bar's one label. */
    const val TRY_DEMO = "Try Demo"
}

/**
 * F01.01 welcome: hero (app icon, headline, one supporting sentence), then the actions
 * block (primary scan, secondary paste link, hint). Status and gesture bars belong to
 * the system and are not drawn here.
 *
 * [onTryDemo] is the demo's way in (K58), offered only while no server is paired. Null draws no top bar, as F01.01
 * has none; set, the top bar holds the one label of Figma `Demo` (248:15752) at its right end.
 */
@Composable
fun KargaWelcomeScreen(
    onScanCode: () -> Unit,
    onPasteLink: () -> Unit,
    modifier: Modifier = Modifier,
    onTryDemo: (() -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxSize()
            .background(KargaTokenColors.canvas)
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        if (onTryDemo != null) {
            Row(
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .height(40.dp)
                        .clip(KargaPill)
                        .clickable(role = Role.Button, onClick = onTryDemo)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(KargaWelcomeCopy.TRY_DEMO, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
                }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = KargaTokenSpace.s24, vertical = 8.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            KargaAppIcon(Modifier.size(KargaTokenSpace.heroIcon))
            Column(
                Modifier.fillMaxWidth().padding(top = KargaTokenSpace.s12),
                verticalArrangement = Arrangement.spacedBy(KargaTokenSpace.s12),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BasicText(
                    KargaWelcomeCopy.HEADLINE,
                    style = KargaTokenType.display.copy(color = KargaTokenColors.textPrimary, textAlign = TextAlign.Center),
                )
                BasicText(
                    KargaWelcomeCopy.SUPPORT,
                    style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
                )
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = KargaTokenSpace.s24, end = KargaTokenSpace.s24, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(KargaTokenSpace.s8),
        ) {
            KargaButton(
                label = KargaWelcomeCopy.SCAN,
                kind = KargaButtonKind.Primary,
                onClick = onScanCode,
                leadingIcon = R.drawable.karga_icon_scan,
            )
            KargaButton(
                label = KargaWelcomeCopy.PASTE,
                kind = KargaButtonKind.Secondary,
                onClick = onPasteLink,
            )
            BasicText(
                KargaWelcomeCopy.HINT,
                style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary, textAlign = TextAlign.Center),
                modifier = Modifier.fillMaxWidth().wrapContentHeight(),
            )
        }
    }
}
