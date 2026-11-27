package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.net.SttSettings
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader
import com.karga.android.ui.karga.kit.KargaTopBar

/** What the server reports about its speech (`GET /dictation/v1/info`, F25.05). Indicators only for catalogued models. */
data class DictationInfo(
    val provider: String,
    val model: String,
    val role: String? = null,
    val speedDots: Int? = null,
    val accuracyDots: Int? = null,
    val speedX: Double? = null,
    val host: String? = null,
)

/** Copy for the Dictation page and the language sheet (Figma F25.03, F25.05, F25.06). */
internal object KargaDictationCopy {
    const val TITLE = "Dictation"
    const val READY = "Ready"
    const val SPEECH = "Speech"
    const val MODEL = "Model"
    const val SPEED = "Speed"
    const val ACCURACY = "Accuracy"
    const val LANGUAGE = "Language"
    const val CLEAN_UP = "Clean up"
    const val LAST_CHECK = "Last check"
    const val THIS_COMPUTER = "This computer · karga-whisper"
    fun yourApi(host: String?): String = if (host.isNullOrBlank()) "Your speech API" else "Your speech API · $host"
    fun onServer(server: String): String = "On $server"
    fun changeOn(server: String): String = "To change it, on $server run"
    const val CHANGE_BODY = "Switch between this computer and your own speech API, or turn dictation off. Recordings go only where you choose."
    const val TEST = "Test speech"
    const val CHECKING = "Checking…"
    const val CHECK_READY = "Ready · just now"
    const val CHECK_FAILED = "Not responding"
    const val NOT_CHECKED = "Not checked yet"
    const val ON = "On"
    const val OFF = "Off"
    const val UNKNOWN = "Not reported"
    fun cleanUpDetail(server: String): String = "Fix punctuation and filler words on $server"
    const val LANGUAGE_SUBTITLE = "The language you speak. Auto works it out each time."
    const val AUTO = "Auto"
    const val AUTO_DETAIL = "Detect the language of each recording"
    fun ready(server: String): String = "Speech is ready on $server"
    fun notReady(server: String): String = "Speech on $server isn't responding"

    /** F25.06's choices: code to name. */
    val LANGUAGES = listOf(
        SttSettings.LANGUAGE_AUTO to AUTO,
        "en" to "English",
        "tr" to "Turkish",
        "de" to "German",
        "fr" to "French",
        "es" to "Spanish",
    )

    fun languageName(code: String): String = LANGUAGES.firstOrNull { it.first == code }?.second ?: code.uppercase()

    /** "●●●○○" (K52 indicators, as setup shows them). */
    fun dots(n: Int): String = (1..5).joinToString("") { if (it <= n) "●" else "○" }

    fun speech(info: DictationInfo?): String = when (info?.provider) {
        null -> UNKNOWN
        "local" -> THIS_COMPUTER
        else -> yourApi(info.host)
    }

    fun model(info: DictationInfo?): String = when {
        info == null || info.model.isBlank() -> UNKNOWN
        info.role != null -> "${info.model} · ${info.role}"
        else -> info.model
    }

    /** The F25.05 card's rows; speed and accuracy only when the server measured the model (K52). */
    fun facts(info: DictationInfo?, settings: SttSettings, lastCheck: String, loading: Boolean = false): List<Pair<String, String>> = buildList {
        val waiting = com.karga.android.ui.karga.kit.KARGA_LOADING_VALUE
        add(SPEECH to if (loading) waiting else speech(info))
        add(MODEL to if (loading) waiting else model(info))
        info?.speedDots?.let { add(SPEED to dots(it) + (info.speedX?.let { x -> " ${"%.0f".format(x)}× real time" } ?: "")) }
        info?.accuracyDots?.let { add(ACCURACY to dots(it)) }
        add(LANGUAGE to languageName(settings.language))
        add(CLEAN_UP to if (settings.cleanup) ON else OFF)
        add(LAST_CHECK to lastCheck)
    }
}

/**
 * The Dictation page (Figma F25.05): where speech runs and how, the command that changes it on the server, and
 * Test speech, which asks the server's speech engine whether it answers.
 */
@Composable
fun KargaDictationDetail(
    server: String,
    facts: List<Pair<String, String>>,
    onBack: () -> Unit,
    onCopy: () -> Unit,
    onTest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaDictationCopy.TITLE, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            KargaFactsCard(badge = KargaDictationCopy.READY, rows = facts)
            BasicText(
                KargaDictationCopy.changeOn(server),
                style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
                modifier = Modifier.padding(start = 4.dp, top = 8.dp),
            )
            KargaCommandBlock(command = KargaDictationSetupCopy.COMMAND, onCopy = onCopy, language = "shell")
            BasicText(KargaDictationCopy.CHANGE_BODY, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
        }
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
            KargaButton(label = KargaDictationCopy.TEST, kind = KargaButtonKind.Secondary, onClick = onTest)
        }
    }
}

/** The language sheet (Figma F25.06): Auto, then the languages, the chosen one ringed. */
@Composable
fun KargaLanguageSheet(selected: String, onSelect: (String) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    KargaScrim(onDismiss = onClose)
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.BottomCenter) {
        KargaSheetFrame {
            KargaSheetHeader(title = KargaDictationCopy.LANGUAGE, subtitle = KargaDictationCopy.LANGUAGE_SUBTITLE, onClose = onClose)
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp)) {
                KargaDictationCopy.LANGUAGES.forEach { (code, name) ->
                    ChoiceRow(
                        title = name,
                        detail = if (code == SttSettings.LANGUAGE_AUTO) KargaDictationCopy.AUTO_DETAIL else null,
                        selected = code == selected,
                        onClick = { onSelect(code) },
                    )
                }
            }
        }
    }
}

/** What the Dictation settings need from the app: this phone's choices, the server's report, and a speech check. */
interface KargaDictationPort {
    val settings: kotlinx.coroutines.flow.Flow<SttSettings>
    suspend fun info(): DictationInfo?
    suspend fun setLanguage(code: String)
    suspend fun setCleanup(on: Boolean)
    /** True when the server's speech engine answered. */
    suspend fun test(): Boolean

    object None : KargaDictationPort {
        override val settings = kotlinx.coroutines.flow.flowOf(SttSettings())
        override suspend fun info(): DictationInfo? = null
        override suspend fun setLanguage(code: String) = Unit
        override suspend fun setCleanup(on: Boolean) = Unit
        override suspend fun test(): Boolean = false
    }
}
