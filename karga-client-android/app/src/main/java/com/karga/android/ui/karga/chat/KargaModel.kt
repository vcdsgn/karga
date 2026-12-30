package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.domain.ModelOptions
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.chat.ModelChoiceProvider
import com.karga.android.ui.chat.ModelChoiceRow
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader

/** One model the chat can use (Figma F18.02 rows): its name, and the provider and context line under it. */
data class KargaModel(val name: String, val detail: String)

/** A model this phone used recently (V, 2026-11-26): one tap switches back to it. */
data class KargaRecentModel(val name: String, val providerSlug: String, val providerName: String)

/** One provider in the menu's first level: its name, how many models it offers, whether the chat uses it now, and, when it does, that model. */
data class KargaProviderEntry(val slug: String, val name: String, val count: Int, val isCurrent: Boolean, val currentModel: String? = null)

/** How much reasoning the model spends (Figma F18.02 segmented control). */
enum class KargaEffort(val label: String) {
    Low("Low"), Medium("Medium"), High("High"), Max("Max");

    /** The name the server uses for this effort (`config.set reasoning`). */
    val wire: String get() = label.lowercase()

    companion object {
        /** The effort the server reports, or null when it is not one of these four. */
        fun fromWire(value: String?): KargaEffort? = entries.firstOrNull { it.wire == value }
    }
}

/** Where the app keeps its own chat settings (the reasoning switch's intent among them; Hermes' display setting itself stays on the server). */
internal const val KARGA_CHAT_PREFS = "karga_chat"
internal const val KARGA_SHOW_REASONING_KEY = "show_reasoning"
/** True while a tapped [KARGA_SHOW_REASONING_KEY] got no answer from Hermes: sent again when the connection is back. */
internal const val KARGA_SHOW_REASONING_PENDING_KEY = "show_reasoning_pending"

/** Copy for the model sheet (Figma F18.02–F18.03). Quoted strings are verbatim from the frames. */
internal object KargaModelCopy {
    // Hermes Desktop's model-switch confirm (i18n en: modelSwitchConfirm*), for a switch Hermes asks about first
    fun confirmSwitchTitle(model: String): String = if (model.isBlank()) "Switch models?" else "Switch to $model?"
    const val CONFIRM_SWITCH_BODY = "This model switch needs confirmation."
    const val SWITCH_ANYWAY = "Switch anyway"
    const val KEEP_CURRENT = "Keep current model"
    /** F35.02: under the row of a switch on its way. */
    const val SWITCHING_DETAIL = "Switching\u2026 loading this chat"

    const val REASONING_FAILED = "Hermes did not change the reasoning display. Try again."
    /** The sheet's title (F18.02): a pick here changes this chat; the footer can make it the default. */
    const val TITLE = "Model"
    const val MODELS = "Models"
    /** The section label (F18.02): the effort is this chat's, not the profile's. */
    const val EFFORT = "Reasoning"
    const val SHOW_REASONING = "Show reasoning in chat"
    /** Shown when the server refuses a model switch or an effort change. Decision to confirm: the words. */
    const val SWITCH_FAILED = "Could not switch the model. Try again."
    /** The sheet's own line under the segments (K74): Hermes refused the pick, or never answered it. */
    const val EFFORT_FAILED = "Could not change the reasoning effort. Try again."
    /** Shown in the menu while the list loads, when it cannot load, and when the server reports no models. Decision to confirm: the words. */
    const val MODELS_LOADING = "Loading models\u2026"
    const val MODELS_FAILED = "Could not load the models. Close the menu and open it again."
    const val MODELS_NONE = "The server reports no models. Sign in to a provider on the server."
    /** The provider level of the menu (F18.02): providers first, then the models of the one opened. Decision to confirm: the words. */
    const val PROVIDERS = "Providers"
    const val MORE_MODELS = "More models"
    const val BACK = "\u2039 Back"
    /** K54: the default sheet's title and the Settings row that opens it. */
    const val DEFAULT_MODEL = "Default model"
    const val ALL_PROVIDERS = "\u2039 All providers"
    /** The sheet's subtitle (F18.02): the scope of what it changes, then the server and its profile. */
    /** A provider's row (F18.02): the model this chat uses under it, or how many models it offers. */
    const val CURRENT_MODEL = "Current model"
    fun providerCaption(provider: KargaProviderEntry): String =
        if (provider.isCurrent && provider.currentModel != null) "${provider.currentModel} · $CURRENT_MODEL" else modelsCaption(provider.count)

