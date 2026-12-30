package com.karga.android.ui.karga.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaSpinner

/** Copy for attachments (Figma F19.01–F19.06). Quoted strings are verbatim from the frames. */
internal object KargaAttachCopy {
    const val ADD_TO_MESSAGE = "Add to message"
    const val CAMERA = "Camera"
    const val PHOTOS = "Photos"
    const val FILES = "Files"
    const val REMOVE = "Remove attachment"
    /** DG6 §26: an unknown percentage reads as plain uploading, with an indeterminate indicator. */
    fun uploading(percent: Int?): String = if (percent == null) "Uploading" else "Uploading · $percent%"
    fun tooLarge(size: String, limit: String): String = "Too big · $size, the limit is $limit"
    /** BL-20: a file refused whose size nothing declared; the stream did not end at the limit. */
    fun moreThanLimit(limit: String): String = "Too big · over $limit"
}

/** Whether an attachment is a picture (a photo placeholder tile) or a file (an accent file tile). */
enum class KargaAttachKind { Image, File }

/**
 * Where an attachment is in its upload: sending progress (F19.03), ready to send (F19.04), or refused with the reason
 * (F19.06). A sent attachment is shown in the turn, not in the composer strip (F19.05).
 */
sealed interface KargaAttachState {
    /** [percent] is null while the progress is unknown (DG6 §26). */
    data class Uploading(val percent: Int?) : KargaAttachState
    data object Ready : KargaAttachState
    data class Failed(val reason: String) : KargaAttachState
}

/**
 * One attachment on a draft or in a sent turn: its name, its size, its kind, and its upload state.
 *
 * [preview] is a small copy of a picture (see [picturePreview]) that the tiles draw in place of the photo
 * placeholder: null for a file, and until the copy is made.
 */
data class KargaAttachment(
    val name: String,
    val size: String,
    val kind: KargaAttachKind,
    val state: KargaAttachState,
    val preview: ByteArray? = null,
)

/**
 * One attachment in the composer strip (Figma `Preview`, 44 dp): a tile, the name, and its status line. An upload shows
 * a progress ring over the tile; a refused file says why. The remove control is always reachable.
 */
@Composable
fun KargaAttachmentStrip(attachment: KargaAttachment, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AttachmentTile(attachment)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(attachment.name, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            // karga-dev #24 (Flow 44, W8, F44.08): a failed line has a second line to wrap to, so the whole sentence shows
            BasicText(statusLine(attachment), style = KargaTokenType.caption.copy(color = statusColor(attachment.state)), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Box(
            Modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClick = onRemove)
                .semantics { contentDescription = KargaAttachCopy.REMOVE },
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.karga_icon_x), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        }
    }
}

/** The attach menu (Figma F19.02, `List sheet`): Camera, Photos, and Files. */
@Composable
fun KargaAttachSheet(onCamera: () -> Unit, onPhotos: () -> Unit, onFiles: () -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    KargaListSheet(
        title = KargaAttachCopy.ADD_TO_MESSAGE,
        rows = listOf(
            KargaSheetRow(R.drawable.karga_sheet_row_camera, KargaAttachCopy.CAMERA, onClick = onCamera),
            KargaSheetRow(R.drawable.karga_sheet_row_photos, KargaAttachCopy.PHOTOS, onClick = onPhotos),
            KargaSheetRow(R.drawable.karga_sheet_row_files, KargaAttachCopy.FILES, onClick = onFiles),
        ),
        onClose = onClose,
        modifier = modifier,
    )
}

/** Test handle for the pill of a sent attachment. */
internal const val SENT_ATTACHMENT_TAG = "karga-sent-attachment"

/**
 * The attachment in a sent turn (Figma F19.05 `Attachment`): a pill on the user's side, flush right like the bubble
 * and drawn above it. The tile is the picture itself when the phone still holds a copy of it; a file keeps its glyph.
 *
 * The frame also carries the component's `×`. That is the remove control of a staged attachment (F19.04); a sent
 * attachment cannot be taken back, so it is not drawn here.
 */
@Composable
fun KargaSentAttachment(attachment: KargaAttachment, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .testTag(SENT_ATTACHMENT_TAG)
                // the frame's stroke sits outside its 6 dp padding; a border draws inside the bounds, so the
                // padding carries both
                .border(1.dp, KargaTokenColors.borderDefault, KargaShapes.md)
                .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.md)
                .padding(7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AttachmentTile(attachment)
            // a long name is cut, so the pill stays a pill and does not stretch across the turn
            Column(Modifier.widthIn(max = 200.dp)) {
                BasicText(attachment.name, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                // a picture this phone kept no copy of (another device sent it) has its name and no size to show
                if (attachment.size.isNotEmpty()) {
                    BasicText(attachment.size, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), maxLines = 1)
                }
            }
        }
    }
}

/**
 * The 44 dp tile: a photo placeholder on a sunken fill, or a file glyph on the accent fill. A refused tile is accent
 * too. A picture the phone holds a copy of fills the tile, cropped square, with the upload ring over a scrim.
 */
@Composable
private fun AttachmentTile(attachment: KargaAttachment) {
    val picture = attachment.preview?.takeIf { attachment.kind == KargaAttachKind.Image }
    // the copy stays the same array through every state change, so this decodes once per attachment
    val thumbnail = remember(picture) { picture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }
    val fill = if (attachment.kind == KargaAttachKind.File) KargaTokenColors.bgAccentSoft else KargaTokenColors.bgPressed
    Box(
        Modifier.size(44.dp).clip(KargaShapes.attachmentTile).background(fill, KargaShapes.attachmentTile),
        contentAlignment = Alignment.Center,
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else if (attachment.kind == KargaAttachKind.File) {
            Image(painterResource(R.drawable.karga_chat_file), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconAccent))
        } else {
            Image(painterResource(R.drawable.karga_chat_photo), null, Modifier.size(19.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        }
        val state = attachment.state
        if (thumbnail != null && state is KargaAttachState.Uploading) {
            // the ring must read over any photo
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
        }
        if (state is KargaAttachState.Uploading && state.percent == null) {
            KargaSpinner(size = 20.dp)
        } else if (state is KargaAttachState.Uploading) {
            Canvas(Modifier.size(20.dp)) {
                val stroke = 2.dp.toPx()
                drawArc(
                    color = KargaTokenColors.spinnerTrack,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(width = stroke),
                )
                drawArc(
                    color = KargaTokenColors.textPrimary,
                    startAngle = -90f,
                    sweepAngle = 360f * (state.percent ?: 0) / 100f,
                    useCenter = false,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(width = stroke),
                )
            }
        }
    }
}

private fun statusLine(attachment: KargaAttachment): String = when (val state = attachment.state) {
    is KargaAttachState.Uploading -> KargaAttachCopy.uploading(state.percent)
    KargaAttachState.Ready -> attachment.size
    is KargaAttachState.Failed -> state.reason
}

private fun statusColor(state: KargaAttachState): Color = when (state) {
    is KargaAttachState.Failed -> KargaTokenColors.textDanger
    else -> KargaTokenColors.textSecondary
}
