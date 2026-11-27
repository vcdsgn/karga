package com.karga.android.domain

/**
 * What the user attached in the composer, held until the message is sent.
 * [Kind.IMAGE] (photos, N-photo lane): [bytes] are already downscaled/
 * compressed for vision (see ui/conversation/AttachmentLoader).
 * [Kind.FILE] (N15, any file): [bytes] are the raw file, [name] keeps the
 * display name + extension, [mime] comes from the picker (the gateway
 * sniffs nothing for files — the data URL carries it as a hint). Identity
 * is the [id]: the bytes never take part in equality, so state diffs stay
 * cheap.
 */
class ComposerAttachment(
    val id: String,
    val name: String,
    val bytes: ByteArray,
    val mime: String = "image/jpeg",
    val kind: Kind = Kind.IMAGE,
) {
    /** N15: photo (vision queue) vs any file (file.attach staging). */
    enum class Kind { IMAGE, FILE }

    override fun equals(other: Any?): Boolean = other is ComposerAttachment && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "ComposerAttachment($id, $name, ${bytes.size}B, $kind)"
}
