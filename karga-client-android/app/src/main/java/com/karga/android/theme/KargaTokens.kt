package com.karga.android.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.karga.android.R

/**
 * Karga design tokens from the approved Figma library (file 9Ah4uCUulQZCO7b2hxwNXL,
 * Foundations; Dark mode is the canonical state per flow).
 *
 * Light mode (todo #45): each token has a Light value read from Figma's Color collection, resolved through
 * Primitives. Dark values were checked against the same collection.
 */
/** One complete set of token colours. Dark is the canonical state per flow; Light is read from Figma's Color collection. */
private class KargaPalette(
    val canvas: Color,
    val bgInverse: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val textInverse: Color,
    val iconPrimary: Color,
    val bgSurface: Color,
    val bgSurfaceRaised: Color,
    val borderDefault: Color,
    val borderSubtle: Color,
    val bgBrand: Color,
    val scrim: Color,
    val gray0: Color,
    val spinnerTrack: Color,
    val bgSuccessSoft: Color,
    val bgWarningSoft: Color,
    val bgDangerSoft: Color,
    val borderStrong: Color,
    val borderFocus: Color,
    val bgPressed: Color,
    val iconWarning: Color,
    val iconDanger: Color,
    val bgGlass: Color,
    val borderComposer: Color,
    val bgBubbleUser: Color,
    val shadowComposer: Color,
    val bgAccentSoft: Color,
    val bgAccent: Color,
    val iconAccent: Color,
    val textAccent: Color,
    val textWarning: Color,
    val borderDanger: Color,
    val textDanger: Color,
    val bgSunken: Color,
    val iconSecondary: Color,
    val statusOk: Color,
    val chartOcean: Color,
    val chartTeal: Color,
    val chartClay: Color,
    val chartPlum: Color,
    val textLink: Color,
    val codeFunction: Color,
    val codeProperty: Color,
    val codeString: Color,
    val codeKeyword: Color,
    val codeVariable: Color,
    val codeOperator: Color,
    val codeComment: Color,
)

private val DarkPalette = KargaPalette(
        canvas = Color(0xFF121212),
        bgInverse = Color(0xFFFFFFFF),
        textPrimary = Color(0xFFFAFAFA),
        textSecondary = Color(0xFF8F8F8F),
        textMuted = Color(0xFF6B6B6B),
        textInverse = Color(0xFF0A0A0A),
        iconPrimary = Color(0xFFFAFAFA),
        bgSurface = Color(0xFF191919),
        bgSurfaceRaised = Color(0xFF212121),
        borderDefault = Color(0xFF2A2A2A),
        borderSubtle = Color(0xFF212121),
        bgBrand = Color(0xFF141A33),
        scrim = Color(0x99000000),
        gray0 = Color(0xFFFFFFFF),
        spinnerTrack = Color(0xFF2A2A2A),
        bgSuccessSoft = Color(0xFF12301F),
        bgWarningSoft = Color(0xFF33240A),
        bgDangerSoft = Color(0xFF3B1416),
        borderStrong = Color(0xFF4D4D4D),
        borderFocus = Color(0xFFB4A7FF),
        bgPressed = Color(0xFF2A2A2A),
        iconWarning = Color(0xFFFFC53D),
        iconDanger = Color(0xFFFF6369),
        bgGlass = Color(0xB8212121),
        borderComposer = Color(0xFF4D4D4D),
        bgBubbleUser = Color(0xFF2A2A2A),
        shadowComposer = Color(0x14000000),
        bgAccentSoft = Color(0xFF211C40),
        bgAccent = Color(0xFFB4A7FF),
        iconAccent = Color(0xFFB4A7FF),
        textAccent = Color(0xFFB4A7FF),
        textWarning = Color(0xFFFFC53D),
        borderDanger = Color(0xFFFF6369),
        textDanger = Color(0xFFFF6369),
        bgSunken = Color(0xFF0A0A0A),
        iconSecondary = Color(0xFF8F8F8F),
        statusOk = Color(0xFF3DD68C),
        chartOcean = Color(0xFF438AFF),
        chartTeal = Color(0xFF00BC9F),
        chartClay = Color(0xFFFF8251),
        chartPlum = Color(0xFFB385ED),
        textLink = Color(0xFF9AA6FF),
        codeFunction = Color(0xFFFF8B5D),
        codeProperty = Color(0xFF8F9FFF),
        codeString = Color(0xFFC989FE),
        codeKeyword = Color(0xFFFF6E81),
        codeVariable = Color(0xFFFF71D6),
        codeOperator = Color(0xFFC0909C),
        codeComment = Color(0xFF92998F),
)

