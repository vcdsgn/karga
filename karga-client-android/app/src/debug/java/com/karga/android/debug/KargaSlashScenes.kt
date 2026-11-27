package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.contract.generated.CommandCatalogMeta
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaChatEmpty
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaCommand
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaGoal
import com.karga.android.ui.karga.chat.KargaGoalCopy
import com.karga.android.ui.karga.chat.KargaGoalStatus
import com.karga.android.ui.karga.chat.KargaNoticeBanner
import com.karga.android.ui.karga.chat.KargaCommandPalette
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaSlashCatalog
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.chat.offeredCommands

/** The four Flow 20 frames, and the first live run's goal that outgrew the banner (not a frame; the device check of its growth). */
internal enum class SlashFrame { Palette, Filtered, GoalTyped, GoalActive, GoalLong }

internal const val GOAL_TITLE = "Nightly backups pass three nights in a row"
internal const val GOAL_TEXT = "/goal $GOAL_TITLE"

/** The banner as the build shows it (F20.04): "Goal · <title>". The frame's "0/3" is sample progress; Hermes reports none. */
internal val GOAL_BANNER: String = KargaGoalCopy.banner(KargaGoal(KargaGoalStatus.Active, GOAL_TITLE))
internal const val GOAL_REPLY = "Goal set. I'll check the backup every morning at 07:00 and fix what I can. Progress: 0 of 3 nights."

/** The throwaway goal of the first live run (2026-11-26), as the phone showed it: four caption lines on a 360 dp screen. */
internal const val GOAL_LONG_TITLE = "Ask me for a number, wait for my answer, then tell me twice that number, then stop."
internal const val GOAL_LONG_TEXT = "/goal $GOAL_LONG_TITLE"
internal const val GOAL_LONG_REPLY = "Give me a number."
/** That goal after Pause: the banner offers Resume. */
internal val GOAL_LONG_BANNER: String = KargaGoalCopy.banner(KargaGoal(KargaGoalStatus.Paused, GOAL_LONG_TITLE))

/**
 * Sample answers from Hermes for the frames: `complete.slash` for "/" in its usage order, with the descriptions of
 * its registry, and a `commands.catalog` as this Hermes gives them (`hermes_cli/commands.py`).
 */
internal val SLASH_SCENE_ITEMS = listOf(
    KargaCommand("/goal", "Set a standing goal Hermes works on across turns"),
    KargaCommand("/bg", "Run a prompt in a separate background session"),
    KargaCommand("/btw", "Ask a side question without interrupting"),
    KargaCommand("/compress", "Compress conversation context"),
    KargaCommand("/title", "Set a title for this chat"),
    KargaCommand("/retry", "Retry the last message"),
    KargaCommand("/model", "Switch model (session-scoped; --global to persist)"),
    KargaCommand("/restart", "Gracefully restart the gateway after draining active runs"),
)

internal val SLASH_SCENE_CATALOG = KargaSlashCatalog(
    commands = mapOf(
        "model" to CommandCatalogMeta(desktop = "hidden"),
        "restart" to CommandCatalogMeta(desktop = "terminal"),
        "compress" to CommandCatalogMeta(desktop = "desktop"),
        "title" to CommandCatalogMeta(desktop = "desktop"),
    ),
    canon = emptyMap(),
)

/** One Flow 20 chat frame. The palette follows the draft; the goal frame shows the turn and the goal banner. */
@Composable
internal fun SlashFlowScene(frame: SlashFrame) {
    val draft = when (frame) {
        SlashFrame.Palette -> "/"
        SlashFrame.Filtered -> "/go"
        SlashFrame.GoalTyped -> GOAL_TEXT
        SlashFrame.GoalActive -> ""
        SlashFrame.GoalLong -> ""
    }
    val goalChat = frame == SlashFrame.GoalActive || frame == SlashFrame.GoalLong
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            if (goalChat) {
                Column(
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (frame == SlashFrame.GoalLong) {
                        KargaUserMessage(text = GOAL_LONG_TEXT)
                        KargaAssistantMessage(paragraphs = listOf(GOAL_LONG_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                    } else {
                        KargaUserMessage(text = GOAL_TEXT)
                        KargaReasoningRow(summary = "Thought for 5s", detail = "", expanded = false, onToggle = {})
                        KargaToolRow(
                            icon = R.drawable.karga_chat_tool,
                            title = "Created check",
                            target = "backup-verify · daily 07:00",
                            status = KargaToolStatus.Done,
                        )
                        KargaAssistantMessage(paragraphs = listOf(GOAL_REPLY), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                    }
                }
                // F20.04: the frame's glyph is text/secondary on this banner, and it sits 4 dp above the composer
                KargaNoticeBanner(
                    text = if (frame == SlashFrame.GoalLong) GOAL_LONG_BANNER else GOAL_BANNER,
                    action = if (frame == SlashFrame.GoalLong) KargaGoalCopy.RESUME else KargaGoalCopy.PAUSE,
                    onAction = {},
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
                    glyphTint = KargaTokenColors.textSecondary,
                )
            } else {
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    KargaChatEmpty(greeting = "Good evening")
                }
                // `complete.slash` answers "/" with everything and "/go" with the name-prefix match (F20.02)
                val items = if (frame == SlashFrame.Filtered) SLASH_SCENE_ITEMS.filter { it.name == "/goal" } else SLASH_SCENE_ITEMS
                val commands = offeredCommands(items, SLASH_SCENE_CATALOG, draft)
                if (commands.isNotEmpty()) {
                    // the frame's gutter (F20.01: the palette at x 16, 380 wide)
                    KargaCommandPalette(commands = commands, onPick = {}, modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
            KargaComposer(value = draft, onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {})
        }
    }
}
