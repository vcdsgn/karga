package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaTopBar

/**
 * Copy for turning dictation on later (Figma F25.01–F25.03). Quoted strings are verbatim from the frames; the frames'
 * "studio" was a fixture, so the app names the server it is paired with.
 */
internal object KargaDictationSetupCopy {
    const val TITLE = "Dictation"
    const val HEADLINE = "Talk instead of typing"
    fun body(server: String): String = "Karga records on the phone and transcribes on $server, with the speech model you choose. " +
        "Nothing goes to a cloud service unless you configure one."
    fun runOn(server: String): String = "On $server, run"
    const val COMMAND = "karga setup dictation"
    /** F25.01: the Settings row while the server has no dictation. */
    const val OFF_LABEL = "Dictation off"
    const val OFF_DETAIL = "Set up with karga setup dictation"
    /** F25.03: the row once the server has it, and the toast after Check again finds it. */
    const val READY = "Ready"
    fun readyToast(server: String): String = "Dictation is ready on $server"
    const val CHECK = "It checks your hardware, suggests a local model and tests it. Until then, your keyboard's own voice " +
        "typing still works in the composer."
    const val CHECK_AGAIN = "Check again"
}

/**
 * How to turn dictation on (Figma F25.02): what it does, the one command to run on the server, and what happens until
 * it is set up. The command is copied, never run from the phone.
 */
@Composable
fun KargaDictationSetup(server: String, onBack: () -> Unit, onCopy: () -> Unit, onCheckAgain: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaDictationSetupCopy.TITLE, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BasicText(KargaDictationSetupCopy.HEADLINE, style = KargaTokenType.display.copy(color = KargaTokenColors.textPrimary))
            BasicText(KargaDictationSetupCopy.body(server), style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
            BasicText(KargaDictationSetupCopy.runOn(server), style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
            KargaCommandBlock(command = KargaDictationSetupCopy.COMMAND, onCopy = onCopy, language = "shell")
            BasicText(KargaDictationSetupCopy.CHECK, style = KargaTokenType.callout.copy(color = KargaTokenColors.textSecondary))
        }
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
            KargaButton(label = KargaDictationSetupCopy.CHECK_AGAIN, kind = KargaButtonKind.Secondary, onClick = onCheckAgain)
        }
    }
}
