package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaSpinner
import com.karga.android.ui.karga.kit.KargaSummaryCard
import com.karga.android.ui.karga.kit.KargaTopBar

/** Copy for background work (Figma F15.01–F15.05). Quoted strings are verbatim from the frames. */
internal object KargaBackgroundCopy {
    const val BANNER = "Running in the background. You can keep chatting."
    const val VIEW_TASK = "View task"
    const val TASKS = "Tasks"
    const val NEEDS_YOU = "Needs you"
    const val RUNNING_SECTION = "Running"
    const val FINISHED = "Finished today"
    const val BACKGROUND_TASK = "Background task"
    const val RUNNING_BADGE = "Running"
    const val STARTED = "Started"
    const val MODEL = "Model"
    const val FROM_CHAT = "From chat"
    const val TOOLS_USED = "Tools used"
    const val LATEST_ACTIVITY = "Latest activity"
    const val STEER = "Steer"
    const val STOP = "Stop"
    /** DG6 §22: the generic subtitle, never the server name. */
    const val SUBTITLE = "Background task · server"
    const val FINISHED_BADGE = "Finished"
    const val STOPPED_BADGE = "Stopped"
}

/** Where a background task is (F15.02): waiting for the user, running, stopped by the user, or finished. */
enum class KargaTaskState { Waiting, Running, Stopped, Finished }

/** One row in the tasks list: its title, its meta line, and its state. */
data class KargaTaskItem(val title: String, val meta: String, val state: KargaTaskState)

/** A labelled group of tasks in the list (F15.02): "Needs you", "Running", "Finished today". */
data class KargaTaskSection(val label: String, val items: List<KargaTaskItem>)

/** One call in a task's latest activity (F15.03), drawn as a tool row. */
data class KargaActivity(val icon: Int, val title: String, val target: String, val status: KargaToolStatus)

/**
 * The banner that a background task leaves in the chat (Figma `Banner`, F15.01): the note, and View task.
 * The chat keeps going; the banner only points at the task.
 */
@Composable
fun KargaBackgroundBanner(onView: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .padding(start = 14.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Image(painterResource(R.drawable.karga_chat_background), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
        BasicText(
            KargaBackgroundCopy.BANNER,
            style = KargaTokenType.caption.copy(color = KargaTokenColors.textPrimary),
            modifier = Modifier.weight(1f),
        )
        Box(
            Modifier.clip(KargaShapes.xs).clickable(role = Role.Button, onClick = onView).padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(KargaBackgroundCopy.VIEW_TASK, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
        }
    }
}

/** One task in the list (Figma `Task row`, 66 dp): status on the left, title and meta, and a chevron. */
@Composable
fun KargaTaskRow(item: KargaTaskItem, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.md)
            .background(KargaTokenColors.bgSurface, KargaShapes.md)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            when (item.state) {
                KargaTaskState.Waiting -> Image(painterResource(R.drawable.karga_approval_waiting), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconWarning))
                KargaTaskState.Running -> KargaSpinner(size = 16.dp)
                KargaTaskState.Stopped -> Image(painterResource(R.drawable.karga_chat_stop), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                KargaTaskState.Finished -> Image(painterResource(R.drawable.karga_chat_check), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(item.title, style = KargaTokenType.callout.copy(color = KargaTokenColors.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(item.meta, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // the frame draws a right chevron; the project chevron points down, so it is turned a quarter
        Image(painterResource(R.drawable.karga_chat_chevron), null, Modifier.size(18.dp).rotate(-90f), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
    }
}

/** The tasks screen (Figma F15.02): the top bar and the sections, each with a label and its rows. */
@Composable
fun KargaTasksScreen(sections: List<KargaTaskSection>, onBack: () -> Unit, onOpen: (KargaTaskItem) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaBackgroundCopy.TASKS, onBack = onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            sections.forEach { section ->
                BasicText(
                    section.label,
                    style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
                    modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 6.dp),
                )
                section.items.forEach { item -> KargaTaskRow(item = item, onClick = { onOpen(item) }) }
            }
        }
    }
}

/**
 * A task's detail (Figma F15.03). DG6 §22: the badge follows the task (Running while active, Finished with the success
 * treatment, Stopped neutral); a finished or stopped task offers no Steer or Stop; the subtitle is generic.
 */
@Composable
fun KargaTaskDetail(
    title: String,
    rows: List<Pair<String, String?>>,
    activity: List<KargaActivity>,
    onBack: () -> Unit,
    onSteer: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    state: KargaTaskState = KargaTaskState.Running,
) {
    val active = state == KargaTaskState.Running || state == KargaTaskState.Waiting
    val badge = when (state) {
        KargaTaskState.Running, KargaTaskState.Waiting -> KargaBackgroundCopy.RUNNING_BADGE
        KargaTaskState.Finished -> KargaBackgroundCopy.FINISHED_BADGE
        KargaTaskState.Stopped -> KargaBackgroundCopy.STOPPED_BADGE
    }
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = title, onBack = onBack, subtitle = KargaBackgroundCopy.SUBTITLE)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            KargaSummaryCard(
                title = KargaBackgroundCopy.BACKGROUND_TASK,
                icon = R.drawable.karga_chat_people,
                rows = rows,
                badge = badge,
                badgeSuccess = state == KargaTaskState.Finished,
            )
            BasicText(
                KargaBackgroundCopy.LATEST_ACTIVITY,
                style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
                modifier = Modifier.padding(start = 4.dp),
            )
            Column(Modifier.fillMaxWidth()) {
                activity.forEach { call ->
                    KargaToolRow(icon = call.icon, title = call.title, target = call.target, status = call.status)
                }
            }
        }
        if (active) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KargaButton(label = KargaBackgroundCopy.STEER, kind = KargaButtonKind.Secondary, onClick = onSteer, modifier = Modifier.weight(1f), leadingIcon = R.drawable.karga_chat_steer)
                KargaButton(label = KargaBackgroundCopy.STOP, kind = KargaButtonKind.Secondary, onClick = onStop, modifier = Modifier.weight(1f))
            }
        }
    }
}
