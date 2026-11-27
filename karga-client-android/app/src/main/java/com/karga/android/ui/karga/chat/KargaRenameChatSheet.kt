package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaTextField

internal fun canSaveChatTitle(value: String, original: String): Boolean =
    value.trim().let { it.isNotEmpty() && it != original.trim() }

@Composable
internal fun KargaRenameChatSheet(
    original: String,
    title: String,
    pending: Boolean,
    error: String?,
    onTitle: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().background(KargaTokenColors.bgSurfaceRaised, KargaShapes.sheet)
            .navigationBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BasicText("Rename chat", style = KargaTokenType.title.copy(color = KargaTokenColors.textPrimary))
        KargaTextField("Chat title", title, onTitle, readOnly = pending)
        if (error != null) {
            BasicText(
                error,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = KargaTokenType.caption.copy(color = KargaTokenColors.textDanger),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KargaButton("Cancel", KargaButtonKind.Secondary, onCancel, Modifier.weight(1f), enabled = !pending)
            KargaButton(
                if (pending) "Saving…" else "Save", KargaButtonKind.Primary, onSave, Modifier.weight(1f),
                enabled = !pending && canSaveChatTitle(title, original),
            )
        }
    }
}
