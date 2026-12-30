package com.karga.android.ui.karga.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaDialogHost
import com.karga.android.ui.karga.kit.KargaSheetHost
import kotlinx.coroutines.launch

/**
 * The default model for new chats (K54, V 2026-11-26): its own sheet, opened from Settings › Chat, so the chat's sheet
 * only ever changes the chat. It lists like the chat's sheet: the default checked, this phone's recent models, then
 * every provider under "More models". A pick writes the model and its effort together, the way Hermes'
 * `/model --global` does; picking an effort writes it for the default model. The sheet stays open and the check moves.
 * A model Hermes guards as expensive is asked about in Hermes' own words before it is written.
 */
@Composable
internal fun KargaDefaultModelSheet(
    chat: TypedChatController,
    prefs: android.content.SharedPreferences,
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    /** The default after a write, so Settings shows it at once. */
    onSaved: (model: String, effort: String?) -> Unit,
    onToast: (String?) -> Unit,
    /** The bot whose default this is and whose recent models are offered: null is the default bot (A12, karga-dev #27). */
    bot: String? = null,
) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf<ModelChoices?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf<String?>(null) }
    var effort by remember { mutableStateOf<String?>(null) }
    var showProviders by remember { mutableStateOf(false) }
    var provider by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<String?>(null) }
    // K74: an effort pick on its way; its segment spins until the write answers, as in the chat's sheet
    var savingEffort by remember { mutableStateOf<String?>(null) }
    var guard by remember { mutableStateOf<GuardAsk?>(null) }
    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        // each opening starts from the first level and reads the server again
        showProviders = false
        provider = null
        loading = true
        model = chat.defaultModel()
        effort = chat.defaultReasoningEffort()
        val load = loadModelMenu(MODEL_MENU_TIMEOUT_MS) { chat.modelChoices() }
        menu = (load as? ModelMenuLoad.Loaded)?.choices
        failed = load is ModelMenuLoad.Failed
        loading = false
    }
    val providerOf: (String) -> KargaRecentModel? = { name ->
        menu?.rows?.firstOrNull { it.model == name }?.let { KargaRecentModel(name, it.providerSlug, it.providerName) }
            ?: KargaModelMenu.recents(prefs, bot).firstOrNull { it.name == name }
    }
    fun write(target: KargaRecentModel, level: String?, confirm: Boolean, effortPick: Boolean = false) {
        if (saving != null && !confirm) return
        saving = target.name
        if (effortPick) savingEffort = level
        scope.launch {
            val result = chat.setDefaultModel(target.name, target.providerSlug, level, confirm)
            saving = null
            savingEffort = null
            when (result) {
                is ModelSwitch.Switched -> {
                    model = target.name
                    effort = level
                    onSaved(target.name, level)
                    if (result.deferred) onToast(KargaModelCopy.DEFAULT_DEFERRED_TOAST)
                }
                is ModelSwitch.NeedsConfirmation ->
                    if (result.message.isBlank()) onToast(KargaModelCopy.DEFAULT_FAILED) else guard = GuardAsk(target, level, result.message)
                is ModelSwitch.Refused -> onToast(KargaModelCopy.defaultFailedToast(target.name, result.reason, result.detail))
                // unconfirmed keeps the default sheet's word: a default is read again when the sheet opens
                ModelSwitch.Unconfirmed, null -> onToast(KargaModelCopy.DEFAULT_FAILED)
            }
        }
    }
    KargaSheetHost(visible = open, onDismiss = { onOpen(false) }) {
        val providers = menu?.providers.orEmpty().map { KargaProviderEntry(it.slug, it.name, it.models.size, it.isCurrent) }
        val opened = providers.firstOrNull { it.slug == provider }
        val models = menu?.providers.orEmpty().firstOrNull { it.slug == opened?.slug }?.models.orEmpty()
            .take(KargaModelMenu.MODELS_PER_PROVIDER).map { KargaModel(it, "") }
        val current = model?.takeIf { it.isNotBlank() }?.let { providerOf(it) ?: KargaRecentModel(it, "", "") }
        val recents = KargaModelMenu.recents(prefs, bot).filterNot { it.name == model }.take(KargaModelMenu.RECENT_COUNT)
        KargaModelSheet(
            title = KargaModelCopy.DEFAULT_MODEL,
            reasoningSwitch = false,
            models = models,
            selected = models.firstOrNull { it.name == model },
            effort = KargaEffort.fromWire(effort),
            showReasoning = false,
            onToggleReasoning = {},
            loading = loading,
            providers = providers,
            openProvider = opened,
            onOpenProvider = { provider = it.slug },
            onBackToProviders = { provider = null; showProviders = true },
            current = current,
            onOpenCurrent = { current?.providerSlug?.takeIf { it.isNotBlank() }?.let { provider = it } ?: run { showProviders = true } },
            recents = recents,
            onPickRecent = { write(it, effort, confirm = false) },
            switching = saving,
            showProviders = showProviders,
            onShowProviders = { showProviders = it },
            onSelect = { row -> opened?.let { write(KargaRecentModel(row.name, it.slug, it.name), effort, confirm = false) } },
            onEffort = { level -> current?.takeIf { it.providerSlug.isNotBlank() }?.let { write(it, level.wire, confirm = false, effortPick = true) } },
            effortPending = KargaEffort.fromWire(savingEffort),
            onClose = { onOpen(false) },
            notice = modelsNoticeFor(loading, failed, if (opened == null) providers.size else models.size),
        )
    }
    KargaDialogHost(target = guard, onDismiss = { guard = null }) { ask ->
        KargaGuardDialog(
            message = ask.message,
            onCancel = { guard = null },
            onConfirm = {
                guard = null
                write(ask.target, ask.level, confirm = true)
            },
        )
    }
}

/** A pick Hermes guards, waiting on its question. */
private data class GuardAsk(val target: KargaRecentModel, val level: String?, val message: String)

/** Hermes asks before a model it guards becomes the default: its question, and the same two buttons. */
@Composable
internal fun KargaGuardDialog(message: String, onConfirm: () -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    KargaDialog(
        title = KargaModelCopy.DEFAULT_TITLE,
        body = message,
        confirmLabel = KargaModelCopy.SET_DEFAULT_SHORT,
        onConfirm = onConfirm,
        cancelLabel = KargaModelCopy.CANCEL,
        onCancel = onCancel,
        modifier = modifier,
    )
}
