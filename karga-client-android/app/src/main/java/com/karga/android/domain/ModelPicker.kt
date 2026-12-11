package com.karga.android.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The `/model` picker's wire contract (gateway-contract.openrpc.json `model.options` + `config.set`, as the
 * reference TUI uses them): the catalog comes from `model.options {session_id}`; a pick is a session-scoped
 * `config.set {key: "model", session_id, value: "<model> --provider <slug> --session"}`.
 */
@Serializable
data class ModelOptions(
    val providers: List<ModelProviderRow> = emptyList(),
    /** The session's live model / provider. */
    val model: String = "",
    val provider: String = "",
)

@Serializable
data class ModelProviderRow(
    val slug: String = "",
    val name: String = "",
    val models: List<String> = emptyList(),
    /** The gateway's full model count for the label (contract `ModelOptionProvider.total_models`). */
    @SerialName("total_models") val totalModels: Int? = null,
    @SerialName("is_current") val isCurrent: Boolean? = null,
    val authenticated: Boolean? = null,
    val warning: String? = null,
)

/** `config.set` result for a model switch (the setter's extras: warning / confirm / deferred). */
@Serializable
data class ModelSetResult(
    val key: String = "",
    val value: String? = null,
    val warning: String? = null,
    @SerialName("confirm_required") val confirmRequired: Boolean? = null,
    @SerialName("confirm_message") val confirmMessage: String? = null,
    val deferred: Boolean? = null,
)

/** The two steps of the pick — Telegram's `send_model_picker` provider → model drill-down (the TUI's steps 1–2). */
enum class ModelPickerStage { PROVIDERS, MODELS }

/** One provider row of the first stage. */
data class ModelProviderEntry(
    val slug: String,
    val name: String,
    /** The label's count: `total_models` (the gateway's full count), else the listed models. */
    val count: Int,
    val current: Boolean,
    val warning: String?,
)

/** One selectable model row of the second stage. */
data class ModelRow(val model: String, val providerSlug: String, val providerName: String, val current: Boolean)

object ModelPicker {
    /** What `config.set` receives for a picker choice: session-scoped (the TUI's `--tui-session` → `--session`). */
    fun configValue(model: String, providerSlug: String): String = "$model --provider $providerSlug --session"

    /**
     * The reasoning words Hermes' `/model --reasoning` takes (`hermes_constants.VALID_REASONING_EFFORTS`, and `none` for
     * thinking off). Anything else a chat may report (a bespoke tier a provider's config names) is left out on purpose:
     * Hermes refuses the whole switch for a word it does not know.
     */
    val HERMES_REASONING_WORDS: Set<String> = setOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")

    /**
     * The chat's level as a model pick carries it over (K74). Hermes derives a switched model's reasoning from its own
     * config again (`agent.switch_model` re-resolves `reasoning_config`; the session's `/reasoning` pin survives but is
     * not applied to the live agent), so the pick has to name the level for the chat to keep it, as `/model X
     * --reasoning <level>` does. Null when no level is known or the word is not Hermes': the model then goes alone.
     */
    fun carriedEffort(level: String?): String? = level?.trim()?.lowercase()?.takeIf { it in HERMES_REASONING_WORDS }

    /**
     * Canonical `session.mutate` (`operation: "model"`) payload (Hermes 1.0.0 `persistence/authority/runtime.py::_parse_model`):
     * bare model id plus optional `provider`, `reasoning` and `confirm`, each a non-empty string.
     */
    fun mutationPayload(
        model: String,
        providerSlug: String,
        effort: String? = null,
        confirmToken: String? = null,
    ): JsonObject = buildJsonObject {
        put("model", model.trim())
        providerSlug.trim().takeIf { it.isNotEmpty() }?.let { put("provider", it) }
        carriedEffort(effort)?.let { put("reasoning", it) }
        confirmToken?.trim()?.takeIf { it.isNotEmpty() }?.let { put("confirm", it) }
    }

    /**
     * The switch value for a model with the chat's reasoning level carried over ([carriedEffort]): Hermes applies the
     * level with the model, on the live session and on the next turn (`/model X --session --reasoning <level>`).
     * No level: the model alone.
     */
    fun switchValue(model: String, providerSlug: String, effort: String?): String {
        val level = effort?.trim()?.takeIf { it.isNotEmpty() }
        return if (level == null) configValue(model, providerSlug) else "${configValue(model, providerSlug)} --reasoning $level"
    }

    /**
     * The value that makes a model the default for new chats (F18.05–F18.07): Hermes' `/model X --provider P
     * --global`, which saves the model and its reasoning effort to the profile together. No level: the model alone.
     */
    fun defaultSwitchValue(model: String, providerSlug: String, effort: String?): String {
        val level = effort?.trim()?.takeIf { it.isNotEmpty() }
        val base = "$model --provider $providerSlug"
        return if (level == null) "$base --global" else "$base --reasoning $level --global"
    }

    /** The reference TUI's acknowledgement of a switch. */
    fun ack(value: String, deferred: Boolean): String = if (deferred) "model → $value (applies next turn)" else "model → $value"

    /**
     * Stage 1 rows (Telegram's `_provider_button`): authenticated providers in the GATEWAY's order
     * (moa first — no re-sorting), label `<Name> (<count>)` with count = `total_models ?: models.size`,
     * the current provider marked. Unauthenticated providers are left out (a pick would fail).
     */
    fun providers(options: ModelOptions): List<ModelProviderEntry> =
        options.providers.filter { it.authenticated != false }.map { p ->
            ModelProviderEntry(
                slug = p.slug,
                name = p.name.ifBlank { p.slug },
                count = p.totalModels ?: p.models.size,
                current = p.isCurrent == true || p.slug == options.provider,
                warning = p.warning?.takeIf { it.isNotBlank() },
            )
        }

    /**
     * Stage 2 rows (Telegram's `mp:` tap → `provider["models"]`): that provider's models in the
     * gateway's order; the current model is marked only inside the current provider.
     */
    fun models(options: ModelOptions, providerSlug: String): List<ModelRow> {
        val p = options.providers.firstOrNull { it.slug == providerSlug } ?: return emptyList()
        val inCurrentProvider = p.slug == options.provider
        return p.models.map { m ->
            ModelRow(m, p.slug, p.name.ifBlank { p.slug }, current = inCurrentProvider && m == options.model)
        }
    }

    /** The Models-stage filter: a case-insensitive substring over the model id (TUI parity, simplified from fuzzy). */
    fun filtered(models: List<ModelRow>, query: String): List<ModelRow> {
        val q = query.trim()
        return if (q.isEmpty()) models else models.filter { it.model.contains(q, ignoreCase = true) }
    }
}
