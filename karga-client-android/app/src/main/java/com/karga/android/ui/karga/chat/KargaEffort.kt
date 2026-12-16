package com.karga.android.ui.karga.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.TypedChatController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The chat's reasoning level (F18.02; K74, V 2026-12-02): Hermes holds it for the chat, and this is what the phone
 * knows of it.
 *
 * - [wire] is the level as the server last named it (a read, or a taken pick). It is shown at once, and every read
 *   refreshes it; a read that began before a pick cannot overwrite the pick's answer, and a failed read blanks nothing.
 * - [pick] sends Hermes' own `/reasoning <level>` (`config.set key=reasoning`, scoped to the chat: never a model
 *   switch, never the profile default). The pick is [pending] until the answer. Taken: the level settles on the pick.
 *   Refused: the old level stays and [notice] says so in the sheet. No answer: the pick is not replayed later; the
 *   level is read again and settles on what the server says.
 * - A model pick carries [wire] over ([com.karga.android.domain.ModelPicker.carriedEffort]): Hermes derives a switched
 *   model's reasoning from its own config again, so the chat's level has to travel with the switch to survive it.
 */
@Stable
internal class KargaEffortState(private val scope: CoroutineScope, private val chat: TypedChatController) {
    /** The level as the server last named it (`low`, `medium`, `high`, `max`, or another of Hermes' words); null until one is known. */
    var wire by mutableStateOf<String?>(null)
        private set

    /** The level picked and waiting on Hermes' answer; its segment spins and the others wait. */
    var pending by mutableStateOf<KargaEffort?>(null)
        private set

    /** The sheet's line under the segments: why the last pick did not land. */
    var notice by mutableStateOf<String?>(null)
        private set

    /** Counts the picks and the chats left, so an older answer or read cannot settle over a newer one. */
    private var epoch = 0

    /** The level as one of the sheet's segments; null when the server has not reported one, or named one the sheet lacks. */
    val level: KargaEffort? get() = KargaEffort.fromWire(wire)

    /** The sheet opened: its line starts clean. */
    fun opened() {
        notice = null
    }

    /** Sends the pick and owns the answer (the sheet only requests; DG6 §30). */
    fun pick(level: KargaEffort) {
        val at = ++epoch
        pending = level
        notice = null
        scope.launch {
            val result = chat.setReasoningEffort(level.wire)
            if (at != epoch) return@launch
            pending = null
            when (result) {
                SettingResult.Taken -> wire = level.wire
                SettingResult.Refused -> notice = KargaModelCopy.EFFORT_FAILED
                // the frame may have landed: nothing is claimed and nothing is sent again; the server's value settles it
                SettingResult.Unconfirmed -> {
                    notice = KargaModelCopy.EFFORT_FAILED
                    read()
                }
            }
        }
    }

    /**
     * Reads the level again. A read that began before a pick, or while one was pending, cannot overwrite the pick's
     * answer; a read that brings nothing leaves the last known level.
     */
    suspend fun read() {
        val at = epoch
        val value = chat.reasoningEffort() ?: return
        if (at == epoch && pending == null) wire = value
    }

    /** Another chat is on screen: a pick still on its way belonged to the one left, and its answer is not this chat's. */
    fun left() {
        epoch++
        pending = null
        notice = null
    }

    /**
     * Another chat is on screen, of this bot or another (karga-dev #27): a bot's chats hold their own levels (A12), so
     * the one last named belonged to the chat before. As [left], and nothing is named until the next read answers: the
     * top bar and the sheet never show that chat's level beside this chat's model, not even while a stored chat is
     * still being opened, which is when its read waits for it.
     */
    fun anotherChat() {
        left()
        wire = null
    }
}
