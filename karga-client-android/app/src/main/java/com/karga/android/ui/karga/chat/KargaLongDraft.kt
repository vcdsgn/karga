package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaTopBar

/** Copy from Figma Flow 31 (read a long reply) and Flow 33 (full-screen composer). */
internal object KargaLongDraftCopy {
    const val JUMP_TO_LATEST = "Jump to latest"
    const val EXPAND_DRAFT = "Expand draft"
    const val EDIT_DRAFT = "Edit draft"
    const val MESSAGE = "Message"
    const val SEND = "Send"
    const val BACK_TO_CHAT = "Back to chat"
    const val DICTATE = "Dictate"
}

/**
 * F33.01: the composer offers Expand draft once the draft wraps to this many lines. The inline field still edits it
 * and still sends it; the full-screen editor is for reading and changing it whole.
 */
internal const val EXPAND_DRAFT_AT_LINES = 3

internal fun offersExpandDraft(lineCount: Int): Boolean = lineCount >= EXPAND_DRAFT_AT_LINES

/**
 * The small outlined pill (Figma `Button`, secondary, small: 40 dp, `Karga/Label`), with an optional 18 dp leading
 * glyph. "Expand draft" (F33.01) and "Jump to latest" (F31.02).
 */
@Composable
internal fun KargaSmallPill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: Int? = null) {
    Row(
        modifier
            .height(40.dp)
            .clip(KargaShapes.pill)
            .background(KargaTokenColors.bgSurface, KargaShapes.pill)
            .border(1.dp, KargaTokenColors.borderDefault, KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            Image(painterResource(icon), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        }
        BasicText(label, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
    }
}

/** F31.02: shown while a reply runs and the reader is above its newest line. Tapping follows the reply again (F31.03). */
@Composable
internal fun KargaJumpToLatest(onClick: () -> Unit, modifier: Modifier = Modifier) {
    KargaSmallPill(
        label = KargaLongDraftCopy.JUMP_TO_LATEST,
        onClick = onClick,
        modifier = modifier,
        icon = R.drawable.karga_chat_arrow_down,
    )
}

/** F33.01 / F33.03: the "Draft actions" row above the composer, right-aligned with the chat's 16 dp gutter. */
@Composable
internal fun KargaExpandDraftRow(onExpand: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        KargaSmallPill(label = KargaLongDraftCopy.EXPAND_DRAFT, onClick = onExpand)
    }
}

/**
 * F33.02: the draft, full screen. Back (the arrow or the system gesture) returns to the chat with every edit kept and
 * nothing sent (F33.03); Send is the only way this screen sends. The field is the same draft the composer holds.
 */
@Composable
internal fun KargaDraftEditor(
    value: String,
    onValueChange: (String) -> Unit,
    canSend: Boolean,
    onSend: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** F33.04: with dictation on, the mic sits beside Send (V, 2026-11-27: "no way to use the mic in there"). */
    dictationOn: Boolean = false,
    onDictate: () -> Unit = {},
    /** F33.05: a take in progress replaces the actions with the recording bar; the keyboard steps aside. */
    voice: KargaVoiceState = KargaVoiceState.Idle,
    onVoiceCancel: () -> Unit = {},
    onVoiceFinish: () -> Unit = {},
    takeNotice: KargaTakeNotice? = null,
) {
    BackHandler(onBack = onBack)
    val focus = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val recording = voice != KargaVoiceState.Idle
    LaunchedEffect(recording) { if (recording) focusManager.clearFocus() }
    Column(
        modifier
            .fillMaxSize()
            .background(KargaTokenColors.canvas)
            .windowInsetsPadding(WindowInsets.systemBars)
            .imePadding(),
    ) {
        KargaTopBar(title = KargaLongDraftCopy.EDIT_DRAFT, onBack = onBack, backLabel = KargaLongDraftCopy.BACK_TO_CHAT)
        // "Draft editor": 16 dp around, 8 dp below; the field scrolls once the draft is taller than the screen
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicText(KargaLongDraftCopy.MESSAGE, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary),
                cursorBrush = SolidColor(KargaTokenColors.textPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 132.dp)
                    .clip(KargaShapes.md)
                    .background(KargaTokenColors.bgSurface, KargaShapes.md)
                    .border(1.dp, KargaTokenColors.borderSubtle, KargaShapes.md)
                    .padding(16.dp)
                    .focusRequester(focus)
                    .semantics { contentDescription = KargaLongDraftCopy.MESSAGE },
            )
        }
        if (recording) {
            // F33.05: the recording bar, as in the chat; the words join the draft when the take settles
            if (takeNotice != null) {
                KargaTakeNoticeBanner(takeNotice, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp))
            }
            Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp)) {
                KargaVoiceComposer(state = voice, onCancel = onVoiceCancel, onFinish = onVoiceFinish)
            }
        } else {
            // "Editor actions": the mic (F33.04) and Send, right-aligned, 16 dp in and 8 dp above and below
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dictationOn) KargaEditorMic(onClick = { focusManager.clearFocus(); onDictate() })
                KargaEditorSend(enabled = canSend, onClick = onSend)
            }
        }
    }
}

/** The editor's mic (Figma `Icon button`, Tonal, Large: 48 dp, `bg/surface`, a 24 dp `icon/primary` mic). */
@Composable
private fun KargaEditorMic(onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(KargaShapes.pill)
            .background(KargaTokenColors.bgSurface, KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = KargaLongDraftCopy.DICTATE },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(R.drawable.karga_chat_mic), null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
    }
}

/** The editor's Send (Figma `Button`, primary, 52 dp, 20 dp arrow + "Send" in `Karga/Body strong`). */
@Composable
private fun KargaEditorSend(enabled: Boolean, onClick: () -> Unit) {
    val alpha = if (enabled) 1f else 0.4f
    Row(
        Modifier
            .height(52.dp)
            .clip(KargaShapes.pill)
            .background(KargaTokenColors.bgInverse.copy(alpha = alpha), KargaShapes.pill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(painterResource(R.drawable.karga_chat_send), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textInverse))
        BasicText(KargaLongDraftCopy.SEND, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textInverse))
    }
}

/** F32.02 / F32.03: what the banner above the composer says about a take recorded through a lost connection. */
internal enum class KargaTakeNotice(val text: String, val glyph: Int) {
    /** F32.02: the stream to the server is gone; the mic keeps recording into the phone's copy. */
    StillRecording("Connection lost. Still recording on this phone.", R.drawable.karga_banner_wifi_off),
    /** F32.03: the take is being transcribed from the whole recording kept on the phone. */
    UsingSavedTake("Using the full recording from this phone.", R.drawable.karga_chat_background),
}

/** The take notice as the frame's neutral Banner: `bg/surface`, an 18 dp glyph in `text/secondary`, caption text. */
@Composable
internal fun KargaTakeNoticeBanner(notice: KargaTakeNotice, modifier: Modifier = Modifier) {
    KargaNoticeBanner(
        text = notice.text,
        action = null,
        onAction = {},
        modifier = modifier,
        glyphTint = KargaTokenColors.textSecondary,
        glyph = notice.glyph,
    )
}