private val LightPalette = KargaPalette(
        canvas = Color(0xFFFFFFFF),
        bgInverse = Color(0xFF0A0A0A),
        textPrimary = Color(0xFF0A0A0A),
        textSecondary = Color(0xFF6B6B6B),
        textMuted = Color(0xFF8F8F8F),
        textInverse = Color(0xFFFFFFFF),
        iconPrimary = Color(0xFF0A0A0A),
        bgSurface = Color(0xFFF4F4F4),
        bgSurfaceRaised = Color(0xFFFFFFFF),
        borderDefault = Color(0xFFE3E3E3),
        borderSubtle = Color(0xFFECECEC),
        bgBrand = Color(0xFF141A33),
        scrim = Color(0x52000000),
        gray0 = Color(0xFFFFFFFF),
        spinnerTrack = Color(0xFFE3E3E3),
        bgSuccessSoft = Color(0xFFEEFBF3),
        bgWarningSoft = Color(0xFFFFF8E6),
        bgDangerSoft = Color(0xFFFFF0F0),
        borderStrong = Color(0xFFB4B4B4),
        borderFocus = Color(0xFF7E6BF2),
        bgPressed = Color(0xFFECECEC),
        iconWarning = Color(0xFF9E5A00),
        iconDanger = Color(0xFFDC3E42),
        bgGlass = Color(0xB8FFFFFF),
        borderComposer = Color(0xFFE3E3E3),
        bgBubbleUser = Color(0xFFECECEC),
        shadowComposer = Color(0x21000000),
        bgAccentSoft = Color(0xFFF4F2FF),
        bgAccent = Color(0xFF6650DB),
        iconAccent = Color(0xFF6650DB),
        textAccent = Color(0xFF6650DB),
        textWarning = Color(0xFF9E5A00),
        borderDanger = Color(0xFFDC3E42),
        textDanger = Color(0xFFDC3E42),
        bgSunken = Color(0xFFF4F4F4),
        iconSecondary = Color(0xFF6B6B6B),
        statusOk = Color(0xFF218358),
        chartOcean = Color(0xFF1259BE),
        chartTeal = Color(0xFF007D70),
        chartClay = Color(0xFFCB5325),
        chartPlum = Color(0xFF63408D),
        textLink = Color(0xFF4F55E8),
        codeFunction = Color(0xFFCA4C04),
        codeProperty = Color(0xFF5A60FE),
        codeString = Color(0xFFAF26FF),
        codeKeyword = Color(0xFFE8033E),
        codeVariable = Color(0xFFD801AD),
        codeOperator = Color(0xFFA6667A),
        codeComment = Color(0xFF61685E),
)

object KargaTokenColors {
    /** `text/link` — links in replies and messages: coloured and underlined so they stand out in long text (F34.01). */
    val textLink: Color get() = active.textLink
    /** `code/function` — a command or function name in a code block (F34). */
    val codeFunction: Color get() = active.codeFunction
    /** `code/property` — a flag, option or property. */
    val codeProperty: Color get() = active.codeProperty
    /** `code/string` — a string or number. */
    val codeString: Color get() = active.codeString
    /** `code/keyword` — a keyword. */
    val codeKeyword: Color get() = active.codeKeyword
    /** `code/variable` — a variable. */
    val codeVariable: Color get() = active.codeVariable
    /** `code/operator` — an operator or punctuation. */
    val codeOperator: Color get() = active.codeOperator
    /** `code/comment` — a comment. */
    val codeComment: Color get() = active.codeComment
    /** The palette in use. Dark until [select] is called; MainActivity selects it from the system night setting. */
    private var active: KargaPalette = DarkPalette

