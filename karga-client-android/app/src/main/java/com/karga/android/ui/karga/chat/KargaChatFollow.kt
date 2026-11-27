package com.karga.android.ui.karga.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.ui.karga.kit.KargaMotion
import kotlinx.coroutines.launch

/**
 * Flow 31: the chat list follows a reply only while the reader is at its newest line (F31.01). The list is laid out
 * newest-at-bottom (`reverseLayout`), so item 0 is the newest turn and "at its newest line" is item 0 with no offset.
 */
@Stable
internal class KargaChatFollow(val list: LazyListState) {
    /** At the latest edge: new output scrolls into view as it arrives. */
    val atLatest: Boolean get() = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
}

/**
 * The list state for the chat, and the rule that keeps a reader's place (F31.02). A streaming reply is one list item
 * that grows at its bottom; with `reverseLayout` the list measures from the bottom, so while the reader is partway
 * up that item, every new line used to push the text they were reading upward. Each time the item they are reading
 * grows, the list scrolls by the same amount, and the text stays where it was. At the latest edge nothing is held:
 * the list follows the reply, as before.
 */
@Composable
internal fun rememberKargaChatFollow(): KargaChatFollow {
    val list = rememberLazyListState()
    val follow = remember(list) { KargaChatFollow(list) }
    LaunchedEffect(list) {
        var lastKey: Any? = null
        var lastSize = -1
        snapshotFlow {
            val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }
            ReadingAnchor(
                key = anchor?.key,
                size = anchor?.size ?: -1,
                insideNewest = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset > 0,
            )
        }.collect { anchor ->
            val grew = anchor.key == lastKey && lastSize >= 0 && anchor.size > lastSize
            // dispatchRawDelta, not scrollBy: scrollBy takes the list's scroll lock at default priority, and while the
            // reader's own fling holds it at user-input priority the call is cancelled, ending this effect for the
            // rest of the reply (seen on the S9: the place was held once, then the text drifted again)
            if (anchor.insideNewest && grew) list.dispatchRawDelta(placeHold(anchor.size - lastSize))
            lastKey = anchor.key
            lastSize = anchor.size
        }
    }
    return follow
}

private data class ReadingAnchor(val key: Any?, val size: Int, val insideNewest: Boolean)

/** How far to scroll so text above a growth of [grownPx] stays put: in a reversed list, forward is up. */
internal fun placeHold(grownPx: Int): Float = grownPx.toFloat()

/**
 * F31.02 → F31.03: "Jump to latest" while a reply runs and the reader is above its newest line; a tap scrolls to the
 * newest line and the list follows the reply again. Once the reply is complete (F31.04) it is not shown.
 */
@Composable
internal fun KargaJumpToLatestOverlay(follow: KargaChatFollow, replying: Boolean, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val above by remember(follow) { derivedStateOf { !follow.atLatest } }
    AnimatedVisibility(
        visible = replying && above,
        // the frame's pill sits 10 dp above the chat's bottom edge, centred
        modifier = modifier.padding(bottom = 10.dp),
        enter = fadeIn(KargaMotion.fade()),
        exit = fadeOut(KargaMotion.fade()),
    ) {
        KargaJumpToLatest(onClick = { scope.launch { follow.list.animateScrollToItem(0) } })
    }
}