    /** How many models a provider offers, in words. */
    fun modelsCaption(count: Int): String = if (count == 1) "1 model" else "$count models"
    fun switchedToast(name: String): String = "$name for this chat"
    fun switchedDeferredToast(name: String): String = "$name applies when this reply ends."

    /** Explains why Hermes refused a chat model pick instead of repeating a generic "Try again." */
    fun switchFailedToast(model: String, reason: String?, detail: String?): String =
        refusalToast(model = model, reason = reason, detail = detail, forDefault = false)

    /** Explains why Hermes refused a default-model write instead of repeating a generic "Try again." */
    fun defaultFailedToast(model: String, reason: String?, detail: String?): String =
        refusalToast(model = model, reason = reason, detail = detail, forDefault = true)

    private fun refusalToast(model: String, reason: String?, detail: String?, forDefault: Boolean): String {
        val code = reason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val note = detail?.trim()?.takeIf { it.isNotEmpty() }
        val named = model.trim().takeIf { it.isNotEmpty() }
        val fallback = if (forDefault) DEFAULT_FAILED else SWITCH_FAILED
        return when (code) {
            "model_resolution_failed" -> if (named != null) "Hermes could not resolve $named." else fallback
            "permission_denied" -> note ?: "Hermes refused this change."
            "profile_mismatch" -> "This profile cannot be changed here."
            "revision_conflict", "stale_revision", "stale_generation" -> "This chat changed while switching. Try again."
            "not_found" -> "This chat is no longer on the server. Try again."
            "invalid_params" -> note ?: fallback
            null -> note ?: fallback
            else -> {
                val cause = note ?: code.replace('_', ' ')
                when {
                    forDefault && named != null -> "Could not save $named as default ($cause)."
                    named != null -> "Could not switch to $named ($cause)."
                    else -> cause
                }
            }
        }
    }

    /* Set as default for new chats (F18.02, F18.05–F18.07). Quoted strings are verbatim from the frames. */
    const val DEFAULT_TITLE = "Make this your default?"
    const val CANCEL = "Cancel"
    const val SET_DEFAULT_SHORT = "Set default"
    const val DEFAULT_SAVED_TOAST = "Default saved for new chats"
    /** Decision to confirm: the words. Hermes holds a default set while a reply is running until the reply ends. */
    const val DEFAULT_DEFERRED_TOAST = "Default saves when this reply ends."
    const val DEFAULT_FAILED = "Hermes did not save the default. Try again."
    /** DG6 §24: efforts the model reports, and a current value the server has not reported. */
    const val EFFORT_UNKNOWN = "Not reported"
}

/** The sheet's line under the effort segments when a pick did not land (K74); tagged so a test can tell it from a toast. */
internal const val KARGA_EFFORT_NOTICE_TAG = "karga-effort-notice"

/** The segment waiting on Hermes (K74): it spins where its label is read, the others wait. */
internal const val KARGA_EFFORT_PENDING_TAG = "karga-effort-pending"

/**
 * The model sheet (Figma F18.02, `List sheet`): the models with their provider and context, the reasoning effort
 * segments, and the switch that shows reasoning in the chat. Choosing a model sends nothing; it changes the chat's model.
 * [footer] is the action under the sections that makes this chat's model and effort the default for new chats (F18.05).
 *
 * The effort (K54, K74): [effort] is the level the server last reported, shown at once; [effortPending] is the pick on
 * its way, drawn in its segment until Hermes answers; [effortNotice] is the sheet's own word when the pick did not land.
 * The sheet stays open through all of it.
 */
