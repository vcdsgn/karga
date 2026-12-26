package com.karga.android.ui.karga.demo

import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.PromptSource
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TurnApproval
import com.karga.android.ui.chat.TurnMark
import com.karga.android.ui.chat.TurnQuestion
import com.karga.android.ui.chat.TurnReasoning
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatTurn.Status
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment

/**
 * The demo's conversations (K58, V 2026-11-26): a ready-made set that shows as many of the chat's parts as a still
 * conversation can. Nothing here is a recording: names, paths and numbers are made up, under `/home/user`.
 *
 * The chat that opens first is finished and holds the most. Two others end the way a live chat waits: on an approval
 * and a question. One ran a command that needed a password, and finished. One reply was interrupted. One was dictated.
 * No conversation ends on a password prompt: it stays until it is answered, and nothing answers in the demo, so a
 * chat that ended on one could never be left.
 *
 * What only a live reply can show is not here: streaming text, the thinking dots, the working line.
 */
internal object DemoContent {
    /** The conversation the demo opens on (the chat's "earlier turns", [com.karga.android.ui.chat.TypedChatPort.history]). */
    const val FIRST = "demo-nas"

    const val SESSION = "demo-session"
    const val MODEL = "glm-5.3"
    const val EFFORT = "high"

    /** The two files the first conversation sends back, as Hermes writes them (`MEDIA:` followed by a path). */
    const val REPORT_PDF = "/home/user/karga/backup-report.pdf"
    const val DEMO_APK = "/home/user/karga/karga-demo-release-0a1b2c3d.apk"

    /** The two pictures the drive-health check sends back (Flow 36), drawn by [DemoPictures]: a chart, wide, and the bay, tall. */
    const val TEMPERATURES_PNG = "/home/user/karga/drive-temperatures.png"
    const val BAY_PNG = "/home/user/karga/drive-bay.png"

    /** The folder, under the app's cache, that the demo's pictures are fetched into. */
    const val DEMO_MEDIA_CACHE = "demo-media"

    val usage = ContextUsage(model = MODEL, used = 171_500L, max = 200_000L, percent = 86, compressions = 2)

    /** What the first conversation's older turns were compressed to, before this chat was reopened. */
    val compressed = ContextCompression.Done(before = 61_400L, after = 9_800L, removed = 7)

    /** The chat's goal, as Hermes prints it for `goal status` (the banner's source, F20.04). */
    const val GOAL = "⊙ Goal (active): Get the nightly backup green again"

    /** Context use is each conversation's own (the chat reads it when a conversation opens): only the first is near its limit. */
    fun usageOf(chatId: String): ContextUsage? =
        when (chatId) {
            FIRST -> usage
            "demo-disk" -> ContextUsage(model = MODEL, used = 38_200L, max = 200_000L, percent = 19, compressions = 0)
            "demo-release" -> ContextUsage(model = MODEL, used = 52_400L, max = 200_000L, percent = 26, compressions = 0)
            "demo-update" -> ContextUsage(model = MODEL, used = 24_600L, max = 200_000L, percent = 12, compressions = 0)
            "demo-trip" -> ContextUsage(model = MODEL, used = 9_800L, max = 200_000L, percent = 5, compressions = 0)
            else -> null
        }

    /** The goal banner's text for a conversation (F20.04): the first conversation's goal; the others have none. */
    fun goalOf(chatId: String): String? = if (chatId == FIRST) GOAL else null

    private const val DAY = 86_400.0
    private const val HOUR = 3_600.0
    private const val MINUTE = 60.0

    /** The drawer's list (F17), newest first, with the time each started in unix seconds. */
    fun chats(nowSeconds: Double): List<ChatSummary> = listOf(
        summary("demo-disk", "Disk space on odin", nowSeconds - 20 * MINUTE),
        summary("demo-release", "Release notes draft", nowSeconds - 3 * HOUR),
        summary("demo-update", "Home server update", nowSeconds - 5 * HOUR),
        summary(FIRST, "Nightly NAS backup", nowSeconds - 26 * HOUR),
        summary("demo-trip", "Four days in Lisbon", nowSeconds - 4 * DAY),
    )

    private fun summary(id: String, title: String, startedAt: Double) = ChatSummary(id = id, title = title, startedAt = startedAt)

    // ── F43: the second bot, ops (K58) ───────────────────────────────────

    /** The demo's two bots (F43.01): karga, the default, and ops. */
    const val KARGA = "karga"
    const val OPS = "ops"

    /** The chat ops opens on: it waits on an approval (F43.02), so ops' picture says Needs you. */
    const val OPS_FIRST = "ops-prune"

