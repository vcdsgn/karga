package com.karga.android.ui.karga.chat

import com.karga.android.domain.ModelOptions
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The model menu's rules, in one place (F18.02, Telegram's picker): which providers the menu shows, how many models a
 * provider lists, what the request asks for, and where a reasoning level is kept for each model.
 */
internal object KargaModelMenu {

    /** Telegram's picker lists at most this many models under a provider (its `max_models`). */
    const val MODELS_PER_PROVIDER = 50

    /**
     * The first level: the providers the server reports (the same list Telegram shows: logged in to, or set up in
     * Hermes), in the server's order. No extra button and no filter in the app: the server decides which providers it
     * lists. [KargaProviderEntry.count] is the provider's full model count.
     */
    fun firstLevel(options: ModelOptions): List<KargaProviderEntry> =
        modelProviders(options).map {
            KargaProviderEntry(slug = it.slug, name = it.name, count = it.models.size, isCurrent = it.isCurrent)
        }

    /** The models listed under one provider, at most [MODELS_PER_PROVIDER] as Telegram lists them. */
    fun modelsOf(options: ModelOptions, slug: String): List<String> =
        modelProviders(options).firstOrNull { it.slug == slug }?.models?.take(MODELS_PER_PROVIDER).orEmpty()

    /**
     * The request for the menu: `model.options` for the chat's session when there is one. No `explicit_only` flag, so
     * the app shows what the server lists by default, as Telegram does.
     */
    fun optionsParams(sessionId: String?): JsonObject = buildJsonObject {
        sessionId?.let { put("session_id", it) }
    }

    /** The key the reasoning level of one model is kept under on this phone. */
    fun effortKey(slug: String, model: String): String = "effort:$slug/$model"

    /** The level kept for one model, or null when none has been chosen for it. */
    fun effortFor(memory: Map<String, String>, slug: String, model: String): String? = memory[effortKey(slug, model)]

    /** How many recent models the sheet offers (V, 2026-11-26: one tap back to what was used). */
    const val RECENT_COUNT = 3
    private const val RECENT_KEY = "recent_models"

    /** The recent models kept on this phone, newest first. */
    fun recents(prefs: android.content.SharedPreferences): List<KargaRecentModel> =
        prefs.getString(RECENT_KEY, null).orEmpty().lines().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size == 3 && parts.all { it.isNotBlank() }) KargaRecentModel(parts[1], parts[0], parts[2]) else null
        }

    /** [model] moves to the front of the recents; the list keeps a few more than it shows. */
    fun remember(prefs: android.content.SharedPreferences, model: KargaRecentModel) {
        val next = listOf(model) + recents(prefs).filterNot { it.name == model.name && it.providerSlug == model.providerSlug }
        prefs.edit().putString(RECENT_KEY, next.take(RECENT_COUNT + 1).joinToString("\n") { "${it.providerSlug}\t${it.name}\t${it.providerName}" }).apply()
    }
}
