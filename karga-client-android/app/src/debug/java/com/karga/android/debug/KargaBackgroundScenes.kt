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
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaActivity
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaBackgroundBanner
import com.karga.android.ui.karga.chat.KargaBackgroundCopy
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaTaskDetail
import com.karga.android.ui.karga.chat.KargaTaskItem
import com.karga.android.ui.karga.chat.KargaTaskSection
import com.karga.android.ui.karga.chat.KargaTaskState
import com.karga.android.ui.karga.chat.KargaTasksScreen
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaTopBar

/** The four Flow 15 frames: the started banner, the tasks list, a task's detail, and the finished result. */
internal enum class BackgroundFrame { Start, Tasks, Detail, Result, DetailFinished, DetailStopped }

internal const val BG_PROMPT = "/bg Review backup retention on all hosts and propose one policy"
internal const val BG_RESULT = "One policy for nas, pi and studio: • 7 daily, 4 weekly, 12 monthly • prune on Sundays at 04:00 " +
    "This frees about 120 GB now. Say “apply it” and I'll update all three hosts."
internal const val BG_TASK = "Review backup retention"

internal val BG_SECTIONS = listOf(
    KargaTaskSection(KargaBackgroundCopy.NEEDS_YOU, listOf(KargaTaskItem("Rotate the Grafana API key", "Waiting for approval", KargaTaskState.Waiting))),
    KargaTaskSection(
        KargaBackgroundCopy.RUNNING_SECTION,
        listOf(
            KargaTaskItem(BG_TASK, "Background · 2m 14s", KargaTaskState.Running),
            KargaTaskItem("Check NAS disk health", "Subagent of Nightly backup failure · 40s", KargaTaskState.Running),
        ),
    ),
    KargaTaskSection(
        KargaBackgroundCopy.FINISHED,
        listOf(
            KargaTaskItem("Summarize inbox from Friday", "Background · 4m 02s", KargaTaskState.Finished),
            KargaTaskItem("Sync phone photos", "Stopped · disk full on studio", KargaTaskState.Stopped),
        ),
    ),
)

/** One Flow 15 frame. The tasks and detail screens are full screens; the start and result frames are chat turns. */
@Composable
internal fun BackgroundFlowScene(frame: BackgroundFrame) {
    when (frame) {
        BackgroundFrame.Tasks -> KargaTasksScreen(sections = BG_SECTIONS, onBack = {}, onOpen = {})
        BackgroundFrame.Detail, BackgroundFrame.DetailFinished, BackgroundFrame.DetailStopped -> KargaTaskDetail(
            title = BG_TASK,
            rows = listOf("Started" to "09:32 · 2m 14s", "Model" to "Sonnet 4.5", "From chat" to "Nightly backup failure", "Tools used" to "6"),
            activity = listOf(
                KargaActivity(R.drawable.karga_chat_tool, "Read config", "/etc/restic/*.conf", KargaToolStatus.Done),
                KargaActivity(R.drawable.karga_chat_terminal, "Ran command", "restic snapshots --host nas", KargaToolStatus.Done),
                KargaActivity(R.drawable.karga_chat_terminal, "Running command", "restic snapshots --host pi", KargaToolStatus.Running),
            ),
            onBack = {},
            onSteer = {},
            onStop = {},
            state = when (frame) {
                BackgroundFrame.DetailFinished -> KargaTaskState.Finished
                BackgroundFrame.DetailStopped -> KargaTaskState.Stopped
                else -> KargaTaskState.Running
            },
        )
        BackgroundFrame.Start, BackgroundFrame.Result -> ChatTurns(frame)
    }
}

@Composable
private fun ChatTurns(frame: BackgroundFrame) {
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            if (frame == BackgroundFrame.Result) {
                KargaTopBar(title = BG_TASK, subtitle = KargaBackgroundCopy.SUBTITLE, onBack = {})
            } else {
                KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                KargaUserMessage(text = BG_PROMPT)
                if (frame == BackgroundFrame.Start) {
                    KargaBackgroundBanner(onView = {})
                } else {
                    KargaReasoningRow(summary = "Thought for 18s", detail = "", expanded = false, onToggle = {})
                    KargaToolRow(icon = R.drawable.karga_chat_terminal, title = "Ran 6 tools", target = "restic, du, cat", status = KargaToolStatus.Done)
                    KargaAssistantMessage(paragraphs = listOf(BG_RESULT), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                }
            }
            KargaComposer(
                value = "",
                onValueChange = {},
                dictationOn = true,
                onSend = {},
                onDictate = {},
                onAttach = {},
            )
        }
    }
}
