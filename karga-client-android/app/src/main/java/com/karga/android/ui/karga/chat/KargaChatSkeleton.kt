package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.kit.KARGA_LOADING
import com.karga.android.ui.karga.kit.KARGA_SKELETON_TAG
import com.karga.android.ui.karga.kit.KargaSkeletonLine
import com.karga.android.ui.karga.kit.breathe
import com.karga.android.ui.karga.kit.rememberSkeletonPhase

/**
 * A stored chat while it loads: two exchanges in the conversation's own shapes (a user bubble on the right, reply lines
 * on the left), breathing top to bottom. The real turns replace it, so opening a chat never flashes the greeting.
 */
@Composable
internal fun KargaChatSkeleton(modifier: Modifier = Modifier) {
    val phase = rememberSkeletonPhase()
    Column(
        modifier.padding(top = 16.dp).semantics { contentDescription = KARGA_LOADING },
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        repeat(2) { turn ->
            val shift = turn * 0.3f
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Box(
                    Modifier
                        .fillMaxWidth(if (turn == 0) 0.62f else 0.48f)
                        .height(44.dp)
                        .clip(KargaShapes.lg)
                        .graphicsLayer { alpha = 0.45f + 0.55f * breathe(phase, shift) }
                        .background(KargaTokenColors.bgSunken, KargaShapes.lg)
                        .testTag(KARGA_SKELETON_TAG),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)) {
                listOf(0.94f, 0.88f, 0.72f, if (turn == 0) 0.5f else 0.8f).forEachIndexed { line, width ->
                    Box(Modifier.fillMaxWidth(width)) { KargaSkeletonLine(height = 14.dp, phase = phase, shift = shift + 0.08f * (line + 1)) }
                }
            }
        }
    }
}
