package com.karga.android.ui.karga.chat

/**
 * The largest file or photo staged for a prompt, in bytes (todo #128). A decision to confirm: 10 MB, chosen so a
 * single attachment does not stall the tailnet link. Larger files show as refused, and no bytes are read.
 */
internal const val ATTACH_LIMIT_BYTES = 10L * 1024 * 1024

/** A size for a tile, such as "512 B", "2 KB" or "2.5 MB". */
internal fun attachmentSizeLabel(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${bytes / 1024} KB"
    else -> "$bytes B"
}
