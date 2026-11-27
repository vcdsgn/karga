package com.karga.android.ui.karga.chat

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.karga.android.BuildConfig
import com.karga.android.R
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaDelivery.MediaEntry
import com.karga.android.domain.MediaKind
import com.karga.android.domain.MediaKindDispatch
import com.karga.android.domain.MediaLog
import com.karga.android.domain.MediaTags
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaSpinner
import com.karga.android.ui.karga.kit.kargaPopIn
import com.karga.android.ui.karga.kit.kargaPress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Copy for a file Hermes sends (`MEDIA:` tags). Plain words; the action names what a tap does. */
internal object KargaFileCopy {
    const val DOWNLOAD = "Download"
    const val INSTALL = "Install"
    const val OPEN = "Open"
    /** K57: the play build's action for an APK, a file like any other there. */
    const val SAVE = "Save"
    const val RETRY = "Retry"
    const val CHECKING = "Checking…"
    const val READY_INSTALL = "Downloaded · ready to install"
    const val READY_OPEN = "Downloaded"
    /** K57: the status line after the user saved a copy through Android's dialog. */
    const val SAVED = "Saved"
    const val NOT_THIS_CHAT = "Not available in this chat"
    const val FAILED = "Couldn't download"
    fun downloading(percent: Int): String = "Downloading $percent%"

    fun size(bytes: Long): String = when {
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.0f KB".format(bytes / 1_000.0)
        else -> "$bytes B"
    }

    fun kindLabel(kind: MediaKind): String = when (kind) {
        MediaKind.APK -> "Android app"
        MediaKind.IMAGE -> "Image"
        MediaKind.AUDIO -> "Audio"
        MediaKind.VIDEO -> "Video"
        MediaKind.DOCUMENT -> "File"
    }

    fun percent(bytes: Long, total: Long): Int = if (total <= 0) 0 else ((bytes * 100) / total).toInt().coerceIn(0, 100)
}

/** The files a reply sends, as Karga cards under it (the sent-attachment look, Figma F19.05). */
@Composable
internal fun KargaReplyFiles(text: String, sessionId: String, media: MediaDelivery, scope: CoroutineScope) {
    val paths = remember(text) { MediaTags.values(text) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        paths.forEach { path -> KargaFileCard(sessionId, path, media, scope) }
    }
}

/**
 * One received file: the accent tile (with a progress ring while it downloads), the name, a status line, and one
 * action. Downloads run in [scope], the app's, so scrolling the card away never stalls them.
 */
@Composable
internal fun KargaFileCard(sessionId: String, path: String, media: MediaDelivery, scope: CoroutineScope) {
    val context = LocalContext.current
    LaunchedEffect(sessionId, path) { scope.launch { media.onVisible(sessionId, path) } }
    val entries by media.entries.collectAsState()
    val entry = entries[MediaDelivery.Key(sessionId, path)]
    val kind = remember(path) { MediaKindDispatch.of(path) }
    val claim = when (entry) {
        is MediaEntry.Ready -> entry.claim
        is MediaEntry.Downloading -> entry.claim
        is MediaEntry.Loaded -> entry.claim
        else -> null
    }
    val name = claim?.name ?: MediaTags.label(path)
    val load = { scope.launch { media.onLoad(sessionId, path) }; Unit }
    // K57: where the build may not install APKs, an APK is saved like any other file, through Android's own save
    // dialog (as a chat export is, K34). The file is held only until the user picks a destination.
    val installApks = BuildConfig.INSTALL_DELIVERED_APKS
    var toSave by remember(path) { mutableStateOf<File?>(null) }
    var saved by remember(path) { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(KargaFileSave.APK_MIME)) { uri ->
        val file = toSave
        toSave = null
        when {
            uri == null || file == null -> MediaLog.outcome(MediaLog.KIND_SAVE, "save-cancelled")
            else -> scope.launch {
                val written = try {
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                        stream?.use { KargaFileSave.write(file, it) } ?: false
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    false
                }
                MediaLog.outcome(MediaLog.KIND_SAVE, if (written) "save-written" else "save-failed")
                if (written) saved = true
            }
        }
    }
    val open: (File) -> Unit = { file ->
        if (kind == MediaKind.APK && !installApks) {
            toSave = file
            MediaLog.outcome(MediaLog.KIND_SAVE, "save-launched")
            save.launch(name)
        } else runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            if (kind == MediaKind.APK) {
                com.karga.android.ui.attach.ApkInstall.launch(context, uri)
            } else {
                val mime = claim?.mime?.takeIf { it.isNotBlank() } ?: "*/*"
                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }
    }
    val status: String
    val action: String?
    val onAction: (() -> Unit)?
    var progress: Float? = null
    when (entry) {
        null, MediaEntry.Claiming -> { status = KargaFileCopy.CHECKING; action = null; onAction = null }
        is MediaEntry.Ready -> {
            status = "${KargaFileCopy.size(entry.claim.size)} · ${KargaFileCopy.kindLabel(kind)}"
            action = KargaFileCopy.DOWNLOAD; onAction = load
        }
        is MediaEntry.Downloading -> {
            val pct = KargaFileCopy.percent(entry.bytes, entry.claim.size)
            progress = pct / 100f
            status = KargaFileCopy.downloading(pct); action = null; onAction = null
        }
        is MediaEntry.Loaded -> {
            val (line, act) = KargaFileSave.loaded(kind, entry.claim.size, installApks)
            status = if (saved) KargaFileCopy.SAVED else line
            action = act
            onAction = { open(entry.file) }
        }
        is MediaEntry.Failed -> {
            status = if (entry.retryable) KargaFileCopy.FAILED else KargaFileCopy.NOT_THIS_CHAT
            action = if (entry.retryable) KargaFileCopy.RETRY else null
            onAction = if (entry.retryable) load else null
        }
        is MediaEntry.Unavailable -> { status = entry.reason; action = null; onAction = null }
    }
    val press = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .kargaPopIn(0.96f)
            .kargaPress(press)
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .then(if (onAction != null) Modifier.clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onAction) else Modifier)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(44.dp).clip(KargaShapes.attachmentTile).background(KargaTokenColors.bgAccentSoft, KargaShapes.attachmentTile),
            contentAlignment = Alignment.Center,
        ) {
            when {
                progress != null -> ProgressRing(progress)
                entry == null || entry == MediaEntry.Claiming -> KargaSpinner(size = 18.dp)
                else -> Image(painterResource(R.drawable.karga_chat_file), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconAccent))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(name, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(status, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (action != null) {
            Box(
                Modifier.clip(KargaShapes.pill).background(KargaTokenColors.bgInverse, KargaShapes.pill).padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(action, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textInverse))
            }
        }
    }
}

@Composable
private fun ProgressRing(fraction: Float) {
    val track = KargaTokenColors.spinnerTrack
    val ink = KargaTokenColors.iconAccent
    Canvas(Modifier.size(22.dp)) {
        val stroke = 2.5.dp.toPx()
        val box = Size(size.width - stroke, size.height - stroke)
        val at = Offset(stroke / 2, stroke / 2)
        drawArc(track, 0f, 360f, false, at, box, style = Stroke(stroke))
        drawArc(ink, -90f, 360f * fraction, false, at, box, style = Stroke(stroke, cap = StrokeCap.Round))
    }
}