    /** Chooses the Light or Dark palette (todo #45). Called before the first composition; a change recreates the activity. */
    fun select(light: Boolean) {
        active = if (light) LightPalette else DarkPalette
    }

    /** `bg/canvas` — every screen background. */
    val canvas: Color get() = active.canvas
    /** `bg/inverse` — the primary pill button fill (white in Dark). */
    val bgInverse: Color get() = active.bgInverse
    /** `text/primary`. */
    val textPrimary: Color get() = active.textPrimary
    /** `text/secondary`. */
    val textSecondary: Color get() = active.textSecondary
    /** Typed search text and placeholders in the chat search field (Figma F17.03, #6b6b6b). */
    val textMuted: Color get() = active.textMuted
    /** `text/inverse` — label on the inverse pill. */
    val textInverse: Color get() = active.textInverse
    /** `icon/primary`. */
    val iconPrimary: Color get() = active.iconPrimary
    /** `bg/surface` — summary cards, inputs, secondary pills. */
    val bgSurface: Color get() = active.bgSurface
    /** `bg/surface-raised` — dialogs. */
    val bgSurfaceRaised: Color get() = active.bgSurfaceRaised
    /** `border/default` — outlined secondary pills on the scanner. */
    val borderDefault: Color get() = active.borderDefault
    /** `border/subtle` — text-field outline. */
    val borderSubtle: Color get() = active.borderSubtle
    /** `bg/brand` — the scanner scene; always dark, regardless of theme. */
    val bgBrand: Color get() = active.bgBrand
    /** `bg/scrim` — dims the screen behind dialogs. */
    val scrim: Color get() = active.scrim
    /** `gray/0` — white text and strokes on the scanner. */
    val gray0: Color get() = active.gray0
    /** Track colour of the progress spinner (`spinner/track`). */
    val spinnerTrack: Color get() = active.spinnerTrack
    /** `bg/warning-soft` — the circle behind the expired-code icon (F03.02). */
    val bgWarningSoft: Color get() = active.bgWarningSoft

    /** `bg/success-soft`: the Notifications row's Instant badge (F24, F30.03). */
    val bgSuccessSoft: Color get() = active.bgSuccessSoft
    /** `bg/danger-soft` — the circle behind the unreachable icon (F04.03). */
    val bgDangerSoft: Color get() = active.bgDangerSoft
    /** `border/strong` — the notice-sheet grabber. */
    val borderStrong: Color get() = active.borderStrong
    /** `border/focus` — the focused link field outline (F02.02). */
    val borderFocus: Color get() = active.borderFocus
    /** `bg/pressed` — the pressed keyboard keys shown in the Figma keyboard frame. */
    val bgPressed: Color get() = active.bgPressed
    /** The amber clock glyph's fill, as set on the icon in F03.02. */
    val iconWarning: Color get() = active.iconWarning
    /** The red glyph's fill, as set on the icon in F04.03. */
    val iconDanger: Color get() = active.iconDanger
    /** `bg/glass` — the composer fill (rgba 33,33,33 at 72%). The Figma blur has nothing behind it on the canvas. */
    val bgGlass: Color get() = active.bgGlass
    /** `border/composer` — the composer outline. */
    val borderComposer: Color get() = active.borderComposer
    /** `bg/bubble-user` — the user's message bubble. */
    val bgBubbleUser: Color get() = active.bgBubbleUser
    /** `shadow/composer` — the soft shadow under the composer (rgba 0,0,0,0.08). */
    val shadowComposer: Color get() = active.shadowComposer
    /** `bg/accent-soft` — the recording composer fill (lavender at low strength). */
    val bgAccentSoft: Color get() = active.bgAccentSoft
    /** `bg/accent` — the Finish button while recording. */
    val bgAccent: Color get() = active.bgAccent
    /** `icon/accent` — the recording waveform bars and the focus outline. */
    val iconAccent: Color get() = active.iconAccent
    /** `text/accent` — the dictation chip label. */
    val textAccent: Color get() = active.textAccent
    /** `text/warning` — the "Not refined · Retry" chip label and the speech banner (F09.01, F09.04). */
    val textWarning: Color get() = active.textWarning
    /** `border/danger` — the paste field when the link is not accepted (F02.05, F02.06). */
    val borderDanger: Color get() = active.borderDanger
    /** `text/danger` — the error under the paste field (F02.05, F02.06). */
    val textDanger: Color get() = active.textDanger
    /** `bg/sunken` — the code and output blocks in the tool detail sheet (F10.03). */
    val bgSunken: Color get() = active.bgSunken
    /** `icon/secondary` — the muted waveform while transcribing. */
    val iconSecondary: Color get() = active.iconSecondary
    /** The green connection dot in the top bar (fixed in the design, 8 dp). */
    val statusOk: Color get() = active.statusOk
    /** `chart/ocean` (Dark) — the first series: the donut's Atlas slice and the trend line (Figma F29, todo #98). */
    val chartOcean: Color get() = active.chartOcean
    /** `chart/teal` (Dark) — the second series: the donut's Orion slice. */
    val chartTeal: Color get() = active.chartTeal
    /** `chart/clay` (Dark) — the third series: the donut's Lyra slice. */
    val chartClay: Color get() = active.chartClay
    /** `chart/plum` (Dark) — the fourth series: the donut's Other slice. */
    val chartPlum: Color get() = active.chartPlum
}

