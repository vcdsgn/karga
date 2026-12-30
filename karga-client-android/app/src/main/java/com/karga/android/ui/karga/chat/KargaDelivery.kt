package com.karga.android.ui.karga.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.DeliveryTarget
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader

/** The words of where an automation reports to. */
internal object KargaDeliveryCopy {
    const val TITLE = "Where should it report?"
    fun severalTitle(n: Int): String = "Where should these $n report?"
    const val SUBTITLE = "Pick as many as you like."
    const val HERE = "This app"
    fun hereDetail(bot: String): String = "In $bot’s own chat, with a notification"
    const val ORIGIN = "Where it was set up"
    const val ORIGIN_DETAIL = "The chat you made it in"
    const val EVERYWHERE = "Every channel"
    const val NOWHERE = "Nowhere"
    const val NOWHERE_NOTE = "Nothing picked: it still runs, and Hermes keeps the result on the server."
    const val A_CHAT = "The chat it uses now"
    const val HOME = "Your home chat there"
    const val SAVE = "Save"
}

/** Hermes' own word for "keep it on the server" (`cron/jobs.py`). */
internal const val LOCAL_DELIVER = "local"
private const val ORIGIN_DELIVER = "origin"
private const val ALL_DELIVER = "all"

internal fun deliveryTokens(deliver: String?): List<String> =
    deliver.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

/** One place of a `deliver` list in words. A platform the server has no name for is its own id, capitalised. */
private fun placeName(token: String, targets: List<DeliveryTarget>): String {
    val head = token.substringBefore(':')
    return when (head.lowercase()) {
        BOT_CHAT_DELIVER -> token.substringAfter(':', "").trim().let { if (it.isEmpty()) KargaDeliveryCopy.HERE else "$it in this app" }
        ORIGIN_DELIVER -> KargaDeliveryCopy.ORIGIN
        ALL_DELIVER -> KargaDeliveryCopy.EVERYWHERE
        else -> targets.firstOrNull { it.id.equals(head, ignoreCase = true) }?.name ?: head.replaceFirstChar { it.uppercase() }
    }
}

/** What "Reports to" says for a job's `deliver`: "This app", "Telegram", "This app and Telegram", "Nowhere". */
internal fun deliversToLabel(deliver: String?, targets: List<DeliveryTarget> = emptyList()): String {
    val places = deliveryTokens(deliver).filterNot { it.equals(LOCAL_DELIVER, ignoreCase = true) }
    if (places.isEmpty()) return KargaDeliveryCopy.NOWHERE
    return joined(places.map { placeName(it, targets) }.distinct())
}

/** Whether a job's results reach this app: the chat of its bot is one of the places. */
internal fun reportsHere(deliver: String?): Boolean =
    deliveryTokens(deliver).any { it.equals(BOT_CHAT_DELIVER, ignoreCase = true) }

/** One place to pick in the sheet; [token] is what it stands for in Hermes' `deliver`. */
internal data class DeliveryChoice(val token: String, val title: String, val detail: String?)

/**
 * The places to pick from: this app first, then where the job reports now, each kept exactly as Hermes stores it (a
 * chosen chat or a thread is not Karga's to rewrite), then every other channel the server has set up.
 */
internal fun deliveryChoices(deliver: String?, targets: List<DeliveryTarget>, bot: String): List<DeliveryChoice> {
    val now = deliveryTokens(deliver).filterNot { it.equals(LOCAL_DELIVER, ignoreCase = true) || it.equals(BOT_CHAT_DELIVER, ignoreCase = true) }
    val taken = now.map { it.substringBefore(':').lowercase() }.toSet()
    return listOf(DeliveryChoice(BOT_CHAT_DELIVER, KargaDeliveryCopy.HERE, KargaDeliveryCopy.hereDetail(bot))) +
        now.map { token ->
            val detail = when {
                token.equals(ORIGIN_DELIVER, ignoreCase = true) -> KargaDeliveryCopy.ORIGIN_DETAIL
                ':' in token && !token.startsWith("$BOT_CHAT_DELIVER:", ignoreCase = true) -> KargaDeliveryCopy.A_CHAT
                else -> null
            }
            DeliveryChoice(token, placeName(token, targets), detail)
        } +
        targets.filter { it.ready && !it.id.equals(LOCAL_DELIVER, ignoreCase = true) && it.id.lowercase() !in taken }
            .map { DeliveryChoice(it.id, it.name, KargaDeliveryCopy.HOME) }
}

/** The `deliver` for the places picked, in the order they are shown; none is Hermes' `local`. */
internal fun deliverOf(choices: List<DeliveryChoice>, picked: Set<String>): String =
    choices.map { it.token }.filter { it in picked }.joinToString(",").ifEmpty { LOCAL_DELIVER }

/** Where an automation, or [count] of them, reports to. Nothing changes before Save. */
@Composable
internal fun KargaDeliverySheet(
    deliver: String?,
    targets: List<DeliveryTarget>,
    bot: String,
    count: Int = 1,
    onSave: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val choices = remember(deliver, targets, bot) { deliveryChoices(deliver, targets, bot) }
    var picked by remember(deliver) {
        mutableStateOf(deliveryTokens(deliver).filterNot { it.equals(LOCAL_DELIVER, ignoreCase = true) }.map { if (it.equals(BOT_CHAT_DELIVER, ignoreCase = true)) BOT_CHAT_DELIVER else it }.toSet())
    }
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = if (count == 1) KargaDeliveryCopy.TITLE else KargaDeliveryCopy.severalTitle(count), subtitle = KargaDeliveryCopy.SUBTITLE, onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            choices.forEach { choice ->
                val on = choice.token in picked
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .clickable(role = Role.Checkbox) { picked = if (on) picked - choice.token else picked + choice.token }
                        .semantics { toggleableState = if (on) ToggleableState.On else ToggleableState.Off }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        BasicText(choice.title, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
                        choice.detail?.let { BasicText(it, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary)) }
                    }
                    KargaCheckMark(on)
                }
            }
            if (picked.isEmpty()) BasicText(
                KargaDeliveryCopy.NOWHERE_NOTE,
                Modifier.padding(top = 4.dp, bottom = 8.dp),
                style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
            )
            KargaButton(KargaDeliveryCopy.SAVE, KargaButtonKind.Primary, onClick = { onSave(deliverOf(choices, picked)) }, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
