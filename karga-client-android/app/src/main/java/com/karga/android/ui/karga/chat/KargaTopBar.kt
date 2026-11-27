package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.karga.kit.KARGA_NOT_SHARED

/** Copy for the chat top bar's status line, beside the status dot (Figma `Top bar`). Decision to confirm: the words. */
internal object KargaTopBarCopy {
    const val ONLINE = "Online"
    const val CONNECTING = "Connecting\u2026"
    const val RECONNECTING = "Reconnecting\u2026"
    const val UNREACHABLE = "Unreachable"
}

/** The status line for a connection state. */
internal fun topBarStatusLabel(connection: ConnectionNote): String = when (connection) {
    ConnectionNote.Online -> KargaTopBarCopy.ONLINE
    ConnectionNote.Connecting -> KargaTopBarCopy.CONNECTING
    ConnectionNote.Reconnecting -> KargaTopBarCopy.RECONNECTING
    ConnectionNote.Unreachable -> KargaTopBarCopy.UNREACHABLE
}

/**
 * The title: the model this chat reports, else the model Hermes is set to use, else "Not shared".
 * A blank value counts as unknown; nothing is guessed.
 */
/** "glm-5.3 • High": the model with the chat's reasoning effort when the server reported one (V, 2026-11-25). */
internal fun topBarModelLabel(chatModel: String?, configuredModel: String?, effort: String?): String {
    val model = topBarModelLabel(chatModel, configuredModel)
    val level = effort?.trim()?.takeIf { it.isNotEmpty() && model != KARGA_NOT_SHARED } ?: return model
    return "$model • ${level.replaceFirstChar { it.uppercase() }}"
}

internal fun topBarModelLabel(chatModel: String?, configuredModel: String?): String =
    chatModel?.takeIf { it.isNotBlank() }
        ?: configuredModel?.takeIf { it.isNotBlank() }
        ?: KARGA_NOT_SHARED