/** Layout values the approved screens use (px in Figma = dp on Android). */
object KargaTokenSpace {
    val s8 = 8.dp
    val s12 = 12.dp
    val s20 = 20.dp
    val s24 = 24.dp
    /** Standard pill button height. */
    val buttonHeight = 52.dp
    /** `radius/full` = 999 in Figma. */
    const val RADIUS_FULL_PERCENT = 50
    /** Leading icon in a button. */
    val iconSize = 20.dp
    /** Hero app icon on onboarding screens. */
    val heroIcon = 96.dp
    /** Summary-card corner (`radius/lg`). */
    val radiusLg = 20.dp
    /** Text-field corner (`radius/md`). */
    val radiusMd = 14.dp
    /** Scanner viewfinder square. */
    val viewfinder = 248.dp
    /** Standard icon size (close, back). */
    val icon = 24.dp
    /** Small button height (dialog actions). */
    val buttonSmallHeight = 40.dp
}

/**
 * Roboto Flex (SIL OFL, res/font/roboto_flex.ttf). One variable file; each weight
 * is declared explicitly so Compose selects the face Figma names.
 */
val KargaFamily: FontFamily = FontFamily(
    Font(R.font.roboto_flex, weight = FontWeight.Normal),
    Font(R.font.roboto_flex, weight = FontWeight.Medium),
    Font(R.font.roboto_flex, weight = FontWeight.SemiBold),
)

/** Roboto Mono (SIL OFL, res/font/roboto_mono.ttf) for tool details and code. */
val KargaMono: FontFamily = FontFamily(Font(R.font.roboto_mono, weight = FontWeight.Normal))

/** The five Karga text styles from the library (Karga Label, Display, Callout, Body strong, Caption). Sizes and line heights are the Figma values. */
object KargaTokenType {
    val label = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp)
    val display = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 36.sp, letterSpacing = (-0.3).sp)
    val callout = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp)
    val bodyStrong = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp)
    val caption = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
    val headline = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp, letterSpacing = (-0.2).sp)
    val title = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = (-0.5).sp)
    val body = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp)
    val captionStrong = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
    val micro = TextStyle(fontFamily = KargaFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.4.sp)
    /** `Karga/Code` — tool details and paths. */
    val code = TextStyle(fontFamily = KargaMono, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 20.sp, letterSpacing = 0.sp)
}
