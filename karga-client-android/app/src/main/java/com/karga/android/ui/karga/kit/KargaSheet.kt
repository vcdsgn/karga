package com.karga.android.ui.karga.kit

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/** Accessible name of a sheet's close control. */
internal const val KARGA_CLOSE = "Close"

/**
 * A bottom sheet's surface (Figma `Sheet`): raised, 28 dp top corners, the navigation inset, and the gesture bar's space
 * at the foot (Android draws the bar itself). It stands in a [KargaSheetHost], which moves it; drawn without one (a
 * preview, a test) it rises by itself. A body taller than the room above the keyboard scrolls; [scrolls] is false for a
 * body that has a scrolling part of its own.
 */
@Composable
fun KargaSheetFrame(modifier: Modifier = Modifier, scrolls: Boolean = true, body: @Composable ColumnScope.() -> Unit) {
    val hosted = LocalKargaSheetHosted.current
    val shown = remember { Animatable(if (hosted) 1f else 0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f, KargaMotion.arrive()) }
    Column(
        modifier
            .fillMaxWidth()
            .graphicsLayer { translationY = (1f - shown.value) * size.height }
            .clip(KargaShapes.sheet)
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sheet)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .then(if (scrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier),
    ) {
        body()
        // The frames' "System / Gesture bar" stands for Android's own; drawing it doubled the real one. Its space stays.
        Spacer(Modifier.fillMaxWidth().height(24.dp))
    }
}

/** The grabber at the top of a sheet: the sheet follows a finger from here, or from anywhere on it. */
@Composable
internal fun KargaSheetGrabber(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 36.dp, height = 4.dp).background(KargaTokenColors.borderStrong, KargaShapes.pill))
    }
}

/** Top of every bottom sheet (Figma `Sheet header`, 29:248): grabber, title, optional subtitle, close. */
@Composable
fun KargaSheetHeader(title: String?, subtitle: String?, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        KargaSheetGrabber()
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 0.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // F11.02 has no title: the sheet is only its options and a close control.
                if (title != null) BasicText(title, style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    BasicText(subtitle, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                }
            }
            val press = remember { MutableInteractionSource() }
            Box(
                Modifier.size(48.dp).kargaPress(press).clip(CircleShape)
                    .clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = KARGA_CLOSE },
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.karga_sheet_close), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconSecondary))
            }
        }
    }
}
