package com.karga.android.ui.karga.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.karga.kit.KargaIconButton
import com.karga.android.ui.karga.kit.KargaMotion
import com.karga.android.ui.karga.kit.kargaPress

/** The words of choosing several chats at once. */
internal object KargaSelectCopy {
    const val SELECT = "Select"
    const val SELECT_ALL = "Select all"
    const val CLEAR = "Clear"
    const val DONE = "Done"
    fun count(n: Int): String = if (n == 0) "Choose chats" else "$n selected"
    fun deleteTitle(n: Int): String = if (n == 1) "Delete this chat?" else "Delete $n chats?"
    fun deleteBody(n: Int, server: String): String =
        if (n == 1) "It’s removed from $server for good." else "They’re removed from $server for good."
    fun deleting(done: Int, of: Int): String = if (of == 1) "Deleting…" else "Deleting ${done + 1} of $of…"
    fun pinning(pin: Boolean): String = if (pin) "Pinning…" else "Unpinning…"

    private fun chats(n: Int) = if (n == 1) "1 chat" else "$n chats"

    /** How a delete of several ended, in one line: what went, then what stayed and why. */
    fun deleted(result: KargaBulkResult): String {
        val went = if (result.done > 0) "${chats(result.done)} deleted" else null
        val stayed = when {
            result.lost > 0 -> "Lost the connection. ${chats(result.lost)} not deleted."
            result.busy > 0 && result.refused == 0 -> "${chats(result.busy)} still replying. Stop the reply first."
            result.busy + result.refused > 0 -> "Couldn’t delete ${chats(result.busy + result.refused)}."
            else -> null
        }
        return listOfNotNull(went, stayed).joinToString(". ").ifEmpty { "Nothing deleted" }
    }

    fun pinned(pin: Boolean, result: KargaBulkResult): String {
        val went = if (result.done > 0) "${chats(result.done)} ${if (pin) "pinned" else "unpinned"}" else null
        val left = result.busy + result.refused + result.lost
        return listOfNotNull(went, if (left > 0) "Couldn’t ${if (pin) "pin" else "unpin"} ${chats(left)}." else null).joinToString(". ").ifEmpty { "Nothing changed" }
    }
}

/** What became of the chats a bulk action was asked for. [lost] were not tried, or not confirmed: the connection went. */
internal data class KargaBulkResult(val done: Int = 0, val busy: Int = 0, val refused: Int = 0, val lost: Int = 0)

/**
 * Deletes [ids] one after another, as Hermes deletes a chat (there is no call for several). Each chat confirmed is
 * told to [onDeleted] at once, so its row goes as it goes on the server. A chat that is replying, or that Hermes
 * refuses, is passed over; the first answer that does not come ends the run, for the rest would wait on it as well.
 */
internal suspend fun deleteChats(
    ids: List<String>,
    delete: suspend (String) -> ChatDeleteResult,
    onProgress: (done: Int, of: Int) -> Unit = { _, _ -> },
    onDeleted: (String) -> Unit,
): KargaBulkResult {
    var result = KargaBulkResult()
    ids.forEachIndexed { index, id ->
        onProgress(index, ids.size)
        when (delete(id)) {
            ChatDeleteResult.Deleted -> {
                onDeleted(id)
                result = result.copy(done = result.done + 1)
            }
            ChatDeleteResult.Busy -> result = result.copy(busy = result.busy + 1)
            ChatDeleteResult.Rejected -> result = result.copy(refused = result.refused + 1)
            ChatDeleteResult.Unconfirmed -> return result.copy(lost = ids.size - index)
        }
    }
    return result
}

/** Pins (or unpins) [chats] one after another; a chat that is there already is not written again. */
internal suspend fun pinChats(
    chats: List<ChatSummary>,
    pin: Boolean,
    write: suspend (ChatSummary) -> ChatPinResult,
    onPinned: (String, ChatPinState) -> Unit,
): KargaBulkResult {
    var result = KargaBulkResult()
    val left = chats.filter { (it.pin?.pinned == true) != pin }
    left.forEachIndexed { index, chat ->
        when (val answer = write(chat)) {
            is ChatPinResult.Confirmed -> {
                onPinned(chat.id, answer.state)
                result = result.copy(done = result.done + 1)
            }
            ChatPinResult.Rejected, ChatPinResult.Unavailable -> result = result.copy(refused = result.refused + 1)
            ChatPinResult.Unconfirmed -> return result.copy(lost = left.size - index)
        }
    }
    return result
}

