package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ModelChoices
import kotlinx.coroutines.withTimeoutOrNull

/** How the menu's list is doing: still loading, loaded, or failed (no list came back in time, or the request failed). */
internal sealed interface ModelMenuLoad {
    data class Loaded(val choices: ModelChoices) : ModelMenuLoad
    data object Failed : ModelMenuLoad
}

/** How long the menu waits for its list before it says it could not load. */
internal const val MODEL_MENU_TIMEOUT_MS = 20_000L

/**
 * Loads the menu's list with a deadline. A request that never answers ends as [ModelMenuLoad.Failed] at the deadline,
 * so "Loading models" can never stay on screen. A request that answers with nothing is a failed load too.
 */
internal suspend fun loadModelMenu(timeoutMs: Long, fetch: suspend () -> ModelChoices?): ModelMenuLoad {
    val choices = withTimeoutOrNull(timeoutMs) { fetch() }
    return if (choices == null) ModelMenuLoad.Failed else ModelMenuLoad.Loaded(choices)
}
