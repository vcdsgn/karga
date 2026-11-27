package com.karga.android.ui.karga.brand

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp

/**
 * The three ways the design paints the crow. Each is read from its own export; [KargaCrowPaths] carries what
 * differs between them.
 */
@Immutable
enum class KargaCrowStyle {
    /** `Logo / Mark` (Figma 22:38): flat body, sheen at 0.6, eye at 0.9. */
    MARK,

    /** `karga/crow` tone=Ink (195:57): flat body, everything at full strength. The Light app icon and the Play listing. */
    FLAT,

    /**
     * `karga/crow` tone=Paper (195:70) and both splash emblems: the body dissolves from the head toward the
     * tail, sheen at 0.6, eye at 0.8.
     */
    DISSOLVE,
}

/**
 * The crow as one vector, painted in the export's order. [body] colours the bird, its tongue and the branch;
 * [detail] colours the sheen, the strands and the eye. In [KargaCrowStyle.DISSOLVE] the branch and the bird fade
 * from [body] to transparent along the design's own axes.
 */
fun kargaCrow(style: KargaCrowStyle, body: Color, detail: Color): ImageVector {
    val side = KargaCrowPaths.VIEWPORT
    return ImageVector.Builder(
        defaultWidth = side.dp,
        defaultHeight = side.dp,
        viewportWidth = side,
        viewportHeight = side,
        name = "karga/crow",
    ).apply {
        KargaCrowPaths.PATHS.forEachIndexed { index, path ->
            val fill: Brush = when {
                style == KargaCrowStyle.DISSOLVE && path.name == "branch" -> dissolve(KargaCrowPaths.DISSOLVE_BRANCH, body)
                style == KargaCrowStyle.DISSOLVE && path.name == "silhouette" -> dissolve(KargaCrowPaths.DISSOLVE_SILHOUETTE, body)
                path.body -> SolidColor(body)
                else -> SolidColor(detail)
            }
            addPath(
                pathData = KargaCrowPaths.nodes[index],
                pathFillType = if (path.evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
                fill = fill,
                fillAlpha = when (style) {
                    KargaCrowStyle.MARK -> path.alphaMark
                    KargaCrowStyle.FLAT -> path.alphaFlat
                    KargaCrowStyle.DISSOLVE -> path.alphaDissolve
                },
            )
        }
    }.build()
}

/** The design's dissolve: full strength at (x1, y1), gone at (x2, y2). */
private fun dissolve(axis: FloatArray, from: Color): Brush = Brush.linearGradient(
    colors = listOf(from, from.copy(alpha = 0f)),
    start = Offset(axis[0], axis[1]),
    end = Offset(axis[2], axis[3]),
)

/** [kargaCrow] as an image. The modifier gives its box; the crow fills it (its frame is square). */
@Composable
fun KargaCrow(style: KargaCrowStyle, body: Color, detail: Color, modifier: Modifier = Modifier) {
    val vector = remember(style, body, detail) { kargaCrow(style, body, detail) }
    Image(
        painter = rememberVectorPainter(vector),
        contentDescription = null,
        modifier = modifier,
        contentScale = ContentScale.Fit,
    )
}