@Composable
fun KargaModelSheet(
    models: List<KargaModel>,
    /** Null when the model in use is not in the list (nothing is checked). */
    selected: KargaModel?,
    /** The level the server last reported for this chat; null until it has (DG6 §24: no segment is then chosen). */
    effort: KargaEffort?,
    /** The efforts this model supports. Preview values are not proof of a setting. */
    efforts: List<KargaEffort> = KargaEffort.entries,
    showReasoning: Boolean,
    onSelect: (KargaModel) -> Unit,
    onEffort: (KargaEffort) -> Unit,
    onToggleReasoning: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** "Model" for this chat; "Default model" when the sheet sets what new chats start with (K54). */
    title: String = KargaModelCopy.TITLE,
    /** The reasoning display switch; not on the default sheet (it is not part of the default). */
    reasoningSwitch: Boolean = true,
    /** The menu's providers, opened one at a time. Null: only the flat list (the models) is shown. */
    providers: List<KargaProviderEntry>? = null,
    /** The provider whose models are listed. Null while the providers are listed. */
    openProvider: KargaProviderEntry? = null,
    onOpenProvider: (KargaProviderEntry) -> Unit = {},
    onBackToProviders: () -> Unit = {},
    /** What the menu says in place of the list (loading, failed, or no models). Null when there is a list. */
    notice: String? = null,
    /** The list is still being read: placeholder rows hold its place. */
    loading: Boolean = false,
    /** The model in use, checked at the top of the first level. */
    current: KargaRecentModel? = null,
    onOpenCurrent: () -> Unit = {},
    /** Models this phone used recently (not the current one): one tap picks. */
    recents: List<KargaRecentModel> = emptyList(),
    onPickRecent: (KargaRecentModel) -> Unit = {},
    /** The model a pick is waiting on: its row spins and the others wait. */
    switching: String? = null,
    /** The first level was left for every provider ("More models"). */
    showProviders: Boolean = false,
    onShowProviders: (Boolean) -> Unit = {},
    /** The level picked and waiting on Hermes (K74): its segment spins and is the chosen one until the answer. */
    effortPending: KargaEffort? = null,
    /** The sheet's line under the segments when the last pick did not land (K74). Null when there is nothing to say. */
    effortNotice: String? = null,
) {
    KargaSheetFrame(modifier, scrolls = false) {
        KargaSheetHeader(title = title, subtitle = null, onClose = onClose)
        // Only the list scrolls; the effort and the reasoning switch stay on screen below it.
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, top = 4.dp, end = 16.dp),
        ) {
            // K54 (V, 2026-11-26): one plain list of names. The model in use is checked, recent ones pick in one tap,
            // every other model is one level down under "More models". The sheet stays open after a pick.
            // the order is the one the sheet opened with, so a pick moves the check, never the rows under the finger
            val opened = listOfNotNull(current) + recents
            // (fixed once the model in use is known: before that the list would start from the recents alone)
            val order = androidx.compose.runtime.remember(current != null) { opened.map { it.name } }
            val quick = opened.sortedBy { row -> order.indexOf(row.name).let { if (it < 0) Int.MAX_VALUE else it } }
            if (providers != null && openProvider == null && !showProviders && quick.isNotEmpty()) {
                quick.forEach { row ->
                    ModelRow(
                        model = KargaModel(row.name, ""),
                        selected = row == current,
                        switching = switching == row.name,
                        enabled = switching == null,
                        onClick = { if (row == current) onOpenCurrent() else onPickRecent(row) },
                    )
                }
                NavRow(KargaModelCopy.MORE_MODELS, enabled = switching == null) { onShowProviders(true) }
            } else if (providers != null && openProvider == null) {
                if (quick.isNotEmpty()) KargaTextLink(KargaModelCopy.BACK, onClick = { onShowProviders(false) })
                SectionLabel(KargaModelCopy.PROVIDERS)
                if (loading && providers.isEmpty()) {
                    com.karga.android.ui.karga.kit.KargaSkeletonList(count = 5, rowHeight = 64.dp)
                } else {
                    providers.forEach { provider ->
                        KargaProviderRow(provider = provider, onClick = { onOpenProvider(provider) })
                    }
                }
            } else {
                if (openProvider != null) {
                    KargaTextLink(KargaModelCopy.ALL_PROVIDERS, onBackToProviders)
                    SectionLabel(openProvider.name)
                } else {
                    SectionLabel(KargaModelCopy.MODELS)
                }
                // the model in use first; the provider is the section's name, so the rows need no caption
                val ordered = listOfNotNull(selected) + models.filter { it != selected }
                ordered.forEach { model ->
                    ModelRow(
                        model = model.copy(detail = ""),
                        selected = model == selected,
                        switching = switching == model.name,
                        enabled = switching == null,
                        onClick = { onSelect(model) },
                    )
                }
            }
            notice?.takeIf { !(loading && (providers == null || openProvider == null)) }?.let {
                BasicText(it, style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
            }
        }
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 8.dp)) {
            SectionLabel(KargaModelCopy.EFFORT)
            if (efforts.isEmpty()) {
                BasicText(KargaModelCopy.EFFORT_UNKNOWN, style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary))
            } else Row(
                Modifier.fillMaxWidth().height(40.dp).clip(KargaShapes.pill).background(KargaTokenColors.bgSurface, KargaShapes.pill).padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // K74: the pick on its way is the chosen segment and spins; the others wait (dimmed, not clickable)
                efforts.forEach { level ->
                    val pending = level == effortPending
                    EffortSegment(
                        label = level.label,
                        selected = pending || (effortPending == null && level == effort),
                        pending = pending,
                        waiting = effortPending != null && !pending,
                        modifier = Modifier.weight(1f).then(if (pending) Modifier.testTag(KARGA_EFFORT_PENDING_TAG) else Modifier),
                        onClick = { if (switching == null && effortPending == null) onEffort(level) },
                    )
                }
            }
            effortNotice?.let {
                BasicText(
                    it,
                    style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary),
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, end = 4.dp).testTag(KARGA_EFFORT_NOTICE_TAG),
                )
            }
            if (reasoningSwitch) Row(
                // toggleable, not clickable: the row's state (on, off) is what TalkBack reads and what the tests hold it to
                Modifier.fillMaxWidth().height(56.dp).toggleable(value = showReasoning, role = Role.Switch, onValueChange = { onToggleReasoning() }).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(KargaModelCopy.SHOW_REASONING, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary), modifier = Modifier.weight(1f))
                KargaSwitch(on = showReasoning)
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 16.dp, end = 4.dp, bottom = 6.dp)) {
        BasicText(text, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
    }
}

