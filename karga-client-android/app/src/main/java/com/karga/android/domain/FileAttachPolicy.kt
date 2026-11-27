package com.karga.android.domain

/**
 * N15 — pure rules for sending any file, mirroring how Hermes Desktop
 * uploads on a remote gateway (apps/desktop use-prompt-actions):
 * `file.attach` with a base64 `data_url`, then the returned `@file:` ref
 * is placed in the prompt text ABOVE the visible text.
 *
 * Everything here is JVM-testable with no Android imports.
 */
object FileAttachPolicy {
    /**
     * The app-side size cap for one staged file, in raw bytes. The wire is
     * bytes-capable (`file.attach` `data_url`), but the ride is one
     * JSON-RPC frame through the sidecar's WebSocket proxy, whose message
     * cap is 16 MiB (sidecar proxy.rs MAX_MESSAGE_BYTES; the dashboard
     * itself accepts 384 MiB frames — hermes_cli web_server.py
     * _DESKTOP_ATTACHMENT_WS_MAX_BYTES — and Desktop reads up to 256 MiB).
     * Base64 inflates 3→4, so 10 MiB raw ≈ 13.4 MiB framed, safely under
     * the proxy while leaving room for the JSON wrapper.
     */
    const val MAX_UPLOAD_BYTES: Long = 10L * 1024 * 1024

    /** `data:<mime>;base64,<b64>` — the server's decoder wants the base64 marker. */
    fun dataUrl(
        mime: String,
        base64: String,
    ): String = "data:${mime.ifBlank { "application/octet-stream" }};base64,$base64"

    /**
     * The prompt text for a turn with files: every `@file:` ref on its own
     * line, then a blank line, then the visible text (Desktop's
     * buildContextText: `[contextRefs, visibleText].join('\\n\\n')`). A
     * file-only turn submits the refs alone; the caller falls back to the
     * image-only prompt only when this is blank (images have no ref text).
     */
    fun promptText(
        refs: List<String>,
        text: String,
    ): String =
        listOf(refs.filter { it.isNotBlank() }.joinToString("\n"), text.trim())
            .filter { it.isNotBlank() }
            .joinToString("\n\n")

    /** "1.2 MB" style for chips and the 6.2 card — same shape as AgentMedia's humanBytes. */
    fun formatBytes(bytes: Long): String =
        when {
            bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
            bytes >= 1_000 -> "%.0f KB".format(bytes / 1_000.0)
            else -> "$bytes B"
        }

    /**
     * A display name safe as one store path segment — mirrors the gateway's
     * `_sanitize_attachment_name`: `Path(name).name` FIRST (directories
     * drop), control characters collapse, no leading/trailing dots; falls
     * back to "file".
     */
    fun safeName(name: String?): String {
        val base =
            (name ?: "")
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("\\p{Cntrl}"), "_")
                .trim()
                .trim('.')
        return base.ifBlank { "file" }
    }
}
