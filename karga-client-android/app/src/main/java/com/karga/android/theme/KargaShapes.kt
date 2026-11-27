package com.karga.android.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The approved Karga corner radii (Figma Foundations, Layout: radius/full, lg, md). This file is
 * the only place Karga declares corners, so the radius guard's allowlist covers exactly what this file
 * declares. Screens and kit components refer to them by name.
 */
object KargaShapes {
    /** `radius/full` — pill buttons, badges, icon buttons. Half the height at any size. */
    val pill = RoundedCornerShape(percent = 50)
    /** `radius/lg` — summary cards and dialogs (20 dp). */
    val lg = RoundedCornerShape(20.dp)
    /** `radius/md` — text fields (14 dp). */
    val md = RoundedCornerShape(14.dp)
    /** 10 dp: the drawer and search rows (Figma `Session row`, `Nav` items). */
    val sm = RoundedCornerShape(10.dp)
    /** 7.857 dp: the shared attachment master corner (Figma attachment preview), not a per-screen substitute (DG6 §26). */
    val attachmentTile = RoundedCornerShape(7.857.dp)
    /** The notice sheet's top corners (28 dp, as drawn on F03.02 and F04.03). */
    val sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    /** `radius/xl` — the composer (28 dp). */
    val xl = RoundedCornerShape(28.dp)
    /** `radius/xs` — tool-row lead tiles (6 dp). */
    val xs = RoundedCornerShape(6.dp)

    /**
     * The app icon tile's corner: 72 of the tile's 320 (Figma Brand, `Logo / App icon` 22:58). The one corner
     * that scales with its shape, so it takes the tile's side.
     */
    fun appIcon(side: Dp) = RoundedCornerShape(side * (72f / 320f))
}