/** A provider in the first level of the menu: its name over how many models it offers (F18.02). */
@Composable
private fun KargaProviderRow(provider: KargaProviderEntry, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(provider.name, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
            BasicText(KargaModelCopy.providerCaption(provider), style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        BasicText("\u203A", style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textSecondary))
    }
}

/** A text action inside the menu (a way back, or showing every provider). */
@Composable
private fun KargaTextLink(text: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(text, style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

@Composable
private fun ModelRow(model: KargaModel, selected: Boolean, onClick: () -> Unit, switching: Boolean = false, enabled: Boolean = true) {
    // F35.02: the row on its way says why it waits (Hermes may be loading a long chat for the new model)
    val detail = if (switching) KargaModelCopy.SWITCHING_DETAIL else model.detail
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (detail.isBlank()) 52.dp else 64.dp)
            .clip(KargaShapes.md)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .graphicsLayer { alpha = if (enabled || switching) 1f else 0.4f }
            .padding(horizontal = 4.dp)
            .semantics { this.selected = selected },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(model.name, style = (if (selected) KargaTokenType.bodyStrong else KargaTokenType.body).copy(color = KargaTokenColors.textPrimary))
            if (detail.isNotBlank()) BasicText(detail, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        // the model in use carries a check; a switch on its way spins where the check will land
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            if (switching) {
                com.karga.android.ui.karga.kit.KargaSpinner(size = 18.dp)
            } else if (selected) {
                androidx.compose.foundation.Image(
                    androidx.compose.ui.res.painterResource(com.karga.android.R.drawable.karga_chat_check),
                    null,
                    Modifier.size(20.dp),
                    colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(KargaTokenColors.textPrimary),
                )
            }
        }
    }
}

