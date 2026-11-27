package com.karga.android.ui.karga.chat

import com.karga.android.ui.karga.kit.breathe
import com.karga.android.ui.karga.kit.rememberBreath
import com.karga.android.ui.karga.kit.kargaPress
import com.karga.android.ui.karga.kit.KargaMotion
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import com.karga.android.ui.karga.kit.KargaSpinner
import com.karga.android.ui.karga.kit.KargaWaveform

/** Where the voice path is, for the composer that replaces the text field (Figma Flow 07). */
sealed interface KargaVoiceState {
    /** No voice in progress: the normal composer shows. */
    data object Idle : KargaVoiceState
    /**
     * Recording (F07.03): the timer reads [elapsed], e.g. "0:07". [levels] is the recorder's meter window (0..1,
     * oldest first); empty draws the frame's bars (previews and tests).
     */
    data class Recording(val elapsed: String, val levels: List<Float> = emptyList()) : KargaVoiceState
    /** Transcribing (F07.04): the audio is being turned into text. */
    data object Transcribing : KargaVoiceState
}

/** Copy from Figma F07.03 and F07.04. */
internal object KargaVoiceCopy {
    const val TRANSCRIBING = "Transcribing…"
    const val CANCEL = "Cancel recording"
    const val FINISH = "Finish recording"
}

/** The waveform levels drawn on F07.03 (32 bars, dp). Real levels will come from the recorder. */
internal val KargaRecordingBars = listOf(
    3.72f, 6.2f, 9.92f, 7.44f, 13.64f, 18.6f, 11.16f, 16.12f, 21.08f, 12.4f, 8.68f, 14.88f, 19.84f, 17.36f, 9.92f, 6.2f,
    12.4f, 18.6f, 22.32f, 14.88f, 8.68f, 11.16f, 16.12f, 7.44f, 4.96f, 9.92f, 13.64f, 8.68f, 6.2f, 3.72f, 4.96f, 2.48f,
)

/** The muted levels drawn on F07.04 while transcribing (32 bars, dp). */
internal val KargaTranscribingBars = listOf(
    1.86f, 2.48f, 3.72f, 2.48f, 4.96f, 6.82f, 3.72f, 5.58f, 7.44f, 4.34f, 3.1f, 4.96f, 6.82f, 6.2f, 3.72f, 2.48f,
    4.34f, 6.82f, 8.06f, 4.96f, 3.1f, 3.72f, 5.58f, 2.48f, 1.86f, 3.72f, 4.96f, 3.1f, 2.48f, 1.86f, 1.86f, 1.86f,
)

/**
 * The composer while voice is in progress (Figma `Composer` in F07.03 and F07.04). Recording is an
 * accent-outlined field with a waveform, the timer and a white-on-accent Finish. Transcribing is the
 * glass field with a spinner, a muted waveform and a disabled Finish. Neither sends anything by itself:
 * Finish only ends the take, and a draft appears for the user to review (F07.05).
 */
@Composable
fun KargaVoiceComposer(
    state: KargaVoiceState,
    onCancel: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // the bars the take ended on, so transcribing starts from the voice it just heard
    val lastLevels = remember { mutableStateOf(KargaRecordingBars.map { it / 22.32f }) }
    when (state) {
        KargaVoiceState.Idle -> Unit
        is KargaVoiceState.Recording -> {
            Row(
                modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp)
                    .clip(KargaShapes.xl)
                    .background(KargaTokenColors.bgAccentSoft, KargaShapes.xl)
                    .border(1.dp, KargaTokenColors.borderFocus, KargaShapes.xl)
                    .padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircleIcon(R.drawable.karga_chat_cancel, KargaVoiceCopy.CANCEL, onCancel, tint = KargaTokenColors.iconPrimary)
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val levels = state.levels.ifEmpty { KargaRecordingBars.map { it / 22.32f } }
                    lastLevels.value = levels
                    KargaLiveWaveform(levels, KargaTokenColors.iconAccent)
                    BasicText(state.elapsed, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
                }
                // the halo swells with the voice and breathes when quiet (DESIGN.md Motion: listening)
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    KargaVoiceHalo(level = state.levels.takeLast(4).maxOrNull() ?: 0f)
                    val press = remember { MutableInteractionSource() }
                    Box(
                        Modifier.size(40.dp).kargaPress(press).clip(CircleShape).background(KargaTokenColors.bgAccent, CircleShape)
                            .clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onFinish)
                            .semantics { contentDescription = KargaVoiceCopy.FINISH },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(painterResource(R.drawable.karga_chat_finish), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textInverse))
                    }
                }
            }
        }
        KargaVoiceState.Transcribing -> {
            Row(
                modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp)
                    .clip(KargaShapes.xl)
                    .background(KargaTokenColors.bgGlass, KargaShapes.xl)
                    .border(1.dp, KargaTokenColors.borderComposer, KargaShapes.xl)
                    .padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircleIcon(R.drawable.karga_chat_cancel, KargaVoiceCopy.CANCEL, onCancel, tint = KargaTokenColors.iconPrimary)
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    KargaSpinner(size = 16.dp)
                    // the last bars settle into a low travelling wave (DESIGN.md Motion: transcribing)
                    // the wave gives way on narrow phones, so "Transcribing…" stays on one line
                    KargaSettlingWave(lastLevels.value, KargaTokenColors.iconSecondary, Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(2.dp))
                    val breath = breathe(rememberBreath(KargaMotion.TRANSCRIBING_PERIOD_MS, "karga-transcribing-text"))
                    BasicText(
                        KargaVoiceCopy.TRANSCRIBING,
                        style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.graphicsLayer { alpha = 0.55f + 0.45f * breath },
                    )
                }
                // F07.04: Finish is shown but not yet available
                Box(
                    Modifier.size(40.dp).clip(CircleShape).background(KargaTokenColors.bgPressed, CircleShape)
                        .semantics { contentDescription = KargaVoiceCopy.FINISH },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(painterResource(R.drawable.karga_chat_finish_idle), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                }
            }
        }
    }
}

