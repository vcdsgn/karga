package com.karga.android.theme

import androidx.compose.ui.graphics.Color

/**
 * The app icon tile's fixed colours (Figma Brand, `Logo / App icon` 22:58). They are brand constants, not
 * theme roles: the tile is pure ink or pure paper, and the theme only decides which of the two is shown.
 * The launcher and the Play Store icon always show the paper one. They live here because the Paper guard
 * allows a colour literal in the theme alone.
 */
object KargaBrandColors {
    /** Dark: the tile. */
    val tileInk: Color = Color(0xFF000000)

    /** Dark: the border, white at 16%. */
    val tileInkBorder: Color = Color(0x29FFFFFF)

    /** Dark: a lift toward the bottom edge, transparent to white at 12%. */
    val tileInkLift: Color = Color(0x1FFFFFFF)

    /** Light: the tile. */
    val tilePaper: Color = Color(0xFFFFFFFF)

    /** Light: the border, `gray/150`. */
    val tilePaperBorder: Color = Color(0xFFE3E3E3)
}