    /** ops' drawer (F37.04), newest first. */
    fun opsChats(nowSeconds: Double): List<ChatSummary> = listOf(
        summary(OPS_FIRST, "Prune old backups", nowSeconds - 15 * MINUTE),
        summary("ops-tls", "Renew the TLS certificate", nowSeconds - 2 * HOUR),
        summary("ops-disk", "Disk alert on nas", nowSeconds - 6 * HOUR),
        summary("ops-patch", "Weekly patch run", nowSeconds - 2 * DAY),
        summary("ops-ssh", "Check failed SSH logins", nowSeconds - 3 * DAY),
    )

    private const val PRUNE_SAYS = ""

    private val opsPrune = listOf(
        TypedChatTurn(
            prompt = "Yes, prune them.",
            reasoning = TurnReasoning(label = "Thought for 3s", detail = "Thirty days is the retention the user asked for. Only snapshots older than that go."),
            reply = PRUNE_SAYS,
            approval = TurnApproval(
                requestId = "demo-ops-approval",
                command = "find /var/backups -mtime +30 -delete",
                reason = "Delete 14 snapshots older than 30 days in /var/backups.",
                allowSession = true,
                allowAlways = false,
            ),
            status = Status.Sending,
        ),
    )

    private fun done(prompt: String, reply: String) = listOf(TypedChatTurn(prompt = prompt, reply = reply, status = Status.Complete))

    /** A conversation's turns, oldest first. Null for a chat the demo does not have. */
    fun conversation(id: String): List<TypedChatTurn>? = when (id) {
        OPS_FIRST -> opsPrune
        "ops-tls" -> done("Renew the TLS certificate for the dashboard", "Renewed. The new certificate is valid until March, and nginx reloaded without a dropped request.")
        "ops-disk" -> done("Why did nas alert on disk space?", "The snapshot folder grew to 98% after two weeks without pruning. Old snapshots take 41 GB.")
        "ops-patch" -> done("Run the weekly patch round", "Eleven packages updated on three machines. No service needed a restart.")
        "ops-ssh" -> done("Check failed SSH logins this week", "312 failed attempts, all from addresses fail2ban already bans. No account was touched.")
        FIRST -> backup
        "demo-disk" -> disk
        "demo-release" -> release
        "demo-update" -> update
        "demo-trip" -> trip
        else -> null
    }

    private fun tool(id: String, kind: ToolCall.Kind, title: String, target: String, output: String) = ToolCall(
        kind = kind,
        title = title,
        target = target,
        running = false,
        id = id,
        detail = ToolDetail(heading = title, subtitle = "", inputLanguage = if (kind == ToolCall.Kind.Terminal) "shell" else "text", input = target, output = output),
    )

    /**
     * The first conversation: reasoning, two tools, a reply with emphasis and inline code, two files sent back,
     * attachments, a steer, a review notice, dictation. The app's text shows inline styles and tables only, so the
     * reply has no fenced block and no bullet list: those would show as typed.
     */
    private val backup = listOf(
        TypedChatTurn(
            prompt = "Why did last night's NAS backup fail?",
            reasoning = TurnReasoning(
                label = "Thought for 6s",
                detail = "The job stopped at 02:14, the minute the UPS logged a low battery. The array shut down cleanly, so the " +
                    "snapshot is consistent; it only never finished. Check the service, then the drive health.",
            ),
            tools = listOf(
                tool(
                    "nas-1", ToolCall.Kind.File, "Read", "/var/log/backup.log",
                    "02:00:01 backup: start job=nightly target=pool/snapshots\n02:14:09 ups: battery low, shutting down\n02:14:11 backup: interrupted at 71%",
                ),
                tool(
                    "nas-2", ToolCall.Kind.Terminal, "Run", "systemctl status backup.service",
                    "● backup.service - Nightly backup\n   Active: failed (Result: exit-code) since Tue 02:14:11 UTC",
                ),
            ),
            timeline = listOf(TurnMark(at = 0, toolId = "nas-1"), TurnMark(at = 0, toolId = "nas-2")),
            reply = "The backup stopped at **02:14** because the UPS reported a low battery, and the array shut down " +
                "cleanly. Nothing was lost: the last good snapshot is from Monday, and the job resumes tonight at 02:00.\n\n" +
                "`systemctl status backup.service` says why: the unit ended with `exit-code` at 02:14:11.\n\n" +
                "The full report is attached, and a small app build to show how files arrive.\n\n" +
                // neighbouring lines, the way Hermes appends several files at once
                "MEDIA:$REPORT_PDF\nMEDIA:$DEMO_APK",
            status = Status.Complete,
        ),
        TypedChatTurn(
            prompt = "Can you check the drive health too?",
            attachments = listOf(KargaAttachment("smartctl.txt", "12 KB", KargaAttachKind.File, KargaAttachState.Ready)),
            reply = "All four drives report **PASSED**. Drive 3 runs two degrees warmer than the others, still inside its range.\n\n" +
                "Their highs over the week, and the bay as it stands:\n\n" +
                // neighbouring lines, the way Hermes appends several files at once
                "MEDIA:$TEMPERATURES_PNG\nMEDIA:$BAY_PNG",
            steers = listOf("and the temperatures"),
            timeline = listOf(TurnMark(at = 37, steer = 1)),
            notices = listOf("💾 Self-improvement review: noted the UPS battery threshold for future checks."),
            status = Status.Complete,
        ),
        TypedChatTurn(
            prompt = "What's the weather forecast for the weekend?",
            source = PromptSource.Dictated(
                original = "whats the weather forecast for the weekend",
                refinedText = "What's the weather forecast for the weekend?",
                cleanup = DictationCleanup.Refined,
            ),
            reply = "Dry both days. Saturday 21° and sunny, Sunday 18° with a light breeze from the west.",
            status = Status.Complete,
        ),
    )

