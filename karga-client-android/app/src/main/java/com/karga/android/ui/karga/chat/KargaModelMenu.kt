package com.karga.android.ui.karga.chat

import com.karga.android.domain.ModelOptions
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The model menu's rules, in one place (F18.02, Telegram's picker): which providers the menu shows, how many models a
 * provider lists, and what the request asks for. The reasoning level is not kept here: it is the chat's, and Hermes
 * holds it (K74).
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

    /** How many recent models the sheet offers (V, 2026-11-26: one tap back to what was used). */
    const val RECENT_COUNT = 3
    private const val RECENT_KEY = "recent_models"

    /**
     * The recent models kept on this phone for one bot, newest first (karga-dev #27). A model used with a bot is
     * offered again to that bot alone: a bot's providers are its own (A12), and another bot's model may be among
     * none of them, so a pick of it there would only be refused. [bot] null is the default bot, which keeps the list
     * this phone had before bots.
     */
    fun recents(prefs: android.content.SharedPreferences, bot: String?): List<KargaRecentModel> =
        prefs.getString(recentKey(bot), null).orEmpty().lines().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size == 3 && parts.all { it.isNotBlank() }) KargaRecentModel(parts[1], parts[0], parts[2]) else null
        }

    /** [model] moves to the front of [bot]'s recents; the list keeps a few more than it shows. */
    fun remember(prefs: android.content.SharedPreferences, bot: String?, model: KargaRecentModel) {
        val next = listOf(model) + recents(prefs, bot).filterNot { it.name == model.name && it.providerSlug == model.providerSlug }
        prefs.edit().putString(recentKey(bot), next.take(RECENT_COUNT + 1).joinToString("\n") { "${it.providerSlug}\t${it.name}\t${it.providerName}" }).apply()
    }

    private fun recentKey(bot: String?): String = if (bot.isNullOrBlank()) RECENT_KEY else "$RECENT_KEY@$bot"
}
