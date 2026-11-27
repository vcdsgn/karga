package com.karga.android.ui.karga.kit

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/** Accessible name of a sheet's close control. */
internal const val KARGA_CLOSE = "Close"

/**
 * A bottom sheet's frame (Figma `Sheet`): raised surface, 28 dp top corners, the navigation inset, and the
 * gesture bar's space at the foot (Android draws the bar itself). The caller draws the scrim and anchors the frame to the bottom of the screen.
 */
@Composable
fun KargaSheetFrame(modifier: Modifier = Modifier, body: @Composable ColumnScope.() -> Unit) {
    // rises from its own height on a spring (DESIGN.md Motion: sheets and scrim)
    val shown = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) { shown.animateTo(1f, KargaMotion.arrive()) }
    Column(
        modifier
            .fillMaxWidth()
            .graphicsLayer { translationY = (1f - shown.value) * size.height }
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sheet)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        body()
        // The frames' "System / Gesture bar" stands for Android's own; drawing it doubled the real one. Its space stays.
        Spacer(Modifier.fillMaxWidth().height(24.dp))
    }
}

/** Top of every bottom sheet (Figma `Sheet header`, 29:248): grabber, title, optional subtitle, close. */
@Composable
fun KargaSheetHeader(title: String?, subtitle: String?, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(width = 36.dp, height = 4.dp).background(KargaTokenColors.borderStrong, KargaShapes.pill))
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // F11.02 has no title: the sheet is only its options and a close control.
                if (title != null) BasicText(title, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary))
                if (subtitle != null) {
                    BasicText(subtitle, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                }
            }
            Box(
                Modifier.size(32.dp).clip(CircleShape).background(KargaTokenColors.bgSurface, CircleShape)
                    .clickable(role = Role.Button, onClick = onClose).semantics { contentDescription = KARGA_CLOSE },
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.karga_sheet_close), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
            }
        }
    }
}