    /**
     * Waiting on an approval (F11): the card stays until it is answered. Hermes ran its check, said what it found, then
     * asked. The screen draws the text up to each mark, then the card: the check's row comes first, and a mark closes
     * the sentence before the card, as the live chat does when Hermes asks for something.
     */
    private const val DISK_SAYS = "Docker's build cache takes 41 GB. I'll prune everything older than 30 days."

    private val disk = listOf(
        TypedChatTurn(
            prompt = "Free up space on odin",
            tools = listOf(
                tool(
                    "disk-1", ToolCall.Kind.Terminal, "Run", "df -h /var/lib/docker",
                    "Filesystem      Size  Used Avail Use% Mounted on\n/dev/sda2       196G  171G   15G  93% /var/lib/docker",
                ),
            ),
            reply = DISK_SAYS,
            timeline = listOf(TurnMark(at = 0, toolId = "disk-1"), TurnMark(at = DISK_SAYS.length)),
            approval = TurnApproval(
                requestId = "demo-approval",
                command = "docker system prune --filter until=720h -f",
                reason = "Removes build cache older than 30 days. Images in use are kept.",
                allowSession = true,
                allowAlways = false,
            ),
            status = Status.Sending,
        ),
    )

    /** Waiting on a question (F12): two questions, the first open. Hermes looked at the commits, then asked. */
    private const val RELEASE_SAYS = "I have the 14 changes since 0.1.0. Two things before I write:"

    private val release = listOf(
        TypedChatTurn(
            prompt = "Draft the release notes from the commits on main",
            tools = listOf(
                tool("rel-1", ToolCall.Kind.Terminal, "Run", "git log v0.1.0..main --oneline", "14 commits since v0.1.0"),
            ),
            reply = RELEASE_SAYS,
            timeline = listOf(TurnMark(at = 0, toolId = "rel-1"), TurnMark(at = RELEASE_SAYS.length)),
            question = TurnQuestion(
                requestId = "demo-question",
                question = "Which version is this release?",
                options = listOf("0.1.1", "0.2.0"),
                position = 1,
                total = 2,
            ),
            status = Status.Sending,
        ),
    )

    /**
     * A command that needed a password (F13), finished: Hermes said so, the password went for this session only, and
     * the turn went on. The prompt itself is not in the demo (see the top of the file).
     */
    private const val UPDATE_SAYS = "Nine packages can move. The upgrade needs your password."
    private const val UPDATE_DONE =
        "All nine packages moved and the dashboard restarted; it answers again. Nothing else on the server was touched."

    private val update = listOf(
        TypedChatTurn(
            prompt = "Update the home server and restart the dashboard",
            tools = listOf(
                tool("upd-1", ToolCall.Kind.Terminal, "Run", "apt list --upgradable", "9 packages can be upgraded"),
                tool("upd-2", ToolCall.Kind.Terminal, "Run", "sudo apt upgrade -y", "9 upgraded, 0 newly installed, 0 to remove"),
                tool("upd-3", ToolCall.Kind.Terminal, "Run", "systemctl restart karga-dashboard", "active since 18:02"),
            ),
            reply = "$UPDATE_SAYS\n\n$UPDATE_DONE",
            timeline = listOf(
                TurnMark(at = 0, toolId = "upd-1"),
                TurnMark(at = UPDATE_SAYS.length),
                TurnMark(at = UPDATE_SAYS.length + 2, toolId = "upd-2"),
                TurnMark(at = UPDATE_SAYS.length + 2, toolId = "upd-3"),
            ),
            status = Status.Complete,
        ),
    )

    /** A dictated request whose reply was interrupted (F06.07): Retry is offered. */
    private val trip = listOf(
        TypedChatTurn(
            prompt = "Plan a packing list for four days in Lisbon",
            source = PromptSource.Dictated(
                original = "plan a packing list for four days in lisbon",
                refinedText = "Plan a packing list for four days in Lisbon",
                cleanup = DictationCleanup.Refined,
            ),
            reply = "Here's a starting list: passport and boarding passes, a light jacket for the evenings, and comfortable shoes for the",
            status = Status.Interrupted,
        ),
    )
}