/** A row that opens another level of the sheet ("More models"). */
@Composable
private fun NavRow(text: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(KargaShapes.md).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }.padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(text, Modifier.weight(1f), style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary))
        BasicText("\u203A", style = KargaTokenType.bodyStrong.copy(color = KargaTokenColors.textSecondary))
    }
}


/**
 * One segment of the effort control (Figma `Segment`): the chosen one is filled with the raised surface; the others read as
 * secondary text. A pick on its way (K74) keeps its segment filled and spins beside its dimmed label; the others wait,
 * dimmed, until Hermes answers.
 */
@Composable
private fun EffortSegment(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, pending: Boolean = false, waiting: Boolean = false) {
    Box(
        modifier
            .fillMaxWidth()
            .height(32.dp)
            .clip(KargaShapes.pill)
            .background(if (selected) KargaTokenColors.bgSurfaceRaised else KargaTokenColors.bgSurface, KargaShapes.pill)
            .graphicsLayer { alpha = if (waiting) 0.4f else 1f }
            .semantics { this.selected = selected }
            .clickable(enabled = !waiting, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                label,
                style = KargaTokenType.captionStrong.copy(color = if (selected && !pending) KargaTokenColors.textPrimary else KargaTokenColors.textSecondary),
                maxLines = 1,
            )
            if (pending) {
                Spacer(Modifier.width(6.dp))
                com.karga.android.ui.karga.kit.KargaSpinner(size = 14.dp)
            }
        }
    }
}

/** What the menu shows in place of the list: while it loads, when it failed, or when the server listed no models. */
internal fun modelsNoticeFor(loading: Boolean, failed: Boolean, count: Int): String? = when {
    failed -> KargaModelCopy.MODELS_FAILED
    count > 0 -> null
    loading -> KargaModelCopy.MODELS_LOADING
    else -> KargaModelCopy.MODELS_NONE
}

/**
 * The menu's providers, in the server's order: each usable provider (an unknown flag counts as usable) with its models.
 * A provider without models is left out, since there is nothing under it to pick.
 */
internal fun modelProviders(options: ModelOptions): List<ModelChoiceProvider> =
    options.providers
        .filter { it.authenticated != false && it.models.isNotEmpty() }
        .map { ModelChoiceProvider(slug = it.slug, name = it.name, models = it.models, isCurrent = it.isCurrent == true) }

/** The sheet's model rows: the models of the providers the server reports as usable (an unknown flag counts as usable). */
internal fun modelChoiceRows(options: ModelOptions): List<ModelChoiceRow> =
    options.providers
        .filter { it.authenticated != false }
        .flatMap { provider ->
            provider.models.map { ModelChoiceRow(model = it, providerSlug = provider.slug, providerName = provider.name) }
        }

/** The model a switch reports: the first word of the server's value (it may carry flags), else the model asked for. */
internal fun switchedModelName(reported: String?, requested: String): String =
    reported?.trim()?.substringBefore(' ')?.takeIf { it.isNotBlank() } ?: requested