@Composable
private fun CircleIcon(icon: Int, label: String, onClick: () -> Unit, tint: androidx.compose.ui.graphics.Color) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(icon), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(tint))
    }
}

private const val BAR_COUNT = 32
private val BAR_WIDTH = 1.86.dp
private val BAR_GAP = 1.86.dp
private val ROW_HEIGHT = 24.8.dp

/**
 * The live waveform (F07.03 geometry: 32 bars of 1.86 dp in a 24.8 dp row). Each bar eases toward its level every
 * frame ([KargaMotion.BAR_FOLLOW]), so speech flows across instead of jumping; silence rests as dots.
 */
@Composable
internal fun KargaLiveWaveform(levels: List<Float>, color: Color, modifier: Modifier = Modifier) {
    val shown = remember { mutableStateOf(FloatArray(BAR_COUNT)) }
    // eases toward the newest levels and stops once settled, so an idle meter costs no frames
    LaunchedEffect(levels) {
        while (true) {
            withFrameNanos { }
            val next = shown.value.copyOf()
            var moving = false
            for (i in 0 until BAR_COUNT) {
                val want = levels.getOrElse(levels.size - BAR_COUNT + i) { 0f }.coerceIn(0f, 1f)
                val step = (want - next[i]) * KargaMotion.BAR_FOLLOW
                if (kotlin.math.abs(want - next[i]) > 0.002f) moving = true
                next[i] += step
            }
            shown.value = next
            if (!moving) break
        }
    }
    Canvas(modifier.size(width = (BAR_WIDTH + BAR_GAP) * BAR_COUNT - BAR_GAP, height = ROW_HEIGHT)) {
        drawBars(shown.value, color)
    }
}

/**
 * Transcribing (F07.04): the bars the take ended on fade down over half a second into a low wave that travels
 * left to right on a [KargaMotion.TRANSCRIBING_PERIOD_MS] cycle, so waiting reads as work, not a frozen picture.
 */
@Composable
internal fun KargaSettlingWave(from: List<Float>, color: Color, modifier: Modifier = Modifier) {
    val phase = rememberBreath(KargaMotion.TRANSCRIBING_PERIOD_MS, "karga-settling")
    val settle = remember { Animatable(1f) }
    LaunchedEffect(Unit) { settle.animateTo(0f, tween(500, easing = KargaMotion.Emphasized)) }
    Canvas(modifier.size(width = (BAR_WIDTH + BAR_GAP) * BAR_COUNT - BAR_GAP, height = ROW_HEIGHT)) {
        val bars = FloatArray(BAR_COUNT) { i ->
            val wave = 0.08f + 0.22f * breathe(phase, i / BAR_COUNT.toFloat())
            val old = from.getOrElse(from.size - BAR_COUNT + i) { 0f }
            old * settle.value + wave * (1f - settle.value)
        }
        drawBars(bars, color)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBars(bars: FloatArray, color: Color) {
    val w = BAR_WIDTH.toPx()
    val step = w + BAR_GAP.toPx()
    val max = size.height
    // only the bars that fit: a narrowed wave keeps its rhythm instead of squeezing
    val fit = ((size.width + BAR_GAP.toPx()) / step).toInt().coerceAtMost(bars.size)
    for (i in 0 until fit) {
        val h = (bars[i] * max).coerceIn(w, max)
        drawRoundRect(color, Offset(i * step, (max - h) / 2f), Size(w, h), CornerRadius(w / 2f))
    }
}

/**
 * The listening halo behind Finish: a soft lavender disc that swells with the voice (smoothed on a spring) and
 * breathes slowly when quiet ([KargaMotion.BREATH_PERIOD_MS]). Flat colour, no gradient (K21).
 */
@Composable
internal fun KargaVoiceHalo(level: Float) {
    val voice by animateFloatAsState(level.coerceIn(0f, 1f), spring(dampingRatio = 0.7f, stiffness = 300f), label = "karga-halo")
    val breath = breathe(rememberBreath(KargaMotion.BREATH_PERIOD_MS, "karga-halo-breath"))
    val accent = KargaTokenColors.bgAccent
    Canvas(Modifier.size(40.dp)) {
        val base = size.minDimension / 2f
        val r = base + 2.dp.toPx() + 10.dp.toPx() * voice + 2.dp.toPx() * breath * (1f - voice)
        drawCircle(accent.copy(alpha = 0.14f + 0.14f * voice), radius = r)
    }
}
