package com.karga.android.domain

/**
 * N11 — a tool card's lifecycle state (reference §7: every card needs
 * running, done, error, stopped). Desktop's softer notice/warning tones map
 * onto SUCCESS with their text kept on the card for the renderer.
 */
enum class ToolStatus {
    RUNNING,
    SUCCESS,
    ERROR,
    STOPPED,
}