/**
 * Which rows of a list are chosen (chats, automations): null [ids] is the ordinary list. Choosing starts from
 * "Select" over the list or from a row's own actions, and ends with Done, Back, or the action that was chosen for.
 */
internal class KargaSelection {
    var ids by mutableStateOf<Set<String>?>(null)
        private set

    val on: Boolean get() = ids != null

    fun start(first: String? = null) {
        ids = setOfNotNull(first)
    }

    fun end() {
        ids = null
    }

    fun toggle(id: String) {
        val now = ids ?: return
        ids = if (id in now) now - id else now + id
    }

    /** All of [group], or none of it when all of it is chosen already. */
    fun toggleAll(group: Collection<String>) {
        val now = ids ?: return
        ids = if (now.containsAll(group)) now - group.toSet() else now + group
    }

    /** The chosen among the rows [listed]: one that has left the list (deleted elsewhere) is not chosen any more. */
    fun among(listed: List<String>): Set<String>? = ids?.let { now -> listed.filterTo(HashSet()) { it in now } }
}

/** The round mark of a row that can be chosen: a ring, filled with a check when it is. */
@Composable
internal fun KargaCheckMark(checked: Boolean, modifier: Modifier = Modifier) {
    val fill by animateColorAsState(if (checked) KargaTokenColors.bgInverse else KargaTokenColors.bgInverse.copy(alpha = 0f), KargaMotion.fade(), label = "karga-check-fill")
    val scale by animateFloatAsState(if (checked) 1f else 0.5f, KargaMotion.press(), label = "karga-check")
    Box(
        modifier
            .size(22.dp)
            .background(fill, CircleShape)
            .border(1.5.dp, if (checked) fill else KargaTokenColors.borderStrong, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painterResource(R.drawable.karga_chat_check), null,
            Modifier.size(14.dp).graphicsLayer { scaleX = scale; scaleY = scale; alpha = ((scale - 0.5f) * 2f).coerceIn(0f, 1f) },
            colorFilter = ColorFilter.tint(KargaTokenColors.textInverse),
        )
    }
}

/** A short text action at the end of a line: "Select" over a list, "Select all" on a group's label. */
@Composable
internal fun KargaTextAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val press = remember { MutableInteractionSource() }
    Box(
        modifier
            .heightIn(min = 32.dp)
            .kargaPress(press)
            .clip(KargaShapes.pill)
            .clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

/** What stands over the list while rows are being chosen: the way out, and how many are chosen. */
@Composable
internal fun KargaSelectionHeader(title: String, onDone: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        KargaIconButton(R.drawable.karga_icon_close, KargaSelectCopy.DONE, onDone)
        BasicText(
            title,
            Modifier.weight(1f).padding(start = 4.dp).semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            },
            style = KargaTokenType.headline.copy(color = KargaTokenColors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One thing to do with the rows chosen. */
internal class KargaSelectionAction(val icon: Int, val label: String, val danger: Boolean = false, val onClick: () -> Unit)

/** What can be done with the rows chosen, at the foot of the list. Dimmed until there is one. */
@Composable
internal fun KargaSelectionActions(enabled: Boolean, actions: List<KargaSelectionAction>, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(KargaShapes.md).background(KargaTokenColors.bgSurface, KargaShapes.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        actions.forEach { SelectionAction(it.icon, it.label, enabled, it.danger, it.onClick) }
    }
}

/** What can be done with the chats chosen. */
internal fun chatActions(unpin: Boolean, onPin: () -> Unit, onDelete: () -> Unit): List<KargaSelectionAction> = listOf(
    KargaSelectionAction(R.drawable.karga_chat_pin, if (unpin) KargaChatsCopy.UNPIN else KargaChatsCopy.PIN, onClick = onPin),
    KargaSelectionAction(R.drawable.karga_chat_delete, KargaChatsCopy.DELETE, danger = true, onClick = onDelete),
)

@Composable
private fun RowScope.SelectionAction(icon: Int, label: String, enabled: Boolean, danger: Boolean, onClick: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    val color = when {
        !enabled -> KargaTokenColors.textMuted
        danger -> KargaTokenColors.textDanger
        else -> KargaTokenColors.textPrimary
    }
    Row(
        Modifier
            .weight(1f)
            .height(56.dp)
            .kargaPress(press)
            .clickable(interactionSource = press, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Image(painterResource(icon), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(color))
        Spacer(Modifier.width(8.dp))
        BasicText(label, style = KargaTokenType.label.copy(color = color))
    }
}
