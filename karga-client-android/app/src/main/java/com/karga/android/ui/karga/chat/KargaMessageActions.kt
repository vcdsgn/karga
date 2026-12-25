package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.kit.KargaCanvas
import com.karga.android.ui.karga.kit.KargaTopBar
import java.util.UUID

/**
 * BL-21: Branch from here for the chat on screen. One write is under way at a time: a second tap while one is, on the
 * same reply or another, changes nothing. Each reply's attempt is known to the port by a key, which it keeps for a
 * repeat of a write whose answer was lost and drops once it is answered.
 */
internal class ReplyBranches(private val chat: TypedChatController) {
    private var underWay = false
    private val keys = HashMap<Long, String>()

    /**
     * Copies the chat up to [turn]'s reply into a new chat. [askedFor] is the stored id of the chat the tap was made in:
     * when the answer comes, another chat can be on screen (a tapped notice, the drawer), and the child is not opened
     * over it, only said of. [open] opens the child; [say] raises a line over the chat.
     */
    suspend fun branch(turn: TypedChatTurn, askedFor: String?, open: (String) -> Unit, say: (String) -> Unit) {
        val row = turn.replyRow ?: return
        if (underWay) return
        underWay = true
        try {
            say(KargaChatsCopy.BRANCH_PENDING)
            val result = chat.branchAt(row, keys.getOrPut(row) { UUID.randomUUID().toString() })
            if (result !is ChatBranchResult.Unconfirmed) keys.remove(row)
            when (result) {
                is ChatBranchResult.Created ->
                    if (chat.shownChat() == askedFor) {
                        open(result.storedId)
                        say(KargaAgentCopy.BRANCHED)
                    } else {
                        say(KargaChatCopy.BRANCHED_ELSEWHERE)
                    }
                ChatBranchResult.Unsupported -> say(KargaChatsCopy.BRANCH_UNSUPPORTED)
                ChatBranchResult.Rejected -> say(KargaChatsCopy.BRANCH_REJECTED)
                ChatBranchResult.Unconfirmed -> say(KargaChatsCopy.BRANCH_UNCONFIRMED)
            }
        } finally {
            underWay = false
        }
    }
}

/**
 * BL-21 (F10.04): Select text, a page over the chat: one reply as it reads, plain, in one selection, scrolling, in the
 * reading column (K72). Back closes it alone; the chat stays under it as it was.
 */
@Composable
internal fun KargaSelectTextPage(text: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaAgentCopy.SELECT_TEXT, onBack = onBack)
        // the reading column: one column of that width, centred, on a window wider than it
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            SelectionContainer {
                Column(Modifier.widthIn(max = KargaCanvas.READING).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    BasicText(text, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
                }
            }
        }
    }
}
