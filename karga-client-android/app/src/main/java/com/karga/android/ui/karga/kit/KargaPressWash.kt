package com.karga.android.ui.karga.kit

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import com.karga.android.theme.KargaTokenColors
import kotlinx.coroutines.launch

/**
 * What a tapped row does under the finger: a faint wash of the text's colour, there at once and gone on the fade.
 * Without one of its own an app gets Compose's debug indication, a black veil that a dark screen does not show.
 */
object KargaPressWash : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = Node(interactionSource)
    override fun equals(other: Any?): Boolean = other === this
    override fun hashCode(): Int = javaClass.hashCode()

    private const val STRENGTH = 0.07f

    private class Node(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
        private val shown = Animatable(0f)

        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect { interaction ->
                    when (interaction) {
                        is PressInteraction.Press -> launch { shown.snapTo(1f) }
                        is PressInteraction.Release, is PressInteraction.Cancel -> launch { shown.animateTo(0f, KargaMotion.fade()) }
                    }
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (shown.value > 0f) drawRect(KargaTokenColors.textPrimary, alpha = STRENGTH * shown.value)
        }
    }
}
