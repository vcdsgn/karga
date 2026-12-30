package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
import com.karga.android.domain.SlashCommands
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboxLegacy
import com.karga.android.net.OutboundItem
import com.karga.android.net.OutboundMessage
import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaCommand
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaAttachment
import com.karga.android.ui.karga.chat.KargaSlashCatalog
import com.karga.android.ui.karga.chat.picturePreview
import com.karga.android.ui.karga.chat.toolInput
import com.karga.android.ui.karga.chat.toolInputLanguage
import com.karga.android.ui.karga.chat.toolOutput
import com.karga.android.ui.karga.chat.toolSubtitle
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.Saver

/** BL-24: the [TypedChatPort.storedChatFlow] of a port that has no chat of its own: none, for good. */
private val NO_STORED_CHAT = MutableStateFlow<String?>(null)

/**
 * BL-24: [TypedChatController.chatOnScreen], a [StateFlow] that holds no coroutine of its own: its value is read from
 * its two sources whenever it is asked, and a collector is given each change as it happens. The controller's scope stays
 * the caller's to end (a test's `runTest` scope must hold no job that never ends).
 */
private class ChatOnScreen(private val state: StateFlow<TypedChatState>, private val stored: StateFlow<String?>) : StateFlow<String?> {
    override val value: String? get() = state.value.openId ?: stored.value
    override val replayCache: List<String?> get() = listOf(value)

    /** A [StateFlow] never completes: its sources are StateFlows too, so the line after the collect is not reached. */
    override suspend fun collect(collector: FlowCollector<String?>): Nothing {
        combine(state.map { it.openId }.distinctUntilChanged(), stored) { open, own -> open ?: own }.distinctUntilChanged().collect(collector)
        throw CancellationException("a StateFlow never completes")
    }
}

/** One attachment staged for the next prompt (F19): its tile, and the reference the prompt carries once it is ready. */
internal data class StagedAttachment(
    val id: Int,
    val attachment: KargaAttachment,
    val ref: String?,
    /** karga-dev #21: where the server keeps an attached picture. `image.detach` names it, so the chip's cross can take it off there too. */
    val path: String? = null,
    /**
     * karga-dev #21: bytes that stayed on the phone. A picture is staged while a reply runs or a message waits, because
     * the server hands whatever it holds to whichever turn starts next, and a reply that continues by itself claims
     * them too. They go up right before their own message, so they travel with it and nothing else takes them.
     *
     * BL-12: on the wire of ids they stay after the upload too, until Hermes has the message: a path the server no longer
     * has asks for them again ([TypedChatPort.send]), on a Retry of the turn as on a send again under its id. After a
     * restart they are the outbox's file, read when they are needed ([HeldAttachment.bytes]).
     */
    val held: HeldAttachment? = null,
    /** BL-12: the type the server read from the picture's bytes, as `image.attach_bytes` answered: its submit names it by this and [path]. */
    val mime: String? = null,
    /**
     * BL-63: a file's bytes, kept from the moment it is added, as a picture's are ([held]) and apart from them: a send
     * puts up every picture that has [held] as a picture, and a file's reference is made in the chat it went up in. A
     * file that goes to another chat goes up again there, from these ([TypedChatController.forAnotherChat]).
     */
    val fileBytes: HeldAttachment? = null,
) {
    /** BL-12: the picture is on the server: the message's submit names it, as `{path, mime}`. */
    val onServer: Boolean get() = attachment.kind == KargaAttachKind.Image && path != null && mime != null
}

/**
 * What became of putting a staged picture or file up for its message (F19), as the port answers [TypedChatPort.attach].
 * BL-12: an upload lost with the connection is told apart from one the server would not take: the first picture is
 * still the phone's, and goes up inside its message's send.
 */
internal sealed interface AttachOutcome {
    /** The server took it: [ref] is the text reference for a file, and null for a picture, whose place on the server is [path] with its [mime]. */
    data class Up(val ref: String?, val path: String? = null, val mime: String? = null) : AttachOutcome

    /** The server would not take it (too large, not a picture): its tile is the failed-upload tile, and no message goes without it. */
    data object Refused : AttachOutcome

    /** No socket is up, or the upload was lost with the connection: nothing went up whole, and the bytes are still the phone's. */
    data object Lost : AttachOutcome
}

/**
 * A staged attachment's bytes, kept on the phone until its message goes (karga-dev #21). BL-12: they are in memory
 * for a picture staged in this run, and in a file of the outbox's for one a restart brought back ([MessageOutbox.bytes]):
 * read the first time they are needed, on io, never at the outbox's first load, and kept from then. Null when the file
 * is missing or short: the picture is then as one whose bytes were never kept.
 */
internal class HeldAttachment(val mime: String, private val file: suspend () -> ByteArray?) {
    constructor(mime: String, bytes: ByteArray) : this(mime, { bytes })

    private var read: ByteArray? = null

    /** The bytes, for the upload; null when the file that held them is gone. */
    suspend fun bytes(): ByteArray? = read ?: file().also { read = it }
}

/**
 * BL-11: a message's identity from the tap. [id] is the `submission_id` every send of the message goes out under, so
 * Hermes 1.0 answers a repeat with the same admission and a send whose answer was lost is made again without the
 * message running twice. [admitted] is true once Hermes said it has the message.
 */
internal data class Submission(val id: String, val admitted: Boolean)

/**
 * karga-dev #24, #21: a message typed while a reply ran or another message waited. It stays on the phone, in order,
 * with what was staged with it, and goes as the next turn when nothing runs. So two typed as two reach the bot as
 * two, and its pictures are attached right before it.
 *
 * BL-11: [id] is the message's identity from the tap ([Submission]), which it keeps wherever it goes. [wire] is the
 * text that went to Hermes the first time, when the message left the phone and its answer is not known (an entry of
 * the outbox that was Sent): it goes out again as it came, since Hermes answers a repeat under the same id with the
 * same admission only when the text is the same. Null for a message that never left the phone.
 */
internal data class WaitingMessage(
    val text: String,
    val source: PromptSource = PromptSource.Typed,
    val staged: List<StagedAttachment> = emptyList(),
    val id: String = "",
    val wire: String? = null,
)

/**
 * karga-dev #24: what waits, as the chat's preferences kept it before BL-11: each message's text, and the names of its
 * pictures. Read once more, for the move into the outbox; nothing is written in this shape any more. The bytes of a
 * picture were never kept there (the outbox keeps them since BL-12): one comes back marked [KargaAttachState.Failed]
 * with [KargaChatCopy.ATTACH_AGAIN].
 */
internal object KeptWaiting {
    /** Nothing that cannot be read: an old or damaged entry keeps nothing, and loses nothing that was on screen. */
    fun decode(json: String): List<WaitingMessage> = runCatching {
        (Json.parseToJsonElement(json) as? JsonArray)?.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val text = entry["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val pictures = (entry["pictures"] as? JsonArray)?.mapNotNull { picture ->
                val fields = picture as? JsonArray ?: return@mapNotNull null
                val name = fields.getOrNull(0)?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val size = fields.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val kind = fields.getOrNull(2)?.jsonPrimitive?.contentOrNull?.let { name -> KargaAttachKind.entries.firstOrNull { it.name == name } }
                    ?: return@mapNotNull null
                StagedAttachment(
                    id = 0,
                    attachment = KargaAttachment(name, size, kind, KargaAttachState.Failed(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN)),
                    ref = null,
                )
            }.orEmpty()
            WaitingMessage(text, PromptSource.Typed, pictures)
        }.orEmpty()
    }.getOrDefault(emptyList())
}

/**
 * BL-11: the message as the outbox keeps it: its text, what was staged with it (no bytes in the entry; BL-12: a
 * picture's are kept in a file of the outbox's, which [MessageOutbox.put] writes for it), and for a file the reference
 * Hermes gave it. BL-12: [OutboundItem.mime] is the type the picture goes up under: the server's once it answered, else
 * the one it was staged with.
 */
internal fun WaitingMessage.toOutbound(chat: String, server: String = "", bot: String = "", created: Long = System.currentTimeMillis()): OutboundMessage = OutboundMessage(
    id = id,
    chat = chat,
    server = server,
    bot = bot,
    wire = wire ?: "",
    shown = text,
    state = if (wire != null) OutboundMessage.State.Sent else OutboundMessage.State.Waiting,
    created = created,
    items = staged.map { item ->
        OutboundItem(item.attachment.name, item.attachment.size, item.attachment.kind.name, item.ref, item.path.takeIf { item.onServer }, item.mime ?: item.held?.mime)
    },
)

/**
 * BL-11: what an entry of the outbox says on screen. The text is what the person typed. A file is still Hermes' by
 * its reference and comes back Ready; a picture that left the phone with its place on the server comes back Ready with
 * it (BL-12), to go again under its id with the same list, where the wire names a message's pictures itself
 * ([namesPictures]); BL-12: a picture whose bytes the outbox kept ([OutboundItem.file], read through [read] when they are
 * needed, never at the outbox's first load) comes back Ready with them, to go up right before its message, and one that
 * left with its place keeps them too, for a path the server no longer has, and so does one that left with no place at all
 * on the wire of ids, a picture its send put up right before its prompt (the entry learns no place from that): it goes up
 * again right before its message. Any other picture's bytes are gone, so it is marked to be attached again.
 */
internal fun OutboundMessage.message(namesPictures: Boolean = true, read: (suspend (OutboundItem) -> ByteArray?)? = null): WaitingMessage = WaitingMessage(
    text = shown,
    staged = items.map { item ->
        val kind = KargaAttachKind.entries.firstOrNull { it.name == item.kind } ?: KargaAttachKind.File
        val picture = kind == KargaAttachKind.Image
        val onServer = picture && namesPictures && state == OutboundMessage.State.Sent && item.path != null && item.mime != null
        // BL-12: sent, on the wire of ids, with no place on the server: a picture its send put up right before its prompt, whose
        // place the entry never learned. It goes again with its message, as a waiting one's does
        val unplaced = picture && namesPictures && state == OutboundMessage.State.Sent && !onServer
        // BL-12: the bytes the outbox kept for this picture: a waiting one's, to go up right before its message on either wire,
        // one that left with its place on the server, for a path the server no longer has, or one a send put up itself
        val kept = if (picture && item.file != null && item.mime != null && read != null && (state == OutboundMessage.State.Waiting || onServer || unplaced)) {
            HeldAttachment(item.mime) { read(item) }
        } else {
            null
        }
        val tile = when {
            (!picture && item.ref != null) || onServer || kept != null -> KargaAttachState.Ready
            else -> KargaAttachState.Failed(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN)
        }
        StagedAttachment(id = 0, attachment = KargaAttachment(item.name, item.size, kind, tile), ref = item.ref, path = item.path.takeIf { onServer }, mime = item.mime.takeIf { onServer }, held = kept)
    },
    id = id,
    wire = wire.takeIf { state == OutboundMessage.State.Sent },
)

/**
 * BL-11: what an older version kept in the preferences for its chats, for the outbox's first load ([OutboxLegacy]):
 * each message an entry of its chat, Waiting, with an identity of its own and the paired server's host, so that
 * unpairing removes them. The keys go with it once the file holds what they kept. Nothing is kept in the preferences
 * after this.
 */
internal class KeptInPreferences(
    private val prefs: android.content.SharedPreferences,
    private val server: () -> String,
    private val moved: String = "waiting_messages.moved",
    private val now: () -> Long = { System.currentTimeMillis() },
) : OutboxLegacy {
    private fun keys() = prefs.all.keys.filter { it.startsWith("waiting_messages.") && it != moved }

    override fun pending(): Boolean = !prefs.getBoolean(moved, false)

    override fun read(): List<OutboundMessage> = keys().flatMap { key ->
        prefs.getString(key, null)?.let(KeptWaiting::decode).orEmpty().map { message ->
            message.toOutbound(key.removePrefix("waiting_messages."), server = server(), created = now())
        }
    }.map { if (it.id.isEmpty()) it.copy(id = com.karga.android.net.FileMessageOutbox.freshId()) else it }

    override fun done() {
        prefs.edit().apply { keys().forEach(::remove) }.putBoolean(moved, true).apply()
    }
}

/** The reason a refused attachment shows on its tile (F19.06). Copy pending Figma; a decision to confirm. */
internal const val ATTACH_FAILED_REASON = "Could not attach. Try again."

/**
 * BL-12: the most pictures Hermes takes with one message (`admit_attachments`). Where the server queues pictures itself
 * it refuses the next upload at ten; on the wire of ids it keeps every upload, so the chip refuses the eleventh as the
 * server refuses it there.
 */
internal const val MAX_PICTURES = 10

/** BL-06: the rule, as a debug build of the app checks every change of the chat's state against it. */
internal const val OWN_THREAD_RULE = "The chat's state changes on one thread only, and this change came from another thread"

/**
 * What came of opening a stored chat (F17), the one answer of [TypedChatPort.openChat] and [TypedChatPort.history]: one
 * operation, one result. Before, "no turns" stood for every outcome, so a chat with no messages read as one that could
 * not be opened, and a missing connection as a chat that was empty.
 */
internal sealed interface ChatOpen {
    /**
     * The chat is open on the server and is the current one; [turns] is its transcript, which can be empty. BL-11:
     * [ids] is what the answer said of the chat's messages by identity; null on a wire that lists none.
     */
    data class Opened(val turns: List<TypedChatTurn>, val ids: Gateway.ResumeIds? = null) : ChatOpen

    /** The server refused the chat, or did not answer: [reason] is its own words, null when it said nothing. Nothing changed. */
    data class Failed(val reason: String?) : ChatOpen

    /** There was no connection to ask. Nothing changed; the chat is asked for once the connection is up. */
    data object NotConnected : ChatOpen

    /** [TypedChatPort.history]: the phone holds no stored chat, so there is nothing to restore. */
    data object None : ChatOpen
}

/** The context counters for this chat (F21), from session.usage. A null field is unknown, and nothing is guessed. */
internal data class ContextUsage(val model: String, val used: Long?, val max: Long?, val percent: Int?, val compressions: Int)

/**
 * BL-65: how the compression of the chat on screen ended (F21.03, F21.04). [Done]: Hermes committed a summary in
 * place of the older turns; [before] and [after] are the context counters read before and after, when both are known,
 * and [removed] the turns the server says it summarized, where its wire says so: the row shows what is known, never
 * a guess. [Noop]: nothing to compress, nothing written. [Busy]: a reply runs in the chat. [Failed]: Hermes refused or
 * could not, in [words] when it gave any. [Unconfirmed]: the answer was lost; nothing is claimed and nothing is sent
 * again by itself.
 */
internal sealed interface ContextCompression {
    data class Done(val before: Long?, val after: Long?, val removed: Int?) : ContextCompression
    data object Noop : ContextCompression
    data object Busy : ContextCompression
    data class Failed(val words: String?) : ContextCompression
    data object Unconfirmed : ContextCompression
}

/** The models the server can use (F18.02): the model this chat uses now, and the rows the sheet lists. */
internal data class ModelChoices(
    val current: String,
    /** The slug of the provider the chat uses now (empty when the server did not say). */
    val provider: String = "",
    val rows: List<ModelChoiceRow>,
    /** The providers the menu opens on, each with its own models (F18.02: provider, then its models). */
    val providers: List<ModelChoiceProvider> = emptyList(),
)

/** One provider in the menu, with the models it offers. */
internal data class ModelChoiceProvider(val slug: String, val name: String, val models: List<String>, val isCurrent: Boolean)

/** One model the server can use, with the provider it belongs to. */
internal data class ModelChoiceRow(val model: String, val providerSlug: String, val providerName: String)

/** The result of a model switch for this chat (F18.03). */
internal sealed interface ModelSwitch {
    /** This chat uses [model] now, or from its next message when [deferred] (a reply is still running). */
    data class Switched(val model: String, val deferred: Boolean) : ModelSwitch

    /** The server asks first (a model with unusually high known pricing). The app shows the server's text and does not switch. */
    data class NeedsConfirmation(val message: String) : ModelSwitch

    /** The server refused the switch (for example, unknown model or managed setting). */
    data class Refused(val reason: String? = null, val detail: String? = null) : ModelSwitch

    /**
     * No answer: the socket was not there, or the reply was lost. The switch may have landed, so nothing is claimed
     * (not a refusal either); the chat reads the server again when the connection is back.
     */
    data object Unconfirmed : ModelSwitch
}

/**
 * The server's answer to a setting change (the reasoning switch, the effort pick). A refusal is a refusal; a reply
 * that did not come is [Unconfirmed], never a refusal: the frame may have landed, so the switch stays where it was
 * put and the setting is sent again and read back when the connection is back.
 */
internal sealed interface SettingResult {
    /** The server took it. */
    data object Taken : SettingResult

    /** The server refused it. */
    data object Refused : SettingResult

    /** No answer (no socket, a lost reply, a dropped connection). */
    data object Unconfirmed : SettingResult
}

/** One scheduled job the server lists for automations (F22): its schedule, its last and next run, and whether it is held. */
internal data class AutomationJob(
    val id: String,
    val name: String,
    val schedule: String,
    val prompt: String,
    val enabled: Boolean,
    val paused: Boolean,
    val nextRun: String?,
    val lastRun: String?,
    val lastStatus: String?,
    val deliver: String?,
    /** Why the last run failed, and why its result did not arrive, in Hermes' words; null when neither. */
    val lastError: String? = null,
    val deliveryError: String? = null,
)

/** A place an automation can report to, as the server lists it: [ready] when a job can reach it today. */
internal data class DeliveryTarget(val id: String, val name: String, val ready: Boolean)

/** What became of a change of where an automation reports to. */
internal sealed interface DeliveryChange {
    /** Hermes stored [deliver]. */
    data class Saved(val deliver: String) : DeliveryChange

    /** Hermes would not, or the job is gone. */
    data object Refused : DeliveryChange

    /** No answer: it may have been stored. */
    data object Unconfirmed : DeliveryChange
}

/** What the server answered to "restart Hermes". */
internal enum class HermesRestart { Started, Refused, OldServer, Unconfirmed }

/** How the restart goes: running, then the exit code of the command that did it. */
internal data class HermesRestartStatus(val running: Boolean, val exitCode: Int?)

/** Saves a job across an activity recreate: a theme change at sunset must not close the detail the user is reading. */
internal val AutomationJobSaver: Saver<AutomationJob?, Any> = listSaver(
    // Compose saves the current value even when it is null: nothing open saves as nothing and restores as nothing.
    save = { job -> job?.let { listOf(it.id, it.name, it.schedule, it.prompt, it.enabled, it.paused, it.nextRun.orEmpty(), it.lastRun.orEmpty(), it.lastStatus.orEmpty(), it.deliver.orEmpty(), it.lastError.orEmpty(), it.deliveryError.orEmpty()) }.orEmpty() },
    restore = { if (it.isEmpty()) null else AutomationJob(it[0] as String, it[1] as String, it[2] as String, it[3] as String, it[4] as Boolean, it[5] as Boolean, (it[6] as String).ifEmpty { null }, (it[7] as String).ifEmpty { null }, (it[8] as String).ifEmpty { null }, (it[9] as String).ifEmpty { null }, (it[10] as String).ifEmpty { null }, (it[11] as String).ifEmpty { null }) },
)

/**
 * What the chat shows about the connection to the server (todo #134). [Connecting] is a connection being made before
 * this run was ever online; [Reconnecting] one made after a loss (V, 2026-11-26).
 */
internal enum class ConnectionNote { Online, Connecting, Reconnecting, Unreachable }

/** One memory provider Hermes lists (F23, Memory tab): its name, what it does, and its state. Any provider, not only one. */
internal data class MemoryProviderRow(val name: String, val description: String, val available: Boolean, val configured: Boolean, val status: String)

/** Hermes memory: the active provider (blank for the built-in memory), the providers, and the built-in file sizes in bytes. */
internal data class MemoryStatus(val active: String, val providers: List<MemoryProviderRow>, val builtinFiles: Map<String, Long>)

/** One toolset the server lists (F23, Tools tab): its name, what it is for, how many tools it has, and whether it is on. */
internal data class ToolsetSummary(val name: String, val description: String, val toolCount: Int, val enabled: Boolean, val label: String = name)

/** One MCP server the server reports (F23, MCP tab): its runtime state, read only. */
internal data class McpServerRow(val name: String, val transport: String, val tools: Int, val connected: Boolean, val needsAuth: Boolean, val disabled: Boolean)

/**
 * The skills the server lists, grouped by category (F23, Skills tab). [known] has what a karga-core with the switches
 * says of each: what it is for, and whether it is on. Empty from an older one, whose list gives names only.
 */
internal data class SkillGroup(val category: String, val names: List<String>, val known: Map<String, SkillState> = emptyMap())

internal data class SkillState(val description: String, val enabled: Boolean)

/**
 * One stored chat in the drawer (F17): its id, the title shown, when it started (unix seconds), and when it was last
 * active when the server says (karga-dev #26): the drawer's groups go by a chat's last activity, and by its start
 * when the server names none.
 */
internal data class ChatSummary(val id: String, val title: String, val startedAt: Double, val pin: ChatPinState? = null, val lastActiveAt: Double? = null)

internal data class ChatPinState(val pinned: Boolean, val revision: Long, val endpoint: String)

internal sealed interface ChatPinResult {
    data class Confirmed(val state: ChatPinState) : ChatPinResult
    data object Unavailable : ChatPinResult
    data object Rejected : ChatPinResult
    data object Unconfirmed : ChatPinResult
}

/** The result of asking Hermes to render a chat as redacted Markdown (K34). The phone writes the file. */
internal sealed interface ChatExportResult {
    data class Rendered(val filename: String, val markdown: String) : ChatExportResult
    data object Unavailable : ChatExportResult
    data object Rejected : ChatExportResult
    data object Unconfirmed : ChatExportResult
}

/** Hermes's own verdict on a schedule string (K35), straight from its `parse_schedule`. */
internal sealed interface ScheduleVerdict {
    /** [kind] is `once`, `interval` or `cron`; [summary] is what the review shows the user. */
    /** [expr] is Hermes's own schedule string (a cron expression or ISO timestamp), shown verbatim. */
    data class Parsed(val kind: String, val summary: String, val expr: String = "") : ScheduleVerdict
    /** Hermes refused the string; [reason] is its own message, shown verbatim. Save stays disabled. */
    data class Unparsable(val reason: String) : ScheduleVerdict
    data object Unavailable : ScheduleVerdict
}

/** Saves Hermes's verdict with the draft it judges: after a recreate the review shows it again instead of re-asking. */
internal val ScheduleVerdictSaver: Saver<ScheduleVerdict?, Any> = listSaver(
    save = { verdict ->
        when (verdict) {
            null -> emptyList()   // Compose saves the current value even when it is null
            is ScheduleVerdict.Parsed -> listOf("parsed", verdict.kind, verdict.summary, verdict.expr)
            is ScheduleVerdict.Unparsable -> listOf("unparsable", verdict.reason)
            ScheduleVerdict.Unavailable -> listOf("unavailable")
        }
    },
    restore = {
        when (it.firstOrNull()) {
            "parsed" -> ScheduleVerdict.Parsed(it[1] as String, it[2] as String, it[3] as String)
            "unparsable" -> ScheduleVerdict.Unparsable(it[1] as String)
            else -> ScheduleVerdict.Unavailable
        }
    },
)

internal sealed interface ChatRenameResult {
    data class Renamed(val title: String) : ChatRenameResult
    data object Unavailable : ChatRenameResult
    data object Rejected : ChatRenameResult
    data object Unconfirmed : ChatRenameResult
}

/**
 * BL-24: how the delete of a stored chat ended. [Deleted] is what the server confirmed, or that the chat is not there
 * any more: the controller leaves the screen on it, and nothing else. [Busy]: Hermes is in the chat (a turn runs or waits
 * there) and refused; the person can try again. [Rejected]: nothing was written. [Unconfirmed]: the answer was lost; the
 * same key sends the same write again.
 */
internal sealed interface ChatDeleteResult {
    data object Deleted : ChatDeleteResult
    data object Busy : ChatDeleteResult
    data object Rejected : ChatDeleteResult
    data object Unconfirmed : ChatDeleteResult
}

/**
 * BL-25: what a read of the drawer's chat list answered. [Rows] are the chats, newest first; [Rows.whole] is false when a
 * page after the first, or one of the two feeds, failed, so chats may be missing. [Failed]: nothing was read — no
 * connection, a failure, a client replaced meanwhile, a refusal that left nothing. A store with no chats is [Rows] with
 * none, whole.
 */
internal sealed interface ChatListRead {
    data class Rows(val rows: List<ChatSummary>, val whole: Boolean = true) : ChatListRead
    data object Failed : ChatListRead
}

internal sealed interface ChatBranchResult {
    data class Created(val storedId: String) : ChatBranchResult
    data object Unsupported : ChatBranchResult
    data object Rejected : ChatBranchResult
    data object Unconfirmed : ChatBranchResult
}

/** UI seam only. These events are not Karga Server or Hermes wire DTOs. */
internal fun interface TypedChatPort {
    /** Sends the draft as the next message; the reply streams back as updates. */
    fun send(text: String): Flow<TypedChatUpdate>

    /**
     * Sends the draft with the pictures that go with it (F19.05). The port keeps each picture's thumbnail with the row
     * the server files the message under, so the reopened chat draws the pill again. A port that keeps none sends the
     * text alone.
     */
    fun send(text: String, pictures: List<SentPicture>): Flow<TypedChatUpdate> = send(text)

    /**
     * Sends the draft under the message's own id ([Submission.id]; BL-11). On Hermes 1.0 the port submits the frame
     * under that `submission_id` and keeps it through every retry, a dropped socket and a lost answer, waiting for the
     * connection for as long as the turn is wanted; it says so with [TypedChatUpdate.Unsent] and
     * [TypedChatUpdate.Admitted]. A port that knows no ids sends as [send] does.
     */
    fun send(text: String, pictures: List<SentPicture>, id: String): Flow<TypedChatUpdate> = send(text, pictures)

    /**
     * BL-12: [send] under the message's id with what was staged with it: the pictures that are on the server for it
     * ([StagedAttachment.onServer]) and those whose bytes are still on the phone ([StagedAttachment.held], not up: added
     * with no connection, behind a reply, or brought back by a restart), each with its bytes. The port puts the latter up
     * inside the send, once the connection is up, right before the submit that names them, and never sends the text
     * without them: a picture the server will not take ends the send with [TypedChatUpdate.PicturesRefused]. A port that
     * knows no ids sends as [send] does.
     */
    fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> = send(text, pictures, id)

    /** Answers a pending approval. False when the answer could not be delivered, so the card stays pending. */
    fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean = false

    /** Answers a question Hermes asked (F12). An empty answer skips it. False when it could not be delivered. */
    fun answerQuestion(requestId: String, answer: String): Boolean = false

    /** Answers a secret or password Hermes asked for (F13). An empty value declines. False when it was not delivered. */
    fun answerSecret(requestId: String, value: String): Boolean = false

    /** Asks Hermes to stop the running turn (F06.04). False when the request could not be sent. */
    suspend fun interrupt(): Boolean = false

    /** karga-dev #21: takes an attached picture off the server's session (`image.detach`). False when the server could not be told. */
    suspend fun detach(path: String): Boolean = false

    /**
     * Steers the running turn with a message sent during it (F14): Hermes adds it after the next tool call, without
     * stopping the turn. [SteerResult.NotRunning] when no turn is running on the server.
     */
    suspend fun steer(text: String): SteerResult = SteerResult.NotRunning

    /** Karga chats for the drawer (F17), newest first, or that they could not be read ([ChatListRead.Failed]; BL-25). */
    suspend fun chats(): ChatListRead = ChatListRead.Rows(emptyList())

    /**
     * BL-26: the bot's chats whose title or id holds [query], as the server searches them, newest first; no match is
     * [ChatListRead.Rows] with none. Failed where the server does not search: a wire without the session authority, a
     * refusal, no connection.
     */
    suspend fun searchChats(query: String): ChatListRead = ChatListRead.Failed

    /** Opens a stored chat and says what came of it (F17, [ChatOpen]). A port that keeps no chats answers [ChatOpen.Failed]. */
    suspend fun openChat(id: String): ChatOpen = ChatOpen.Failed(null)

    suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult = ChatRenameResult.Unavailable

    suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult = ChatPinResult.Unavailable

    /** Asks Hermes to render a stored chat as redacted Markdown for the phone to save (K34). */
    suspend fun exportChat(chat: ChatSummary): ChatExportResult = ChatExportResult.Unavailable

    /** Copies a stored chat on Hermes without switching away from the current chat (F17.04). */
    suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = ChatBranchResult.Unsupported

    /**
     * BL-21: whether the wire can branch a chat at one reply, which is a write on Hermes 1.0's session authority
     * (`session.mutate`) that names the reply's row. False on the older wire, and until the gateway's first frame is in.
     */
    fun branchesAtRows(): Boolean = false

    /**
     * BL-21: copies the chat up to the reply the server keeps as [row] into a new chat, and answers as [branchChat]
     * does: the child's id, or why not. [requestKey] names the attempt: one whose answer was lost is sent again word
     * for word when the person tries again, and the port keeps it until it is answered.
     */
    suspend fun branchAt(row: Long, requestKey: String): ChatBranchResult = ChatBranchResult.Unsupported

    /**
     * Deletes a stored chat (F17.05, BL-24) and answers how it ended ([ChatDeleteResult]). [requestKey] names the attempt, as
     * [renameChat]'s does: one whose answer was lost is sent again word for word under the same key, and the port keeps
     * it until it is answered. Rejected when the port cannot delete.
     */
    suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult = ChatDeleteResult.Rejected

    /** A Hermes setting, read only (Settings, F24). Null when it cannot be read. */
    /**
     * Writes Hermes's `approvals.mode` for the connected profile the way Hermes Desktop writes it (`config.set`):
     * persistent, for every chat on that server. `manual`, `smart` or `off`.
     * true: the server reports the new mode; false: it refused; null: no reply.
     */
    suspend fun setApprovalMode(mode: String): Boolean? = null
    suspend fun setting(key: String): String? = null

    /** Stages a file or photo for the next prompt (F19): what became of it ([AttachOutcome]); [AttachOutcome.Refused] for a port that stages nothing. */
    suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome = AttachOutcome.Refused

    /** The context counters for this chat (F21), read only. Null when they cannot be read. */
    suspend fun contextUsage(): ContextUsage? = null

    /** The model Hermes is set to use, read without a chat (top bar title). Null when it cannot be read. */
    suspend fun defaultModel(): String? = null

    /** The models the server can use, for the model sheet (F18.02). Null when they cannot be read. */
    suspend fun modelChoices(): ModelChoices? = null

    /** Switches this chat's model (F18.03). Null when the server did not take it. */
    suspend fun switchModel(model: String, providerSlug: String, effort: String? = null, confirm: Boolean = false): ModelSwitch? = null

    /** The reasoning effort Hermes is set to use for new chats (F18.05), as the server names it, read without a chat. Null when unknown. */
    suspend fun defaultReasoningEffort(): String? = null

    /**
     * Makes [model] and [effort] the default for new chats (F18.05–F18.07): one write, the way Hermes'
     * `/model --global` saves both. [confirm] answers the server's guard for an expensive model. Null when the
     * server did not take it.
     */
    suspend fun setDefaultModel(model: String, providerSlug: String, effort: String? = null, confirm: Boolean = false): ModelSwitch? = null

    /** The reasoning effort this chat uses (F18.02), as the server names it. Null when unknown. */
    suspend fun reasoningEffort(): String? = null

    /** Sets this chat's reasoning effort (F18.02): what the server did with it. */
    suspend fun setReasoningEffort(effort: String): SettingResult = SettingResult.Refused

    /** The stored session the open chat's `MEDIA:` files are claimed under (karga-core media relay). */
    suspend fun mediaSessionId(): String? = null

    /** Hermes' `display.show_reasoning`: whether reasoning is streamed to clients at all. Null when unknown. */
    suspend fun showReasoning(): Boolean? = null

    /** Turns reasoning streaming on or off on the server (`/reasoning show|hide`): what the server did with it. */
    suspend fun setShowReasoning(show: Boolean): SettingResult = SettingResult.Refused

    /** Compresses the older turns of the chat on screen (F21.03, BL-65): how it ended ([ContextCompression]). */
    suspend fun compressContext(): ContextCompression = ContextCompression.Failed(null)

    /** Slash commands that match a draft starting with a slash (F20). Empty when there is nothing to offer. */
    suspend fun commandsFor(text: String): List<KargaCommand> = emptyList()

    /** Hermes' catalog of commands for this chat (F20, `commands.catalog`): which a chat client may run. Null when it cannot be read. */
    suspend fun commandCatalog(): KargaSlashCatalog? = null

    /** Runs a slash command the way Hermes Desktop does (F20). Null when Hermes could not be asked at all. */
    suspend fun runCommand(typed: String): SlashCommands.Outcome? = null

    /** The chat's goal as Hermes prints it for `goal status` (F20.04). Null when it cannot be read. */
    suspend fun goalStatus(): String? = null

    /** The lines Hermes streams about the chat's goal while it replies (`status.update`, kind `goal`). */
    val goalLines: Flow<String> get() = emptyFlow()

    /** The server's scheduled jobs for the automations list (F22), read only. Null when they cannot be read. */
    suspend fun automations(): List<AutomationJob>? = null

    /** Pauses or resumes one scheduled job by its name (F22). False when the server did not confirm it. */
    suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean = false

    /** Removes one scheduled job by its id. False when the server refused it; null when no answer came. */
    suspend fun deleteAutomation(jobId: String): Boolean? = false

    /** The places a job of the bot on screen may report to. Null when no answer came; empty when the server is too old to change them. */
    suspend fun deliveryTargets(): List<DeliveryTarget>? = null

    /** Sends the results of a job of the bot on screen to [deliver], Hermes' comma list. */
    suspend fun setAutomationDelivery(jobId: String, deliver: String): DeliveryChange = DeliveryChange.Refused

    /** Restarts Hermes' gateway (K86), asked for by the person; [hermesRestartStatus] says how it goes. */
    suspend fun restartHermes(): HermesRestart = HermesRestart.OldServer

    /** Null when no answer came. */
    suspend fun hermesRestartStatus(): HermesRestartStatus? = null

    /** K35: Hermes's own verdict on a schedule string, for the review screen. */
    suspend fun parseSchedule(text: String): ScheduleVerdict = ScheduleVerdict.Unavailable

    /**
     * K35: creates a job with `cron.manage add`. The caller has already shown the review and obtained an
     * explicit Save. False when the server refused; null when the reply was lost (NEVER replay blindly:
     * `add` has no idempotent receipt, so a lost reply may already have created the job).
     */
    suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = false

    /** The skills the server lists, by category (F23), read only. Null when they cannot be read. */
    suspend fun skills(): List<SkillGroup>? = null

    /** The toolsets the server lists (F23, Tools tab), read only. Null when they cannot be read. */
    /** The toolsets of [profile] as `hermes tools` lists them (the app and terminal agent's checklist). */
    suspend fun toolsets(profile: String? = null): List<ToolsetSummary>? = null

    /** Turns a toolset on or off for new chats (Hermes' `tools.configure`, as `/tools` and Desktop do). Null when not answered. */
    suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? = null

    /** Turns a skill of the bot on screen on or off for new chats. False when refused, null when not answered. */
    suspend fun setSkillEnabled(name: String, enabled: Boolean): Boolean? = null

    /** The same for one of its MCP servers. */
    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Boolean? = null

    /** Hermes memory status (F23, Memory tab), read only. Null when it cannot be read. */
    suspend fun memory(): MemoryStatus? = null

    /** The MCP servers and their runtime state (F23, MCP tab), read only. Null when they cannot be read. */
    suspend fun mcpServers(): List<McpServerRow>? = null

    /** The connection to the server as the chat shows it (todo #134). */
    fun connection(): Flow<ConnectionNote> = flowOf(ConnectionNote.Online)

    /**
     * What the server said about the open chat after each reconnect. A reply's end can be sent while the phone has
     * no socket (asleep, in another app), and the live stream never hears it; this is how the chat learns it anyway.
     */
    val resyncs: Flow<ChatResync> get() = emptyFlow()

    /**
     * The turns of the open chat that this phone did not start, live (M2.0): a turn another device started while the
     * chat is open here, or one the phone joined. Delivered while collected; a port without it shows nothing of them
     * until the next resync.
     */
    fun watch(): Flow<TypedChatUpdate> = emptyFlow()

    /**
     * The earlier turns of the stored chat, so a restart shows the conversation again (F06): what came of reading it
     * ([ChatOpen]). A port with no stored chat answers [ChatOpen.None].
     */
    suspend fun history(): ChatOpen = ChatOpen.None

    /**
     * The screen has left its chat for a new one: from this moment no chat is current, until one is opened or a send
     * opens one. Synchronous, and called before the screen shows the new chat: a read for the chat on screen that
     * fires then finds no session, while [forgetSession]'s clearing of the last chat's record is still on its way.
     */
    fun leaveChat() {}

    /** Forgets the stored chat, so the next send starts a new one. */
    suspend fun forgetSession() {}

    /**
     * BL-11: [message] waits in the chat on screen (Flow 44). The port keeps it in its outbox, so that it is there
     * again when the chat is reopened or the app runs again, until it goes, or is taken back ([drop]).
     */
    suspend fun keep(message: WaitingMessage) {}

    /** BL-11: nothing goes out for the message [id] again unless the person sends it again (Edit, Stop): its entry leaves the outbox. */
    suspend fun drop(id: String) {}

    /**
     * BL-11: what the outbox holds for the chat on screen, oldest first, a message that left the phone without a known
     * answer ([HeldMessage.sent]) before the ones that never left. Empty without an outbox. BL-12: a picture whose bytes
     * the outbox kept comes with them ([StagedAttachment.held]), read when they are needed, never by this read.
     */
    suspend fun held(): List<HeldMessage> = emptyList()

    /** BL-95: a reply on screen lacked [letters] when it ended and has them now. For the log: how they get lost is not known. */
    fun madeWhole(letters: Int) = Unit

    /**
     * BL-11: the stored id of the chat on screen as the server knows it: the one opened, the one a launch restored, or
     * the one this phone's first message started. Null when the chat on screen does not exist on the server (a new chat
     * nothing was sent into): only then does New chat over it lose what waits there.
     */
    fun storedChat(): String? = null

    /**
     * BL-70: the cards the open chat waits for now. Asked as a chat that was loading comes on screen: a card that was
     * said meanwhile found no turn to stand on, and is said only once.
     */
    fun openCards(): List<TypedChatUpdate> = emptyList()

    /**
     * BL-24: [storedChat] as it changes, for the chat list's mark ([TypedChatController.chatOnScreen]): a chat a launch
     * restored is on screen with no id of the screen's own, and so is a new chat until its first message gives it one.
     * A port with a chat of its own overrides this, and [storedChat] reads the same value.
     */
    val storedChatFlow: StateFlow<String?> get() = NO_STORED_CHAT

    /**
     * BL-11: whether a send goes again under an id on the wire the client has (a session authority: Hermes answers a
     * repeat with the same admission). False on the older wire, where nothing is sent again under an id and Retry is a
     * new message; null when the app has no client yet, when the id is kept and the port decides once one is up.
     */
    fun repeatsUnderId(): Boolean? = true
}

/** BL-11: a message the outbox holds for the chat on screen: what it says, and whether it left the phone already. */
internal data class HeldMessage(val message: WaitingMessage, val sent: Boolean)

/**
 * The open chat as the server holds it, read after a reconnect (`session.resume`). [turns] is null when the server
 * could not say (its backend restarted); [running] is whether a reply is still going there. [askedAt] is when the
 * server was asked ([System.nanoTime]): a turn begun after that is not the one the answer is about.
 */
internal data class ChatResync(
    val turns: List<TypedChatTurn>?,
    val running: Boolean,
    val askedAt: Long,
    /** The prompt of the turn running on the server, when it says so (a join or a turn another device started). */
    val runningPrompt: String? = null,
    /** The prompt the server still holds in the queue, when it says so. */
    val queuedPrompt: String? = null,
    /**
     * What the server still waits for in the running turn (karga #22): the cards of the requests it lists as open,
     * put on the running turn as the screen takes these rows. A question is in no transcript, so the rows of a chat
     * re-attached after a reconnect showed its running turn with nothing to answer. Null says the port learned
     * nothing about them, and the screen keeps the cards it has.
     */
    val waiting: List<TypedChatUpdate>? = null,
    /**
     * BL-11: what the answer said of the chat's messages by identity: the admissions not over yet, and the id each row's
     * prompt was sent under. Null on a wire that lists none, where the screen is put right by text, as before.
     */
    val ids: Gateway.ResumeIds? = null,
    /**
     * BL-11: for each of [turns], the submissions its prompt's row was sent under, aligned with the turns (the rows'
     * messages are not: a turn is two or more of them). Null where [ids] is.
     */
    val turnIds: List<List<String>>? = null,
)

/** What the server did with a message sent during a reply (F14). */
internal enum class SteerResult { Queued, NotRunning, Failed }

internal sealed interface TypedChatUpdate {
    /** Reply text as it streams. [offset] is the text's place in the whole reply when the server says so (M2.0). */
    data class Delta(val text: String, val offset: Int? = null) : TypedChatUpdate
    /**
     * The reply as the server finished it (`message.complete`'s text; karga #29), for a turn that streamed none of
     * it: a turn the bot started on its own can go out as one final send, with no piece before it. It goes before
     * [Complete]. The text of a turn with commentary beside tool calls is its last part alone. Onto a reply that
     * streamed it is taken only where that lacks pieces of it (BL-95, [wholeBy]).
     */
    data class Reply(val text: String) : TypedChatUpdate
    /**
     * BL-21: the server's row of the running turn's reply as its end came in (`message.complete`'s
     * `persisted_turn.final_assistant_row_id`), before [Complete]. Taken by a running turn only: one that is not
     * running has its row from the rows, or none.
     */
    data class ReplyRow(val row: Long) : TypedChatUpdate
    data object Complete : TypedChatUpdate
    /**
     * The turn ended in an error (karga-dev #13): Hermes gave up retrying its provider, or something else failed.
     * [reason] is its own words for it (`error` / `failure_reason` / `warning`), null when it said nothing. BL-12:
     * [picturesGone] when the message named pictures the server no longer holds and the phone had no bytes to put up
     * again: the turn's tiles say to attach them again.
     */
    data class Failed(val reason: String?, val picturesGone: Boolean = false) : TypedChatUpdate
    /**
     * Hermes is waiting on its provider (karga-dev #13): a rate-limit retry, a reconnect after silence, a fallback
     * model. Its own line, shown live in place of "Thinking"; an empty [text] clears it (the wait is over).
     */
    data class Waiting(val text: String) : TypedChatUpdate
    /**
     * A turn of the open chat started (M2.0): [own] when this phone submitted it, else another device did and the
     * port says which turn it is, with the prompt and the reply so far as the server holds them. BL-11: [sentAs] is
     * the id the prompt went out under, when the port learned it; the rows find the turn by it.
     */
    data class TurnStarted(val turnId: String, val prompt: String, val replySoFar: String, val own: Boolean, val sentAs: String? = null) : TypedChatUpdate
    /** An approval answer Hermes did not take (M2.0, A2): the card is pending again. */
    data class AnswerRefused(val requestId: String) : TypedChatUpdate
    /** A line above the composer for the turn's own account (BL-07: the message went into a new chat), as [TypedChatState.composerNote]s are. */
    data class ComposerNote(val text: String) : TypedChatUpdate
    /** The agent asks before it runs a command (F11.01). The card stays until the user answers. */
    data class ApprovalAsked(val approval: TurnApproval) : TypedChatUpdate
    /** Hermes asks a question during the turn (F12.01). It waits until the user answers. */
    data class QuestionAsked(val question: TurnQuestion) : TypedChatUpdate
    /** Hermes asks for a secret or a password during the turn (F13). It waits until the user answers. */
    data class SecretAsked(val secret: TurnSecret) : TypedChatUpdate
    /** Hermes' background review summary ("💾 Self-improvement review: …"). It can arrive after the reply has completed. */
    data class ReviewNotice(val text: String) : TypedChatUpdate
    /** Hermes withdrew a request (timed out, answered elsewhere): its card leaves the turn; it can no longer be answered. */
    data class Withdrawn(val requestId: String) : TypedChatUpdate
    /** Reasoning text as it streams (F10.02). The row reads "Thinking" until the reply text starts. */
    data class ReasoningDelta(val text: String) : TypedChatUpdate
    /** The reasoning phase ended [seconds] after it started, when the reply text began ("Thought for 6s"). */
    data class ReasoningFinished(val seconds: Long) : TypedChatUpdate
    /** A tool call started (F10.01): a running row, carrying the call's input for the detail it opens once it is done or stopped (BL-22). */
    data class ToolStarted(val call: ToolCall) : TypedChatUpdate
    /**
     * A tool call finished (F10.03): its row settles with [detail], the call's input and what came back as its complete
     * said ([`toolDetailFromComplete`]); one that carries none leaves what the row holds, the input its start brought.
     */
    data class ToolFinished(val id: String, val detail: ToolDetail?) : TypedChatUpdate
    /**
     * BL-11: the message has not reached Hermes, and the port waits for the connection to send it: the turn is drawn
     * as a message that waits (F44's look, its own line), with no working line and no Stop. It becomes the normal
     * turn when Hermes has it ([Admitted]) or the turn starts.
     */
    data object Unsent : TypedChatUpdate
    /** BL-11: Hermes has the message: a repeat of its send will be answered with the same admission. [id] is its submission id. */
    data class Admitted(val id: String) : TypedChatUpdate
    /**
     * BL-11: the message is sent as a new one, under [id], because the chat it was typed in is gone (BL-07): the turn
     * takes that identity from here.
     */
    data class Resent(val id: String) : TypedChatUpdate
    /**
     * BL-12: the server would not take the message's picture [name] as its send put it up: the turn does not stay. The
     * message is the composer's again, that picture as the failed-upload tile, with the line that says so, as a picture
     * refused before its message was; nothing goes out for it, and its entry leaves.
     */
    data class PicturesRefused(val name: String) : TypedChatUpdate
}

/** The user's answer to an approval: once, for the session, always, or deny (F11). */
internal enum class TurnApprovalAnswer { Once, Session, Always, Deny }

/** One question Hermes asked on a turn. [answer] is null while it waits; "" means it was skipped. */
internal data class TurnQuestion(
    val requestId: String,
    val question: String,
    val options: List<String>,
    val answer: String? = null,
    /** This question's place in Hermes's set (it asks 1-5): the first of one for a lone question. */
    val position: Int = 1,
    val total: Int = 1,
) {
    /** The card keeps its selection per question. In a set every question shares the request id, so that alone is not a key. */
    val key: String get() = "$requestId#$position"
}

/** Which masked input Hermes asked for: a secret Hermes saves, or the administrator password (F13). */
internal enum class TurnSecretKind { Secret, Sudo }

/** One masked input Hermes asked for on a turn (F13). [detail] is the prompt text, or the command for a password. */
internal data class TurnSecret(val requestId: String, val kind: TurnSecretKind, val detail: String)

/** One approval shown on a turn. [answered] is null while it waits for the user. */
internal data class TurnApproval(
    val requestId: String,
    val command: String,
    val reason: String,
    val allowSession: Boolean,
    val allowAlways: Boolean,
    val answered: TurnApprovalAnswer? = null,
)

/**
 * Where a prompt's text came from (Figma `Message / User` meta and the dictation chip). A dictated
 * prompt records whether cleanup refined it, so the change is never invisible to the user.
 */
internal sealed interface PromptSource {
    data object Typed : PromptSource

    /**
     * A dictated part of the draft. [original] is the raw transcript and is always kept (brief §3), so the
     * user can compare, restore, or re-open the review. [refinedText] is the cleaned-up text, null while
     * cleanup has not produced one. [cleanup] says which text the dictated part shows. [typedPrefix] is the typed
     * text before the dictated part (F07.07): the draft is always `typedPrefix + dictatedText`, so restoring
     * a version replaces only the dictated part and keeps what the user typed.
     */
    data class Dictated(
        val original: String,
        val refinedText: String?,
        val cleanup: DictationCleanup,
        val typedPrefix: String = "",
    ) : PromptSource {
        /** The text the dictated part shows right now. */
        val dictatedText: String get() = if (cleanup == DictationCleanup.Refined) refinedText.orEmpty() else original
    }
}

/**
 * Which text a dictated part shows (Figma F07.05, F08.02–F08.05, F09.01, F09.05). Cleanup failure keeps the
 * raw transcript in the draft and never claims it was refined.
 */
internal enum class DictationCleanup {
    /** The cleaned-up text (refined chip). */
    Refined,
    /** The raw transcript, chosen in the review (original chip). */
    Original,
    /** Cleanup failed; the draft is the raw transcript and can be retried (warning chip). */
    NotRefined,
    /** A retry is running (F09.05); the raw draft is kept while it runs. */
    Refining,
}

/** One point in a running turn: a tool started ([toolId]) or a message was steered in ([steer] index), at reply length [at]. */
internal data class TurnMark(val at: Int, val toolId: String? = null, val steer: Int? = null)

/** Ends the reply's text so far with a mark, when there is text since the last one: what comes next follows it. */
/**
 * A turn that has ended can no longer answer what it asked: an unanswered approval, question or secret leaves with it
 * (seen on the S9: after Stop, the question card stayed with a live Confirm that could only fail). Answered cards stay.
 */
internal fun TypedChatTurn.withoutOpenRequests(): TypedChatTurn = copy(
    approval = approval?.takeIf { it.answered != null },
    question = question?.takeIf { it.answer != null },
    secret = null,
)

/** The request a card is of, as the port names it; null for an update that is no card. */
private val TypedChatUpdate.waitingRequestId: String?
    get() = when (this) {
        is TypedChatUpdate.ApprovalAsked -> approval.requestId
        is TypedChatUpdate.QuestionAsked -> question.requestId
        is TypedChatUpdate.SecretAsked -> secret.requestId
        else -> null
    }

/**
 * BL-95: the reply made whole by the text the server ended it with. Pieces that never reached the screen (a socket lost
 * twice in a new chat's first reply) leave its last part with a hole, and nothing else fills that until the chat is read
 * again. The last part is what follows the last mark. It is replaced only where it is [final] with pieces missing: the
 * same beginning, and every letter of it in [final] in the same order. Any other text is another text, and stays.
 */
internal fun TypedChatTurn.wholeBy(final: String): TypedChatTurn {
    val from = (timeline.lastOrNull()?.at ?: 0).coerceAtMost(reply.length)
    val shown = reply.substring(from)
    val part = shown.trim()
    val whole = final.trim()
    if (part.isEmpty() || part.length >= whole.length) return this
    val beginning = minOf(part.length, SAME_BEGINNING)
    if (!part.regionMatches(0, whole, 0, beginning)) return this
    var next = 0
    for (letter in part) {
        next = whole.indexOf(letter, next) + 1
        if (next == 0) return this
    }
    return copy(reply = reply.substring(0, from) + shown.takeWhile { it.isWhitespace() } + whole)
}

/** How much of a part's beginning must be the final text's: less could be the end of a text that a steered message cut. */
private const val SAME_BEGINNING = 12

private fun TypedChatTurn.textClosed(): TypedChatTurn =
    if (reply.length > (timeline.lastOrNull()?.at ?: 0)) copy(timeline = timeline + TurnMark(reply.length)) else this

internal data class TypedChatTurn(
    val prompt: String,
    val reply: String = "",
    val status: Status = Status.Sending,
    /** Attachments sent with this turn (F19.05). */
    val attachments: List<KargaAttachment> = emptyList(),
    /** The reasoning row for this turn; null hides the row. */
    val reasoning: TurnReasoning? = null,
    /** Tool calls in the order they started. */
    val tools: List<ToolCall> = emptyList(),
    val source: PromptSource = PromptSource.Typed,
    /** Messages sent while this reply ran and steered into it (F14), in the order they were sent. */
    val steers: List<String> = emptyList(),
    /** Background review summaries that followed this turn, in arrival order. */
    val notices: List<String> = emptyList(),
    /** The approval asked during this turn, if any (F11). */
    val approval: TurnApproval? = null,
    /** The question asked during this turn, if any (F12). */
    val question: TurnQuestion? = null,
    /** The secret or password asked during this turn, if any (F13). */
    val secret: TurnSecret? = null,
    /**
     * Where tools and steers happened, as the reply's length at that moment, in order. The screen cuts the reply
     * there, so a steer sent after some text shows after it, not above the whole reply. Empty for turns from history.
     */
    val timeline: List<TurnMark> = emptyList(),
    /** The server's id of this turn while it runs (M2.0); null for a completed row, for the phone's own unstarted turn and for a queued prompt. */
    val turnId: String? = null,
    /**
     * Why a [Status.Failed] turn failed, in Hermes' own words (its `error` or `failure_reason`); null when it said
     * nothing. Kept with the turn so the banner can say it, and so a stored chat shows the same reason again.
     */
    val failure: String? = null,
    /**
     * The last line Hermes said about waiting on its provider while this turn ran (karga-dev #13): a rate-limit
     * retry, a silent provider it is reconnecting to, a fallback model it switched to. Live only: it replaces the
     * quiet-stretch "Thinking" line, and is cleared once reply text streams again or the turn ends.
     */
    val waiting: String? = null,
    /**
     * BL-11: the message's identity from the tap, on the phone's own turns; null on a turn that came from the server's
     * rows and on a turn that is not a prompt of this phone's. Retry sends under the same id while the admission is
     * not known to be settled, and under a new one otherwise.
     */
    val submission: Submission? = null,
    /** BL-11: the message waits for the connection ([TypedChatUpdate.Unsent]): drawn as a message that waits, and nothing runs that Stop could stop. */
    val unsent: Boolean = false,
    /**
     * BL-11: the text that went out under [submission] the first time, when it left the phone; null for a message that
     * never did and for a turn that is not a prompt of this phone's. Hermes knows the message under its id by that text:
     * a send again under the id, and a Retry, use it as it came, never composed anew.
     */
    val wire: String? = null,
    /**
     * BL-11: the id this turn's prompt was sent under, its identity for as long as it is on screen: the phone's own
     * from the tap, the server's from its row. Not cleared when the turn ends ([submission] keeps its meaning for
     * Retry): the rows find the turn by it, never by its text. Null for a command's turn, and on a wire without ids.
     */
    val sentAs: String? = null,
    /**
     * BL-11: what was staged with the message as it left the composer, with the server's references: for when the
     * message is taken back before Hermes is known to have it (Edit on one that waits for the connection). BL-12: it
     * is what a Retry sends again, the message's own and nothing of what is in the composer by then.
     */
    val staged: List<StagedAttachment> = emptyList(),
    /**
     * BL-11: the turn was made on this phone ([TypedChatState.begin], or the outbox's return), not read from rows. It
     * stays on screen until a row holds its message, whatever its state ([rowsOntoScreen], rule f). Set where the turn
     * is made and nowhere else: never inferred from what a turn holds.
     */
    val madeHere: Boolean = false,
    /**
     * BL-21: the server's row of the reply's last part, which "Branch from here" copies the chat up to. Null when the
     * server named none: a row without an id, a wire that has no ids. Named by the row as the chat is read, and by the
     * reply's end while it runs here (`message.complete`'s `persisted_turn`). A turn that writes again loses it until
     * its new end names one: the row of the part before is not where a branch of the whole reply would end.
     */
    val replyRow: Long? = null,
) {
    /** karga-dev #24: the bot waits on the person (an approval, a question or a value), so it cannot take a message steered meanwhile. */
    val waitingOnPerson: Boolean get() = (approval != null && approval.answered == null) ||
        (question != null && question.answer == null) || secret != null
    /**
     * [Failed] is a turn Hermes ended with `status: "error"` (the provider stayed rate-limited, a fallback ran out,
     * a tool it needed was refused). It is not [Interrupted], which is the user's Stop: the two read differently on
     * screen (karga-dev #13).
     */
    enum class Status { Sending, Complete, Interrupted, Failed }
}

/**
 * BL-12: Hermes has the message (the admission, a complete, a row that holds it): the bytes of its pictures, kept to
 * put them up again should the server lose their paths, are let go, and so are a file's (BL-63), kept only for a chat
 * change. A turn that ended before that keeps them, as long as Retry may need them; their place on the server stays for a Retry of a turn Hermes had.
 */
internal fun TypedChatTurn.letGoPictures(): TypedChatTurn =
    if (staged.any { it.held != null || it.fileBytes != null }) copy(staged = staged.map { it.copy(held = null, fileBytes = null) }) else this

/**
 * BL-12: the server no longer holds the message's pictures and the phone has no bytes to put them up again: its
 * picture tiles say to attach them again, as a tile whose upload failed does, and nothing names them any more.
 */
internal fun TypedChatTurn.picturesGone(): TypedChatTurn {
    val again = KargaAttachState.Failed(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN)
    return copy(
        attachments = attachments.map { if (it.kind == KargaAttachKind.Image) it.copy(state = again) else it },
        staged = staged.map { item -> item.attachment.takeIf { it.kind == KargaAttachKind.Image }?.let { item.copy(path = null, mime = null, attachment = it.copy(state = again)) } ?: item },
    )
}

/**
 * A turn's reasoning row. [label] is the collapsed summary ("Thought for 6s"); [detail] is the text
 * shown when the row is opened (F10.02). Presentation data only; not a wire DTO.
 */
internal data class TurnReasoning(val label: String, val detail: String = "")

/** Copy for the reasoning row (Figma F06.04 and F10.02): "Thinking" while it runs, "Thought for Ns" once the reply starts. */
internal object TurnReasoningCopy {
    const val THINKING = "Thinking"
    fun thoughtFor(seconds: Long): String = "Thought for ${seconds}s"
}

/**
 * One tool call shown as a row (F10.01). Presentation data only; not a wire DTO. A call that no longer runs and has a
 * detail to show ([opensDetail], [detail]) opens the tool detail sheet (F10.03): a finished one with what came back, a
 * stopped one with its input alone. A live call holds its [detail] from its start; a stored chat's row holds how its
 * detail is made ([stored]), and makes it when the row is opened (BL-66).
 */
internal data class ToolCall(
    val kind: Kind,
    val title: String,
    val target: String,
    val running: Boolean,
    /** A live call's detail, from its start and its complete. Null for a row read from a stored chat, whose detail is [stored] until it is opened. */
    val detail: ToolDetail? = null,
    /** The server's id for the call, so its finish can be matched to this row. Empty for a row without one. */
    val id: String = "",
    /** The turn ended before this call finished (interrupted or stopped): shown as stopped, never spinning on. */
    val stopped: Boolean = false,
    /** BL-66: how a stored chat's row makes its detail, from the row's own pieces; made by [detail], once. Null for a live call. */
    val stored: StoredToolDetail? = null,
    /** The tool's own name on the wire, which decides the row's glyph and words. Empty for a call that names none. */
    val name: String = "",
) {
    enum class Kind { File, Terminal }

    /** The row once the call has finished: no longer running, and opened with its detail when the complete brought one. */
    /** A call still running when its turn ended did not finish: stopped, not done and not spinning (V, 2026-11-25). */
    fun endedWithTurn(): ToolCall = if (running) copy(running = false, stopped = true) else this

    /**
     * BL-22: the row once the call's complete came. The detail is the complete's, under the row's own title; a complete
     * that says nothing of the input keeps the one its start brought, and one that brings no detail at all leaves what the
     * row has (the input alone, as a stopped call has).
     */
    fun settled(finished: ToolDetail?): ToolCall = copy(
        running = false,
        detail = finished?.let { it.copy(heading = title, input = it.input.ifBlank { detail()?.input.orEmpty() }) } ?: detail,
    )

    /**
     * Only a call that is not running and has a detail opens F10.03. A running call shows its progress inline and has
     * no tap action, so it never opens a blank sheet (design requests, section 17). Since BL-22 every call the port
     * names carries its input from its start, so a stopped one opens with it. BL-66: a stored chat's row opens with what
     * it keeps to make, and this makes nothing: the sheet is built by the tap ([detail]).
     */
    val opensDetail: Boolean get() = !running && (detail != null || stored != null)

    /** The detail the sheet shows (F10.03): the one a live call has, else the one a stored chat's row makes from its pieces, once. Null for a row that has neither. */
    fun detail(): ToolDetail? = detail ?: stored?.detail()
}

/**
 * How a stored chat's row makes its detail (BL-66, F10.03): the row's pieces as the decoded answer holds them, the
 * tool's name, its arguments, its preview and its content, none copied, and the [ToolDetail] built from them once, when
 * the row is first opened ([ToolCall.detail]). Reading a transcript makes none: one screen of rows is drawn, where
 * before every call of the whole chat paid for one as the chat was read. The state keeps no more than it did: a row's
 * content is the answer's own element, already held.
 *
 * Equal to any other of its kind: a row is told apart by what it shows and by its id ([ToolCall]), never by what it
 * keeps for its detail, so two readings of one chat still compare equal and a state that did not change is not written
 * again.
 */
internal class StoredToolDetail(val name: String, val args: JsonObject?, val preview: String?, val content: JsonElement?) {
    private val made: ToolDetail by lazy {
        // as the live row's from its complete ([com.karga.android.ui.karga.chat.toolDetailOf]): the input, and as the output the row's content where it keeps one
        val output = toolOutput(content, resultText = null)
        ToolDetail(
            heading = com.karga.android.domain.ToolCall.defaultTitle(name),
            subtitle = toolSubtitle(name, content, durationS = null),
            inputLanguage = toolInputLanguage(name),
            input = toolInput(name, args, preview),
            output = output,
            storedWithoutOutput = output == null,
        )
    }

    fun detail(): ToolDetail = made

    override fun equals(other: Any?): Boolean = other is StoredToolDetail

    override fun hashCode(): Int = 0
}

/**
 * What the tool detail sheet shows: a heading, a subtitle, the input and the output (F10.03). BL-22: the input and the
 * output are bounded as they come in; a call a stored chat keeps no output of has none here and says so.
 */
internal data class ToolDetail(
    val heading: String,
    val subtitle: String,
    val inputLanguage: String,
    val input: String,
    val output: String? = null,
    /** BL-22: the call was read from a stored chat, whose transcript keeps no output of it, so [output] is null: the sheet says so under the input. Never set of a live call. */
    val storedWithoutOutput: Boolean = false,
)

internal data class TypedChatState(
    val draft: String = "",
    val turns: List<TypedChatTurn> = emptyList(),
    /** Where the open draft came from. Resets to [PromptSource.Typed] when it is sent or cleared. */
    val draftSource: PromptSource = PromptSource.Typed,
    /** Attachments staged for the next prompt (F19). They are sent with the message and cleared when it is sent. */
    val staged: List<StagedAttachment> = emptyList(),
    /** A stored chat is being read from the server: the screen shows placeholders, not the empty greeting. */
    val loadingChat: Boolean = false,
    /** The turn that is running right now, by its server id (M2.0): another device's, or this phone's once the port said it started. Null for the phone's own turn as it was before M2.0 (the last turn). */
    val runningTurnId: String? = null,
    /** karga-dev #21, #24: one sentence above the composer about the draft; it goes when the draft changes or a message leaves, and by itself after [TRANSIENT_LINE_MS] (Flow 44, W6). */
    val composerNote: String? = null,
    /** karga-dev #24, #21: messages typed while a reply ran or another waited, oldest first. Each goes as the next turn when nothing runs. */
    val waiting: List<WaitingMessage> = emptyList(),
    /**
     * A stored chat could not be opened (F17): the chat before is on screen as it was, a banner above the composer says
     * so, and its Retry opens the chat again. It goes with the next open, a new chat, a bot switch or a send.
     */
    val openFailed: Boolean = false,
    /**
     * BL-10: the stored id of the chat on screen, as the drawer marks it. The one being opened, from the moment it is
     * asked for; the one before again when it could not be opened; null on a new chat, on a bot switch whose chat could
     * not be opened, and for the chat a launch restores. The controller alone writes it.
     */
    val openId: String? = null,
) {
    val busy: Boolean get() = turns.lastOrNull()?.status == TypedChatTurn.Status.Sending

    /** BL-11: the last turn is the phone's own message waiting for the connection ([TypedChatTurn.unsent]): the composer is the idle one, and what is sent goes behind it. */
    val unsent: Boolean get() = busy && turns.last().unsent

    fun withStaged(id: Int, change: (StagedAttachment) -> StagedAttachment): TypedChatState =
        copy(staged = staged.map { if (it.id == id) change(it) else it })
    /** A message needs text, and waits while an attachment is still uploading (F19.03). */
    val canSend: Boolean get() = draft.isNotBlank() && !busy && staged.none { it.attachment.state is KargaAttachState.Uploading }

    /**
     * "Use original" (F08.02): the dictated part becomes the raw transcript. The typed part stays, and the
     * refined text is kept so "Use refined" can bring it back (F08.05).
     */
    fun useOriginal(): TypedChatState = switchDictated(DictationCleanup.Refined, DictationCleanup.Original) { it.original }

    /** "Use refined" (F08.05): the dictated part becomes the cleaned-up text again, when there is one. */
    fun useRefined(): TypedChatState {
        val source = draftSource as? PromptSource.Dictated ?: return this
        if (source.cleanup == DictationCleanup.Refined || source.refinedText == null) return this
        return copy(draft = source.typedPrefix + source.refinedText, draftSource = source.copy(cleanup = DictationCleanup.Refined))
    }

    private fun switchDictated(from: DictationCleanup, to: DictationCleanup, text: (PromptSource.Dictated) -> String): TypedChatState {
        val source = draftSource as? PromptSource.Dictated ?: return this
        if (source.cleanup != from) return this
        val switched = source.copy(cleanup = to)
        return copy(draft = source.typedPrefix + text(switched), draftSource = switched)
    }

    /** Clean-up started for the dictated part (F09.05 "Refining…"); only an unedited Not refined part can retry. */
    fun refining(): TypedChatState {
        val source = draftSource as? PromptSource.Dictated ?: return this
        if (source.cleanup != DictationCleanup.NotRefined && source.cleanup != DictationCleanup.Refining) return this
        return copy(draftSource = source.copy(cleanup = DictationCleanup.Refining))
    }

    /**
     * Clean-up answered for [original]. [refined] null is a failure: the raw text stays, "Not refined · Retry".
     * A late answer never overwrites the user's edits (BRIEF: a late transcript never overwrites edits): it applies
     * only while the draft is still exactly the dictated part as it was.
     */
    fun refined(original: String, refined: String?): TypedChatState {
        val source = draftSource as? PromptSource.Dictated ?: return this
        if (source.original != original || source.cleanup != DictationCleanup.Refining) return this
        if (draft != source.typedPrefix + source.original) return this
        if (refined == null) return copy(draftSource = source.copy(cleanup = DictationCleanup.NotRefined))
        val next = source.copy(refinedText = refined, cleanup = DictationCleanup.Refined)
        return copy(draft = source.typedPrefix + refined, draftSource = next)
    }

    /**
     * A dictation result (F07.07): it joins the draft after any typed text, with one space between, and the
     * chip shows its cleanup. The typed part is kept as it is.
     */
    fun acceptDictation(original: String, refinedText: String?, cleanup: DictationCleanup): TypedChatState {
        val prefix = when {
            draft.isBlank() -> ""
            draft.last().isWhitespace() -> draft
            else -> "$draft "
        }
        val source = PromptSource.Dictated(original, refinedText, cleanup, typedPrefix = prefix)
        return copy(draft = prefix + source.dictatedText, draftSource = source)
    }

    /**
     * The user edits the draft. An edit that leaves the dictated part exactly as it was keeps its provenance.
     * Any other edit makes the text plain typed text: the dictated part is never overwritten by a restore
     * after the user has changed it (design requests, section 15).
     */
    fun withDraft(value: String): TypedChatState {
        val source = draftSource as? PromptSource.Dictated
        val unchanged = source != null && value == source.typedPrefix + source.dictatedText
        return if (unchanged || source == null) copy(draft = value) else copy(draft = value, draftSource = PromptSource.Typed)
    }

    /** A message sent during the reply, steered into it: it leaves the draft and joins the turn. */
    fun steered(text: String): TypedChatState = onLastTurn {
        copy(steers = steers + text, timeline = timeline + TurnMark(reply.length, steer = steers.size))
    }.copy(draft = "", draftSource = PromptSource.Typed)

    /**
     * The draft goes as a turn of its own, under [submission] when it is a message of the outbox (BL-11), with what
     * was staged with it and [wire], the text it goes out under; a command's turn has no identity.
     */
    fun begin(submission: Submission? = null, wire: String? = null, staged: List<StagedAttachment> = emptyList()): TypedChatState = if (canSend) {
        copy(
            draft = "",
            draftSource = PromptSource.Typed,
            composerNote = null,
            openFailed = false,
            turns = turns + TypedChatTurn(draft, source = draftSource, submission = submission, wire = wire, sentAs = submission?.id, staged = staged, madeHere = true),
        )
    } else this

    /**
     * F06.07 Retry (BL-12): the turn's own message goes again as a turn of its own, under [submission] with [wire], the
     * text it goes out under, and [ready], what was staged with it as the turn holds it. The composer is not the
     * message's and stays as it is, unlike at [begin].
     */
    fun again(last: TypedChatTurn, submission: Submission, wire: String, ready: List<StagedAttachment>): TypedChatState = copy(
        openFailed = false,
        turns = turns + TypedChatTurn(last.prompt, source = last.source, submission = submission, wire = wire, sentAs = submission.id, staged = ready, madeHere = true),
    )

    /**
     * karga-dev #24, #21: the draft and what is staged with it become the next waiting message; the composer is empty.
     * BL-11: it has its identity from here, [id], and keeps it wherever it goes.
     */
    fun held(id: String, wire: String? = null): TypedChatState = copy(
        waiting = waiting + WaitingMessage(draft.trim(), draftSource, staged, id = id, wire = wire),
        draft = "",
        draftSource = PromptSource.Typed,
        staged = emptyList(),
        composerNote = null,
    )

    /**
     * The first waiting messages are back in the composer (karga-dev #24, #21): a message taken back, one whose picture
     * could not be attached, or every one of them after a Stop. Their text comes before what is typed now.
     */
    fun givenBack(vararg messages: WaitingMessage, note: String? = null): TypedChatState = givenBack(messages.toList(), waiting.drop(messages.size), note)

    /** The waiting message at [index] is back in the composer (Edit, F44.06) and the others wait as they did: one taken out of the line leaves that one alone. */
    fun takenBack(index: Int): TypedChatState =
        waiting.getOrNull(index)?.let { givenBack(listOf(it), waiting.filterIndexed { i, _ -> i != index }, null) } ?: this

    private fun givenBack(back: List<WaitingMessage>, still: List<WaitingMessage>, note: String?): TypedChatState = copy(
        waiting = still,
        draft = (back.map { it.text } + draft.takeIf { it.isNotBlank() }).filterNotNull().joinToString("\n\n"),
        draftSource = back.firstOrNull()?.source ?: draftSource,
        staged = back.flatMap { it.staged } + staged,
        composerNote = note,
    )

    /**
     * BL-10: the chat that was being opened did not open. What was sent while it loaded was for that chat and not for
     * the one that stays on screen: it goes back to the composer, its text before what is typed now and its pictures
     * with the draft's. (A chat on its way starts with nothing waiting, so all that waits was sent for it.)
     */
    fun unsent(): TypedChatState {
        val back = waiting
        if (back.isEmpty()) return this
        return copy(
            waiting = emptyList(),
            draft = (back.map { it.text } + draft.takeIf { it.isNotBlank() }).filterNotNull().joinToString("\n\n"),
            draftSource = back.firstOrNull()?.source ?: draftSource,
            staged = back.flatMap { it.staged } + staged,
        )
    }

    fun apply(update: TypedChatUpdate): TypedChatState {
        if (update is TypedChatUpdate.TurnStarted) return turnStarted(update)
        // a review summary stays on the turn it followed: the one that runs, writing still (it can arrive before the
        // reply's complete); else the last one that is not a prompt waiting to start (behind another device's turn
        // the phone's own may be queued)
        if (update is TypedChatUpdate.ReviewNotice) {
            val writing = turns.indexOfLast { it.turnId != null && it.turnId == runningTurnId }
            val followed = if (writing >= 0) writing else turns.indexOfLast { it.status != TypedChatTurn.Status.Sending }.let { if (it < 0) turns.lastIndex else it }
            return onTurn(followed) { copy(notices = notices + update.text) }
        }
        if (update is TypedChatUpdate.Withdrawn) return updateRunning {
            copy(
                approval = approval?.takeUnless { it.requestId == update.requestId && it.answered == null },
                question = question?.takeUnless { it.requestId == update.requestId && it.answer == null },
                secret = secret?.takeUnless { it.requestId == update.requestId },
            )
        }
        if (update is TypedChatUpdate.AnswerRefused) {
            return updateRunning {
                copy(approval = approval?.let { if (it.requestId == update.requestId) it.copy(answered = null) else it })
            }
        }
        if (update is TypedChatUpdate.ComposerNote) return copy(composerNote = update.text)
        // BL-11: the port's word on the message's admission goes to the turn it was sent for, else to the running one
        if (update is TypedChatUpdate.Unsent) return updateRunning { copy(unsent = true) }
        // BL-21: the row the server gave the reply as its end came in; nothing runs, nothing is named
        if (update is TypedChatUpdate.ReplyRow) return updateRunning { copy(replyRow = update.row) }
        if (update is TypedChatUpdate.Resent) return updateRunning { copy(submission = Submission(update.id, admitted = false)) }
        if (update is TypedChatUpdate.Admitted) {
            if (!busy) return this
            val mine = turns.indexOfLast { it.submission?.id == update.id }.let { if (it >= 0) it else turns.indexOfLast { it.turnId != null && it.turnId == runningTurnId }.let { if (it >= 0) it else turns.lastIndex } }
            // BL-12: Hermes has the message: its pictures' bytes, kept for a path the server might no longer have, are let go
            return onTurn(mine) { copy(submission = Submission(update.id, admitted = true), unsent = false).letGoPictures() }
        }
        val next = updateRunning {
            when (update) {
                is TypedChatUpdate.Delta -> when (update.offset) {
                    // the server's offset says where this text belongs: older than what the screen has (a join
                    // snapshot already holds it) is dropped, a gap is left to the server's rows, the rest is appended.
                    // Text arriving is the provider answering again: a wait line on the turn is over (karga-dev #13)
                    null, reply.length -> copy(reply = reply + update.text, waiting = null)
                    else -> this
                }
                // karga #29: the server's final text, when nothing streamed onto this turn; a reply on screen is made whole by it
                is TypedChatUpdate.Reply -> if (reply.isEmpty()) copy(reply = update.text, waiting = null) else wholeBy(update.text)
                // BL-11: a turn that ended is Hermes's: nothing is owed for it, and Retry makes it a new message
                TypedChatUpdate.Complete ->
                    copy(status = TypedChatTurn.Status.Complete, tools = tools.map { it.endedWithTurn() }, waiting = null, submission = null).withoutOpenRequests().letGoPictures()
                // BL-12: the bytes stay while the message is not Hermes's, for a Retry; ones the server lost are marked
                is TypedChatUpdate.Failed ->
                    copy(status = TypedChatTurn.Status.Failed, failure = update.reason, tools = tools.map { it.endedWithTurn() }, waiting = null, submission = null).withoutOpenRequests()
                        .let { if (update.picturesGone) it.picturesGone() else it }
                // Hermes' own line about waiting on its provider, live in place of "Thinking"; empty means the wait is over
                is TypedChatUpdate.Waiting -> copy(waiting = update.text.ifBlank { null })
                // what Hermes asks for came after the text that introduced it: that text is closed here, so the screen
                // draws it above the card (found on the S9: a card sat above its own sentence, live and in the demo)
                is TypedChatUpdate.ApprovalAsked -> textClosed().copy(approval = update.approval)
                is TypedChatUpdate.QuestionAsked -> textClosed().copy(question = update.question)
                is TypedChatUpdate.SecretAsked -> textClosed().copy(secret = update.secret)
                is TypedChatUpdate.ReviewNotice, is TypedChatUpdate.Withdrawn, is TypedChatUpdate.TurnStarted, is TypedChatUpdate.AnswerRefused,
                is TypedChatUpdate.ComposerNote, TypedChatUpdate.Unsent, is TypedChatUpdate.Admitted, is TypedChatUpdate.Resent,
                is TypedChatUpdate.PicturesRefused, is TypedChatUpdate.ReplyRow -> this
                is TypedChatUpdate.ReasoningDelta ->
                    copy(reasoning = TurnReasoning(TurnReasoningCopy.THINKING, reasoning?.detail.orEmpty() + update.text))
                is TypedChatUpdate.ReasoningFinished ->
                    copy(reasoning = reasoning?.copy(label = TurnReasoningCopy.thoughtFor(update.seconds)))
                is TypedChatUpdate.ToolStarted ->
                    // a call the rows already hold (a join mid-turn) is not shown twice: the server's id says it is the same
                    if (update.call.id.isNotEmpty() && tools.any { it.id == update.call.id }) this
                    else copy(tools = tools + update.call, timeline = timeline + TurnMark(reply.length, toolId = update.call.id))
                is TypedChatUpdate.ToolFinished ->
                    copy(tools = tools.map { if (it.id == update.id) it.settled(update.detail) else it })
            }
        }
        return if (update == TypedChatUpdate.Complete || update is TypedChatUpdate.Failed) next.copy(runningTurnId = null) else next
    }

    /**
     * A turn of the open chat started (M2.0). The phone's own: the waiting prompt is that turn from now on. Another
     * device's: it is shown from what the server holds, after the turns on screen; when the phone's own prompt waits in
     * the queue behind it, the other device's turn goes before that prompt, which is the server's order too. A turn the
     * server's rows already showed as running (a join) is only completed with what was not known yet.
     *
     * BL-11: the turn is known by the id it runs under, or by the id its prompt went out under ([TypedChatUpdate.TurnStarted.sentAs])
     * when both have one. Known by the latter, it takes the id it runs under now and keeps what it holds (its card, its
     * tools, its reply); the phone's own start is the turn sent under that id, else the last. No start puts a second copy
     * of a message on screen: the join after a lost connection used to show the phone's own turn twice, the card on the
     * copy that was not the running one, so that its answer went nowhere.
     */
    fun turnStarted(update: TypedChatUpdate.TurnStarted): TypedChatState {
        val sent = update.sentAs?.let { id -> turns.indexOfFirst { it.sentAs == id } } ?: -1
        if (update.own) {
            // BL-11: the message was admitted behind a turn the rows showed running with its prompt, which is over now, and
            // nothing of the phone's own is on screen: the turn is shown from this start, as another device's would be
            if (!busy) return if (update.prompt.isBlank()) this else turnStarted(update.copy(own = false))
            val at = if (sent >= 0) sent else turns.lastIndex
            val last = turns[at]
            return copy(
                runningTurnId = update.turnId,
                // BL-11: a turn that started is past waiting for the connection
                turns = turns.subList(0, at) + last.copy(
                    turnId = update.turnId,
                    sentAs = update.sentAs ?: last.sentAs,
                    unsent = false,
                    reply = if (last.reply.isEmpty()) update.replySoFar else last.reply,
                ) + turns.subList(at + 1, turns.size),
            )
        }
        val known = if (sent >= 0) sent else turns.indexOfFirst { it.turnId == update.turnId }
        if (known >= 0) {
            return copy(
                runningTurnId = update.turnId,
                turns = turns.mapIndexed { index, turn -> if (index == known) turn.started(update) else turn },
            )
        }
        val foreign = TypedChatTurn(prompt = update.prompt, reply = update.replySoFar, status = TypedChatTurn.Status.Sending, turnId = update.turnId, sentAs = update.sentAs)
        val waitingOwn = turns.lastOrNull()?.takeIf { it.status == TypedChatTurn.Status.Sending && it.turnId == null && runningTurnId == null }
        return if (waitingOwn != null) {
            copy(runningTurnId = update.turnId, turns = turns.dropLast(1) + foreign + waitingOwn)
        } else {
            copy(runningTurnId = update.turnId, turns = turns + foreign)
        }
    }

    /** The phone's own turn ended before its reply did: the last turn, as before M2.0. */
    fun streamEnded(): TypedChatState {
        if (!busy) return this
        // BL-12: the turn ended before Hermes was heard to have the message: its pictures' bytes stay for a Retry
        val ended = onLastTurn {
            copy(status = TypedChatTurn.Status.Interrupted, tools = tools.map { it.endedWithTurn() }).withoutOpenRequests()
        }
        val last = ended.turns.lastOrNull()
        return if (last?.turnId != null && last.turnId == runningTurnId) ended.copy(runningTurnId = null) else ended
    }

    /** The running turn ended before its reply did (Stop during another device's turn): the phone's queued prompt keeps waiting. */
    fun runningEnded(): TypedChatState = updateRunning {
        copy(status = TypedChatTurn.Status.Interrupted, tools = tools.map { it.endedWithTurn() }).withoutOpenRequests()
    }.let { if (runningTurnId != null) it.copy(runningTurnId = null) else it }

    private fun onLastTurn(update: TypedChatTurn.() -> TypedChatTurn): TypedChatState =
        if (turns.isEmpty()) this else copy(turns = turns.dropLast(1) + turns.last().update())

    /** [update] on the running turn: the one the port named, else the last (the phone's own turn, as before M2.0). */
    private fun updateRunning(update: TypedChatTurn.() -> TypedChatTurn): TypedChatState {
        if (!busy) return this
        val named = runningTurnId?.let { id -> turns.indexOfLast { it.turnId == id } } ?: -1
        return onTurn(if (named >= 0) named else turns.lastIndex, update)
    }

    /**
     * What the server still waits for in the running turn, as its answer about the chat lists it (karga #22). A card
     * the running turn holds and the list does not comes down: it was answered elsewhere, timed out or withdrawn while
     * the phone was away. The listed ones go up. A card answered a moment ago, its answer on the way, keeps its answer.
     * A turn that is not the running one, or is ending, is left alone.
     */
    fun awaiting(cards: List<TypedChatUpdate>): TypedChatState {
        if (!busy || runningTurnId == null) return this
        // the running turn as [updateRunning] finds it
        val turn = turns.lastOrNull { it.turnId == runningTurnId } ?: return this
        val answered = setOfNotNull(
            turn.approval?.takeIf { it.answered != null }?.requestId,
            turn.question?.takeIf { it.answer != null }?.requestId,
        )
        return cards.asSequence().filterNot { it.waitingRequestId in answered }.fold(updateRunning { withoutOpenRequests() }) { state, card ->
            state.apply(card)
        }
    }

    private fun onTurn(index: Int, update: TypedChatTurn.() -> TypedChatTurn): TypedChatState =
        if (index < 0 || index >= turns.size) this else copy(turns = turns.subList(0, index) + turns[index].update() + turns.subList(index + 1, turns.size))

    /** [TypedChatUpdate.TurnStarted] on the turn it names (BL-11): the id it runs under now, and the prompt and the reply so far where it holds none; what it holds it keeps. */
    private fun TypedChatTurn.started(update: TypedChatUpdate.TurnStarted): TypedChatTurn {
        val named = copy(turnId = update.turnId, sentAs = update.sentAs ?: sentAs)
        val withPrompt = if (named.prompt.isBlank()) named.copy(prompt = update.prompt) else named
        return if (withPrompt.reply.isEmpty()) withPrompt.copy(reply = update.replySoFar) else withPrompt
    }
}

/**
 * BL-08: how long an open that found the connection up waits before it asks the port again. The connection can say
 * Online for a moment while the port's ask fails at once (the status is written on another thread): without the wait
 * the two would spin on the chat's thread.
 */
private const val REASK_MS = 500L

/**
 * UI-thread confined. The composition owns the scope and cancels it on exit. Open for the demo's stand-in (K58), which
 * turns every change into the call-to-action sheet; the reads are the base's.
 *
 * BL-06: the state changes on the scope's one thread only, so a read, a decision and a write are never interleaved with
 * another's: the scope is the chat's ([com.karga.android.ui.karga.chat.chatScope]), typing, Send and Stop come from the
 * main thread, and the port's events are collected there too. Every write goes through [write], which checks
 * [onOwnThread] first: a debug build of the app passes the main-thread check, and the default checks nothing.
 */
internal open class TypedChatController(
    private val port: TypedChatPort,
    private val scope: CoroutineScope,
    /** Where a staged picture is opened for its tile copy; the default keeps that off the main thread. */
    private val previewDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Whether the calling thread is the controller's own; every write of its state is checked against it ([write]). */
    private val onOwnThread: () -> Boolean = { true },
) {
    private val mutableState = MutableStateFlow(TypedChatState())
    val state = mutableState.asStateFlow()

    /**
     * BL-24: the chat on screen for the chat list, as [shownChat] compares it: [TypedChatState.openId] while there is
     * one, so it moves the moment a chat is asked for, else the port's stored chat ([TypedChatPort.storedChatFlow]), the
     * chat a launch restored or the one this phone's first message started. The screen's own effects stay keyed on
     * [TypedChatState.openId] and [chatsShown]: a new chat is not read again when its first message gives it an id.
     */
    val chatOnScreen: StateFlow<String?> = ChatOnScreen(state, port.storedChatFlow)
    private var active: Job? = null
    private var attachmentSeq = 0
    private var generation = 0L
    /**
     * Counted at the start of every open, new chat and bot switch (BL-10): an open whose count is no longer the newest
     * gives up when its answer comes. A send does not count: its message waits for the chat being opened, and goes
     * when it is open.
     */
    private var opens = 0L
    /**
     * The open under way (BL-10). It is cancelled as another open, a new chat or a bot switch starts: that is the giving
     * up, so the port's read of the chat that lost ends at once and holds nothing ([opens] stays as the second line).
     */
    private var opening: Job? = null
    /** The timer of the composer's line (Flow 44, W6): replaced whenever a new line comes, a no-op once the line is gone. */
    private var noteTimer: Job? = null

    /** When the newest turn was begun ([System.nanoTime]), so a resync asked before it cannot end it. */
    private var turnBegunAt = Long.MIN_VALUE

    /**
     * BL-06: the one place the controller's state is written, and only on its own thread. A change is a function of the
     * state as it is when the write lands, so nothing of the state is read and written back around another's write;
     * a value decided from a read on the same thread is passed as it is.
     */
    private fun <T> MutableStateFlow<T>.write(update: (T) -> T) {
        check(onOwnThread()) { OWN_THREAD_RULE }
        update(update)
    }

    init {
        scope.launch { port.resyncs.collect { resync(it) } }
        // turns of the open chat that this phone did not start, live (M2.0); a watch that fails ends quietly
        scope.launch {
            try {
                port.watch().collect { update ->
                    // while a stored chat loads, no update of a turn is taken: it is the chat before's (the port has not
                    // moved yet) or runs ahead of the rows the open is about to bring, as no resync is ([resyncTurns]).
                    // The composer's line is the port's word on what was sent meanwhile, and is taken
                    if (mutableState.value.loadingChat && update !is TypedChatUpdate.ComposerNote) return@collect
                    if (update is TypedChatUpdate.Admitted) admittedAt[update.id] = System.nanoTime()
                    val was = mutableState.value
                    mutableState.write { it.apply(update) }
                    madeWhole(was, update)
                    endedByServer(was, update)
                    ended(was)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
            }
        }
    }

    /** BL-95: a reply had lost pieces, and its end made it whole ([wholeBy]). */
    private fun madeWhole(before: TypedChatState, update: TypedChatUpdate) {
        if (update !is TypedChatUpdate.Reply) return
        val had = before.runningTurn()?.reply?.length ?: return
        val has = mutableState.value.runningTurn()?.reply?.length ?: return
        if (had in 1 until has) port.madeWhole(has - had)
    }

    /** BL-11: when Hermes said it has each message on screen, by id; for a snapshot read before that word to know what it could not say. */
    private val admittedAt = HashMap<String, Long>()

    /**
     * BL-11: a turn the server ended is Hermes's, as one it answered: its message leaves the outbox, whenever the answer
     * that says it was queued comes (a turn can end before it: the answer was slow, or the flow that waited for it ended).
     */
    private fun endedByServer(before: TypedChatState, update: TypedChatUpdate) {
        if (update == TypedChatUpdate.Complete || update is TypedChatUpdate.Failed) before.runningTurn()?.submission?.let { withdraw(it.id) }
    }

    /** BL-11: the turn the stream's end lands on, as [TypedChatState.updateRunning] finds it: the one the port named, else the last. */
    private fun TypedChatState.runningTurn(): TypedChatTurn? {
        val named = runningTurnId?.let { id -> turns.indexOfLast { it.turnId == id } } ?: -1
        return turns.getOrNull(if (named >= 0) named else turns.lastIndex)
    }

    /**
     * The server's word on the open chat after a reconnect (V, 2026-11-26: the phone slept through the end of a
     * 38-minute reply, and on waking the chat stayed on its spinners until another chat was opened and closed).
     *
     * A reply on screen that the server says is no longer running is over: its turns are replaced by the server's,
     * which hold the reply's end. If the server's last turn is not this prompt (it never arrived), the turn ends as
     * interrupted instead, so the prompt stays for Retry. A reply still running is left to its stream. With no reply on
     * screen, turns the server has and the screen does not (a reply that ended while the stream was cut) are shown.
     */
    internal fun resync(update: ChatResync) {
        val was = mutableState.value
        resyncTurns(update)
        admittedAt.keys.retainAll(mutableState.value.turns.mapNotNull { it.sentAs }.toSet())
        // what the server still waits for goes on the running turn, whichever way the rows went (karga #22)
        update.waiting?.let { waiting -> mutableState.write { it.awaiting(waiting) } }
        // a reply the rows ended lets the message that waited behind it go, whether or not the answer says what waits (BL-03)
        ended(was)
    }

    private fun resyncTurns(update: ChatResync) {
        val current = mutableState.value
        if (current.loadingChat) return
        if (update.ids != null) {
            // BL-11: on the wire of ids the rows and the screen are put together by identity ([rowsOntoScreen]), never by
            // text or by which was asked first
            val after = rowsOntoScreen(current.turns, update) { id -> (admittedAt[id] ?: Long.MAX_VALUE) <= update.askedAt }
            if (after == current.turns) return
            mutableState.write { current.copy(turns = after, runningTurnId = runningId(after)) }
            // a turn of the phone's that the rows ended, or found lost: its stream stops, and nothing goes out for the
            // message again on its own (Hermes has it, or its id stays on the turn for Retry)
            current.turns.filter { it.status == TypedChatTurn.Status.Sending && it.submission != null }.forEach { own ->
                if (after.none { it.sentAs == own.sentAs && it.status == TypedChatTurn.Status.Sending }) stopOwn(own.sentAs ?: return@forEach)
            }
            return
        }
        val server = update.turns
        // the turn the server says is running, as the port marked it in its rows (M2.0)
        val serverRunning = server?.lastOrNull { it.turnId != null && it.status == TypedChatTurn.Status.Sending }
        if (current.busy) {
            if (update.running) {
                // the server does not say which turn runs: the reply on screen is left to its stream
                if (serverRunning == null) return
                // the server's rows are the truth, the running turn among them; a prompt this phone sent whose submit
                // is not answered yet is not among them, so it stays where it is
                val waiting = current.turns.lastOrNull()?.takeIf { it.status == TypedChatTurn.Status.Sending && it.turnId == null && !server.endsWith(it.prompt) }
                // BL-11: the phone's own message, taken as the turn the screen shows running (a message of the outbox that
                // came back to a row running with its prompt), stays that turn's when the rows name the same turn again
                val own = current.turns.lastOrNull()?.submission?.takeIf { current.runningTurnId == serverRunning.turnId }
                mutableState.write {
                    current.copy(
                        turns = (if (waiting != null) server + waiting else server).map { turn ->
                            if (own != null && turn.turnId == serverRunning.turnId) turn.copy(submission = own) else turn
                        },
                        runningTurnId = serverRunning.turnId,
                    )
                }
                return
            }
            if (turnBegunAt > update.askedAt) return
            val last = current.turns.last()
            val runningHere = current.turns.firstOrNull { it.turnId != null && it.turnId == current.runningTurnId }
            val queued = server?.lastOrNull()?.takeIf { it.status == TypedChatTurn.Status.Sending }
            when {
                // the server still holds the phone's prompt in its queue behind another device's turn: it keeps waiting
                queued != null && runningHere != null && runningHere !== last ->
                    mutableState.write { current.copy(turns = server, runningTurnId = null) }
                // BL-11: a message Hermes is not known to have yet, of which nothing was heard, is the port's still (waiting
                // for the connection, or for an answer it sends again for under its id): the rows never end it, by its text
                // or by a later row ("yes" follows "yes" in a chat), for the port's repeat decides what it was. Once
                // Hermes said it has the message nothing is sent again for it, and the rules below hold again (karga #29)
                last.submission?.admitted == false && last.heardNothing() -> {
                    val before = server
                        ?: current.turns.dropLast(1).map { ended ->
                            if (ended.turnId == null) ended else ended.copy(status = TypedChatTurn.Status.Interrupted, tools = ended.tools.map { it.endedWithTurn() })
                        }
                    mutableState.write { current.copy(turns = before + last, runningTurnId = null) }
                }
                // the prompt ran and ended while this phone was not listening: the server's rows replace the screen's
                server != null && server.endsWith(last.prompt) -> endOwn(current.copy(turns = server, runningTurnId = null))
                // the same, and another turn followed it on the server: its row is behind the turns the screen shows before
                // it, so it is not kept as a second bubble of the same message under that turn's reply (karga #29)
                server != null && server.holdsAfter(current.turns.dropLast(1), last.prompt) ->
                    endOwn(current.copy(turns = server, runningTurnId = null))
                // the turn was compacted while this phone was not listening: its prompt is in no row any more, its reply is (BL-71)
                server != null && server.lastOrNull()?.carriesOnCompacted(last) == true ->
                    endOwn(current.copy(turns = server.dropLast(1) + server.last().carriedOnto(last), runningTurnId = null))
                // the prompt the server never received ends as interrupted and keeps its text for Retry
                else -> {
                    val before = server
                        ?: current.turns.dropLast(1).map { ended ->
                            if (ended.turnId == null) ended else ended.copy(status = TypedChatTurn.Status.Interrupted, tools = ended.tools.map { it.endedWithTurn() })
                        }
                    val lost = last.copy(status = TypedChatTurn.Status.Interrupted, tools = last.tools.map { it.endedWithTurn() }).withoutOpenRequests()
                    endOwn(current.copy(turns = before + lost, runningTurnId = null))
                }
            }
            return
        }
        if (server.isNullOrEmpty()) return
        if (update.running) {
            // a turn runs on the server while nothing runs here (the phone joined it, M2.0): it is shown in flight
            if (serverRunning != null) mutableState.write { current.copy(turns = server, runningTurnId = serverRunning.turnId).rowsCame() }
            return
        }
        val last = current.turns.lastOrNull()
        // a turn cut off by the socket and compacted on the server: its reply ended there under no prompt (BL-71)
        if (last != null && last.status == TypedChatTurn.Status.Interrupted && server.last().carriesOnCompacted(last)) {
            mutableState.write { current.copy(turns = server.dropLast(1) + server.last().carriedOnto(last), runningTurnId = null).rowsCame() }
            return
        }
        val missed = server.size > current.turns.size ||
            (last?.status == TypedChatTurn.Status.Interrupted && server.endsWith(last.prompt) && server.last().reply.isNotEmpty()) ||
            // the screen says interrupted (the socket cut before the end) but the server's rows say the turn failed:
            // its word is the truth (karga-dev #13)
            (last?.status == TypedChatTurn.Status.Interrupted && server.endsWith(last.prompt) && server.last().status == TypedChatTurn.Status.Failed) ||
            // a turn another device started: the server's rows are the truth about its text (a gap the stream left)
            (last?.turnId != null && server.endsWith(last.prompt) && server.last().reply != last.reply) ||
            // one whose prompt the phone never learned (the server was slow to say whose turn it was): its row is empty here
            (last?.turnId != null && last.prompt.isBlank())
        if (missed) mutableState.write { current.copy(turns = server, runningTurnId = null).rowsCame() }
    }

    /**
     * BL-10: the rows on screen came from the port, after a return to the app or a reconnect. For the chat a launch
     * restores they are the chat's own, so the line of its failed open is over; after a failed open from the drawer the
     * port never moved, and they are the chat before's: the line stays ([failedOpen] names the chat that did not open).
     */
    private fun TypedChatState.rowsCame(): TypedChatState = if (openFailed && failedOpen == null) copy(openFailed = false) else this

    /** BL-11: the send under way, by the id its message goes out under; null for a command's turn and when nothing is sent. */
    private var sending: String? = null

    /** BL-11: a turn of the phone's that the rows ended: its stream is stopped, and its message leaves the outbox. */
    private fun stopOwn(id: String) {
        if (sending == id) {
            generation++
            active?.cancel()
            sending = null
        }
        withdraw(id)
    }

    /**
     * BL-11: the rows of a chat that opened, with what was sent while it loaded. On the wire of ids the two are put
     * together by identity ([rowsOntoScreen]): a message of this phone's that the server holds already is the row it is
     * in, once, and one it does not hold stays after the rows, waiting. Else the rows come first and the sent after, as before.
     */
    private fun opened(result: ChatOpen.Opened, live: TypedChatState): TypedChatState {
        val ids = result.ids
        if (ids == null) return live.copy(turns = result.turns + live.turns, runningTurnId = runningId(result.turns) ?: live.runningTurnId).withOpenCards()
        val rows = ChatResync(turns = result.turns, running = runningId(result.turns) != null, askedAt = Long.MAX_VALUE, ids = ids, turnIds = ids.turnIds(result.turns))
        val turns = rowsOntoScreen(live.turns, rows) { false }
        return live.copy(turns = turns, runningTurnId = runningId(turns) ?: live.runningTurnId).withOpenCards()
    }

    /** BL-70: the turn that runs in a chat just opened carries what the bot waits for. */
    private fun TypedChatState.withOpenCards(): TypedChatState = port.openCards().ifEmpty { null }?.let(::awaiting) ?: this

    /** The phone's own turn is over: its stream is stopped, and a late update of it is ignored. */
    private fun endOwn(state: TypedChatState) {
        generation++
        active?.cancel()
        // BL-11: nothing goes out for the message again on its own: the rows ended it (Hermes has it), or it ended as
        // interrupted, where its id stays on the turn for Retry
        (mutableState.value.turns.lastOrNull()?.submission ?: state.turns.lastOrNull()?.submission)?.let { withdraw(it.id) }
        mutableState.write { state }
    }

    /**
     * BL-11: what the outbox holds for the chat that came on screen, [rows] its server's rows, oldest first, and the
     * ones that left the phone before the ones that never did. What was sent while the chat loaded is the state's
     * already, and is not doubled. A message that never left returns as the preferences brought it back (karga-dev #24):
     * to the line, or to the composer with a picture marked to be attached again. BL-12: one whose pictures the outbox
     * kept the bytes of returns to the line with them, Ready, and goes by itself, each picture put up right before it;
     * its tile copy is made again from the kept bytes, as it was at the upload. Of those that left without a known
     * answer, the first goes again under its own id at once: Hermes' answer decides what it was (a repeat of a message
     * it has is answered with the turn, and the rows replace the bubble), never the text of the rows, for "yes" follows
     * "yes" in a chat. Only a row that runs with that prompt is taken as its turn at once, with one bubble. The others
     * wait behind, as waiting messages do, and go under their ids, with the text that went out the first time. While a
     * send of this phone's runs (a message typed while the outbox was read), none of those that left starts at once, for
     * that would cancel it: all go to the line, before the ones that never left, and go when that turn ends.
     */
    private suspend fun bringBack(rows: List<TypedChatTurn>, ids: Gateway.ResumeIds? = null) {
        val opensAtStart = opens
        val read = port.held()
        // another chat came on screen while the outbox was read: what was read is not that chat's
        if (opens != opensAtStart) return
        // what the screen holds already is known after the read: a message sent meanwhile is the screen's, and the outbox's
        val live = mutableState.value
        val known = live.waiting.map { it.id }.toSet() + listOfNotNull(live.turns.lastOrNull()?.submission?.id)
        val held = read.filterNot { it.message.id in known }
        if (held.isEmpty()) return
        // BL-12: the pictures the outbox kept come with their tile copies, made from their bytes; they are read here, when
        // the chat shows them, and kept for the upload. Another chat may come on screen meanwhile
        val restored = held.map { it.withPreviews() }
        if (opens != opensAtStart) return
        val (sent, waiting) = restored.partition { it.sent }
        // BL-11: one that left the phone is the server's already when the answer says so, by the id it went out under (a
        // row of it, or an admission not over): its turn is shown from the rows, its entry leaves, and nothing goes out
        // for it again
        val (servers, left) = if (ids == null) emptyList<HeldMessage>() to sent else sent.partition { entry ->
            ids.pending.orEmpty().any { it.inputId == entry.message.id } || ids.rowIds.orEmpty().any { entry.message.id in it }
        }
        servers.forEach { withdraw(it.message.id) }
        // The rows show such a one only where they hold its message. One in no row, on a screen reset meanwhile (the chat
        // left by New chat before the answer came, and opened again), would be on no screen and in no outbox while Hermes
        // runs it, with nothing to name its turn or carry its card: its bubble is back as the server's, and the rows keep
        // it by its id (rule d)
        val unshown = servers.filter { entry -> ids?.rowIds.orEmpty().none { row -> entry.message.id in row } }
        fun TypedChatState.bubbles() = unshown.filter { entry -> turns.none { it.sentAs == entry.message.id } }.map { server ->
            TypedChatTurn(server.message.text, source = PromptSource.Typed, attachments = server.message.staged.map { it.attachment }, submission = Submission(server.message.id, admitted = true), wire = server.message.wire, sentAs = server.message.id, staged = server.message.staged, madeHere = true)
        }
        val (line, again) = waiting.map { it.message }.partition { message -> message.staged.none { it.attachment.state is KargaAttachState.Failed } }
        // BL-12: one with a picture to attach again is the composer's, as before; the others are the line's, and go by themselves
        val back = again.map { message -> message.copy(staged = message.staged.map { it.copy(id = ++attachmentSeq) }) }
        // BL-11: a send of this phone's runs (a message typed while the outbox was read): none starts at once over it, for
        // that would cancel it; all that left go to the line, before the ones that never left, and go when that turn ends
        val liveTurn = live.turns.lastOrNull()
        val overSend = liveTurn?.status == TypedChatTurn.Status.Sending && liveTurn.submission != null
        val first = left.firstOrNull()?.takeIf { !overSend }?.message
        val rest = if (overSend) left.map { it.message } else left.drop(1).map { it.message }
        val submission = first?.let { Submission(it.id, admitted = false) }
        // the rows show it as the turn that runs: it is the phone's own, and the send goes on to it. By text only
        // where the wire names no ids: there a row of another's that asks the same thing is not told apart
        val row = first?.takeIf { ids == null }?.let { message -> rows.lastOrNull()?.takeIf { it.status == TypedChatTurn.Status.Sending && it.asks(message.text) } }
        mutableState.write { state ->
            state.copy(
                turns = when {
                    first == null -> state.turns + state.bubbles()
                    row != null -> state.turns.dropLast(1) + state.turns.last().copy(submission = submission, wire = first.wire, sentAs = first.id, staged = first.staged, madeHere = true) + state.bubbles()
                    else -> state.turns + state.bubbles() + TypedChatTurn(first.text, source = PromptSource.Typed, attachments = first.staged.map { it.attachment }, submission = submission, wire = first.wire, sentAs = first.id, staged = first.staged, madeHere = true)
                },
                // what the outbox held was typed before what waited on screen; of it, what left the phone first
                waiting = rest + line + state.waiting,
                draft = (back.map { it.text } + listOfNotNull(state.draft.takeIf { it.isNotBlank() })).joinToString("\n\n"),
                staged = back.flatMap { it.staged } + state.staged,
            )
        }
        // BL-11: one that is back in the composer is a new message when it is sent again
        back.forEach(::withdraw)
        // BL-12: the pictures it left with are named again, from their place on the server, and their tile copies go with
        // the send, for the row the server gives the message (F19.05)
        if (first != null) stream(first.wire ?: first.text, ++generation, picturesOf(first.staged.filter { it.attachment.state == KargaAttachState.Ready }), first.id, staged = first.staged)
        scope.launch { release() }
    }

    /** BL-12: what the outbox holds, with each staged thing under an id of its own and each picture's tile copy made again from the bytes the outbox kept. */
    private suspend fun HeldMessage.withPreviews(): HeldMessage = copy(message = message.copy(staged = message.staged.map { it.previewed().copy(id = ++attachmentSeq) }))

    /** BL-12: a picture back from the outbox has no tile copy: it is made here from its kept bytes, off the main thread, as the upload made it. */
    private suspend fun StagedAttachment.previewed(): StagedAttachment {
        if (attachment.kind != KargaAttachKind.Image || attachment.preview != null) return this
        val bytes = held?.bytes() ?: return this
        // a scope that ended (the chat left) stops the restore here; a picture the platform cannot open keeps its glyph
        val preview = try {
            withContext(previewDispatcher) { picturePreview(bytes) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return this
        return copy(attachment = attachment.copy(preview = preview))
    }

    /** Whether the last of these turns is the prompt [prompt] (the server's copy may carry attachment refs after it). */
    private fun List<TypedChatTurn>.endsWith(prompt: String): Boolean = lastOrNull()?.asks(prompt) == true

    /** BL-11: whether nothing of the server's answer to this turn came yet: no start, no piece, no tool, no line. */
    private fun TypedChatTurn.heardNothing(): Boolean =
        turnId == null && reply.isEmpty() && reasoning == null && tools.isEmpty() && waiting == null && notices.isEmpty()

    /** A turn that is over: complete, interrupted or failed, never the one the rows show as running or a prompt in the queue. */
    private val TypedChatTurn.ended: Boolean get() = status != TypedChatTurn.Status.Sending

    /**
     * Whether these rows hold [prompt] as a finished turn after [these]: the screen's turns before one it shows as
     * running. The row of a prompt that ran is where the screen shows it, or after it. A prompt the server never
     * received has no row there, and an earlier turn that asked the same thing is not taken for it: "yes" and "go
     * on" repeat in a chat (karga #29: a turn the screen showed as running came back as a second bubble of its prompt).
     */
    private fun List<TypedChatTurn>.holdsAfter(these: List<TypedChatTurn>, prompt: String): Boolean {
        val previous = these.lastOrNull() ?: return any { it.ended && it.asks(prompt) }
        val lastBefore = indexOfLast { it.ended && it.asks(previous.prompt) }
        return drop(lastBefore + 1).any { it.ended && it.asks(prompt) }
    }

    fun edit(value: String) {
        mutableState.write { it.withDraft(value).copy(composerNote = null) }
    }

    /**
     * BL-20: text shared from another app joins the draft after what is typed, on a new line unless the draft ends in
     * whitespace, with the provenance an edit gives ([TypedChatState.withDraft]). Nothing is sent. A transcript that
     * arrives later joins after it, as it does after typed text ([TypedChatState.acceptDictation]).
     */
    fun share(text: String) {
        mutableState.write { state ->
            val draft = state.draft
            val joined = when {
                draft.isBlank() -> text
                draft.last().isWhitespace() -> draft + text
                else -> "$draft\n$text"
            }
            state.withDraft(joined).copy(composerNote = null)
        }
    }

    /**
     * karga-dev #24 (Flow 44, W6): a line about the composer goes by itself after 4 s, as a toast does, unless the next
     * edit or send takes it sooner: both clear the line, and a timer that finds another line there, or none, does nothing.
     */
    private fun noteShown() {
        noteTimer?.cancel()
        val text = mutableState.value.composerNote ?: return
        noteTimer = scope.launch {
            delay(TRANSIENT_LINE_MS)
            mutableState.write { if (it.composerNote == text) it.copy(composerNote = null) else it }
        }
    }

    /** BL-20: a line above the composer that goes by itself, as the controller's own lines do ([noteShown]). */
    fun note(text: String) {
        mutableState.write { it.copy(composerNote = text) }
        noteShown()
    }

    private var releasing = false

    /**
     * karga-dev #24, #21: a reply ended (the state went from busy to not busy): the first message that waited goes as
     * the next turn. Called wherever a turn can end: its stream, the live watch, a reconnect.
     */
    private fun ended(before: TypedChatState) {
        if (before.busy && !mutableState.value.busy) scope.launch { release() }
    }

    /**
     * karga-dev #24, #21: the first message that waited goes as the next turn, once nothing runs. One at a time: the next
     * goes when that turn has ended, so two typed as two are two turns. BL-12: it goes with its pictures as it holds
     * them, and the port puts up inside the send those that are not on the server yet: a lost connection keeps it waiting
     * as a turn not sent yet, and a picture the server will not take brings it back here, with the line.
     */
    private suspend fun release() {
        if (releasing) return
        releasing = true
        try {
            while (true) {
                val head = mutableState.value.waiting.firstOrNull() ?: return
                if (mutableState.value.busy) return
                // BL-12: the text never goes without a picture that failed and has no bytes left, as Send's does not
                if (head.staged.any { it.attachment.state is KargaAttachState.Failed && it.held == null }) {
                    mutableState.write { it.givenBack(head, note = com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_FAILED_NOTE) }
                    noteShown()
                    continue
                }
                val line = mutableState.value.openFailed
                sendNow(
                    mutableState.value.copy(draft = head.text, draftSource = head.source, staged = head.staged, waiting = mutableState.value.waiting.drop(1)),
                    composer = mutableState.value,
                    submission = head.id.ifEmpty { newSubmission() },
                    wire = head.wire,
                )
                // BL-11: a message that waited goes by itself, not by the person's send: the line of a chat that could not
                // be opened stays, with its Retry
                if (line) mutableState.write { it.copy(openFailed = true) }
                return
            }
        } finally {
            releasing = false
        }
    }

    /**
     * karga-dev #21: pictures put on the server a moment ago come off it again: their message could not go yet. The older
     * wire alone (BL-12): there the server would hand them to the next prompt; on the wire of ids it keeps them for the
     * message that names them, and nothing names these.
     */
    private suspend fun takeOff(items: List<StagedAttachment>) {
        if (port.repeatsUnderId() == false) items.forEach { item -> item.path?.let { detachQuietly(it) } }
    }

    /** BL-63: takes [path] off the server's session, and says nothing whatever comes of it. */
    private suspend fun detachQuietly(path: String) {
        try {
            port.detach(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /**
     * BL-63: [items] are staged in a chat that is left for another: on the older wire its pictures that are up come off
     * its session now, before the port moves on ([takeOff]), since the next prompt there would take them. Started at
     * once, so the port still knows the chat left when it is asked.
     */
    private fun comeOff(items: List<StagedAttachment>) {
        val pictures = items.filter { it.path != null }
        if (pictures.isNotEmpty()) scope.launch(start = CoroutineStart.UNDISPATCHED) { takeOff(pictures) }
    }

    /** karga-dev #24, #21: Edit on a waiting message (F44.06): it goes back to the composer, its text before what is typed now. BL-11: it leaves the outbox; sent again, it is a new message with a new id. */
    fun takeBack(index: Int) {
        val current = mutableState.value
        val message = current.waiting.getOrNull(index) ?: return
        mutableState.write { current.takenBack(index) }
        withdraw(message)
    }

    /**
     * BL-11 (F44, W8): Edit on the message that waits for the connection. It is the composer's again, nothing goes out
     * for it, and its entry leaves: sent again, it is a new message.
     */
    fun takeBackUnsent() {
        val current = mutableState.value
        if (!current.unsent) return
        val last = current.turns.last()
        generation++
        active?.cancel()
        last.submission?.let { withdraw(it.id) }
        // BL-11: what was staged with it comes back as the turn holds it. BL-12: a file by its reference, Ready; a picture
        // with its bytes on the phone Ready with them, and on the wire of ids with its place on the server too, since
        // nothing takes it off there; one without bytes is marked to attach again, its place kept. On the older wire the
        // picture comes off the server below ([takeOff]), so it goes up again with its next message: its place is dropped
        val ids = port.repeatsUnderId() != false
        val back = last.staged.map { item ->
            val picture = item.attachment.kind == KargaAttachKind.Image
            val ready = if (picture) item.held != null else item.ref != null
            val state = if (ready) KargaAttachState.Ready else KargaAttachState.Failed(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN)
            item.copy(id = ++attachmentSeq, path = item.path.takeIf { ids }, mime = item.mime.takeIf { ids }, attachment = item.attachment.copy(state = state))
        }
        val pictures = last.staged.filter { it.attachment.kind == KargaAttachKind.Image }
        if (pictures.isNotEmpty()) scope.launch { takeOff(pictures) }
        mutableState.write { state ->
            state.copy(
                turns = state.turns.dropLast(1),
                // its text before what is typed now, as a waiting message taken back gives its text back
                draft = listOfNotNull(last.prompt, state.draft.takeIf { it.isNotBlank() }).joinToString("\n\n"),
                draftSource = last.source,
                staged = back + state.staged,
                composerNote = null,
            )
        }
        // BL-11: what waited behind it goes, as when a turn ends
        scope.launch { release() }
    }

    /** BL-11: [message] no longer waits (Edit, Stop, a picture to attach again): its entry leaves the outbox. */
    private fun withdraw(message: WaitingMessage) {
        if (message.id.isEmpty()) return
        withdraw(message.id)
    }

    /** BL-11: nothing goes out for the message [id] again unless it is sent again: its entry leaves the outbox. */
    private fun withdraw(id: String) {
        scope.launch { port.drop(id) }
    }

    /** BL-11: a message's identity from the tap. */
    private fun newSubmission(): String = java.util.UUID.randomUUID().toString()


    /** karga-dev #24, #21: Stop stops everything: what waited goes back to the composer, and nothing is sent. */
    private fun giveBackWaiting() {
        val current = mutableState.value
        if (current.waiting.isEmpty()) return
        val messages = current.waiting.toTypedArray()
        mutableState.write { current.copy(waiting = emptyList()).givenBack(*messages) }
        messages.forEach(::withdraw)
    }

    /**
     * karga-dev #24: the draft answers the card the bot waits on (a question, or a value it asks for), as a tap on
     * the card would. It may be the answer the card asks for, or something else the person has to say instead: the
     * bot gets it now, either way, and never waits for the card's timeout. False, and nothing changed, when no card
     * takes an answer or it could not be delivered (the text then takes the steer's road, as before).
     */
    private fun answerWithDraft(before: TypedChatState): Boolean {
        val text = before.draft.trim()
        if (text.isEmpty()) return false
        val turn = before.cardTurn() ?: return false
        val question = turn.question ?: return answerSecretWithDraft(before, turn, text)
        if (question.answer != null) return false
        if (!port.answerQuestion(question.requestId, text)) return false
        mutableState.write {
            before.withTurn(turn) { copy(question = question.copy(answer = text)) }.copy(draft = "", draftSource = PromptSource.Typed)
        }
        return true
    }

    /** [answerWithDraft] for a value the bot asks for. */
    private fun answerSecretWithDraft(before: TypedChatState, turn: TypedChatTurn, text: String): Boolean {
        val secret = turn.secret ?: return false
        if (!port.answerSecret(secret.requestId, text)) return false
        mutableState.write { before.withTurn(turn) { copy(secret = null) }.copy(draft = "", draftSource = PromptSource.Typed) }
        return true
    }

    fun useOriginal() {
        mutableState.write { it.useOriginal() }
    }

    /** "Use refined" (F08.05): the dictated part becomes the cleaned-up text again, when there is one. */
    fun useRefined() {
        mutableState.write { it.useRefined() }
    }

    /**
     * A settled transcription (F07.07, [TypedChatState.acceptDictation]): it joins the draft after any typed
     * text, raw ("Not refined") until clean-up answers; with a [refiner] it is cleaned up at once. It never sends.
     */
    fun acceptDictation(text: String) {
        // clean-up switched off (F25.03): the words land as heard, with no chip claiming anything
        if (refiner != null && !refineEnabled()) {
            mutableState.write { it.acceptDictation(text, null, DictationCleanup.Original) }
            return
        }
        mutableState.write { it.acceptDictation(text, null, DictationCleanup.NotRefined) }
        refine()
    }

    /** F25.03 "Clean up dictation"; read at each transcript. */
    var refineEnabled: () -> Boolean = { true }

    /**
     * K07 clean-up: set by the app when the server can clean up dictation; null leaves transcripts raw ("Not
     * refined"). Returns the cleaned text, or null when it could not.
     */
    var refiner: (suspend (String) -> String?)? = null

    /**
     * BL-30: told as each of the ways a stored chat comes up (F17) — a launch's restore, a chat tapped in the drawer,
     * a bot's chat — starts, answers or is outrun, after the state is written, so that the time to its first frame is
     * measured ([PaintTiming]). Null, as in the demo and the tests, is told nothing.
     */
    var opensTold: ((ChatOpening) -> Unit)? = null

    private fun tell(opening: ChatOpening) {
        opensTold?.invoke(opening)
    }

    /** Runs clean-up on the dictated part, and again from "Not refined · Retry" (F09.01, F09.05). */
    fun refine() {
        val run = refiner ?: return
        val source = mutableState.value.draftSource as? PromptSource.Dictated ?: return
        if (source.cleanup != DictationCleanup.NotRefined) return
        mutableState.write { it.refining() }
        scope.launch {
            val result = runCatching { run(source.original) }.getOrNull()
            mutableState.write { it.refined(source.original, result) }
        }
    }

    open fun send() = sendUnder(again = null)

    /**
     * [send], under the id [again] when a turn is sent again and its admission is not known (BL-11: the same id is
     * safe, for Hermes answers a repeat with the same admission); a new message has a new id.
     */
    private fun sendUnder(again: String?, wire: String? = null) {
        var before = mutableState.value
        // BL-12: the text never goes without a tile that failed. One with its bytes still on the phone is tried again with the
        // send, Ready; one without them (the server refused it, it is too large, its file is gone) keeps the message in the
        // composer, with the line that says so: the cross is how a person sends without it
        if (before.staged.any { it.attachment.state is KargaAttachState.Failed }) {
            if (before.staged.any { it.attachment.state is KargaAttachState.Failed && it.held == null }) {
                mutableState.write { before.copy(composerNote = com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_FAILED_NOTE) }
                noteShown()
                return
            }
            before = before.copy(staged = before.staged.map { if (it.attachment.state is KargaAttachState.Failed) it.copy(attachment = it.attachment.copy(state = KargaAttachState.Ready)) else it })
            mutableState.write { before }
        }
        // BL-10: a stored chat is on its way. The port is not on it yet (without a connection its record is still the
        // chat before's, and with one the chat is not resumed until the rows are read), so nothing goes now: the message
        // waits as this chat's, and goes when the chat is open. A file still going up belongs to it, as below.
        if (before.loadingChat) {
            if (before.staged.any { it.attachment.state is KargaAttachState.Uploading }) {
                mutableState.write { before.copy(composerNote = com.karga.android.ui.karga.chat.KargaChatCopy.STILL_UPLOADING) }
                noteShown()
                return
            }
            if (before.draft.isBlank()) return
            val id = again ?: newSubmission()
            val message = WaitingMessage(before.draft.trim(), before.draftSource, before.staged, id = id, wire = wire)
            mutableState.write { before.held(id, wire) }
            // BL-11: kept at once, under the chat being opened: the app may stop before it opens
            scope.launch { port.keep(message) }
            return
        }
        // karga-dev #24: a message typed while the bot waits on a question or a value is that card's answer, and
        // reaches the bot at once. A steer would wait for the card: Hermes delivers steers once the current tool
        // batch ends, and joins those typed meanwhile into one row.
        if (before.busy || before.waiting.isNotEmpty()) {
            // karga-dev #24: a message typed while the bot waits on a question or a value is that card's answer, and
            // reaches the bot at once. A steer would wait for the card: Hermes delivers steers once the current tool
            // batch ends, and joins those typed meanwhile into one row.
            if (before.busy && before.staged.isEmpty() && answerWithDraft(before)) return
            // karga-dev #21: a file still going up belongs to this message: nothing leaves before it is ready
            if (before.staged.any { it.attachment.state is KargaAttachState.Uploading }) {
                mutableState.write { before.copy(composerNote = com.karga.android.ui.karga.chat.KargaChatCopy.STILL_UPLOADING) }
                noteShown()
                return
            }
            // karga-dev #24, #21: a message typed while a reply runs, or behind one that waits, waits as the next message,
            // with what is staged with it, and goes when nothing runs (release). It used to be steered into the reply:
            // Hermes delivers a steer only once the current tool batch ends, and joins those typed meanwhile into one row.
            if (before.draft.isBlank()) return
            val id = again ?: newSubmission()
            val message = WaitingMessage(before.draft.trim(), before.draftSource, before.staged, id = id, wire = wire)
            mutableState.write { before.held(id, wire) }
            // BL-11: what waits is the outbox's, so that it is there again when the chat is reopened or the app runs again
            scope.launch { port.keep(message) }
            return
        }
        if (!before.canSend) return
        sendNow(mutableState.value, submission = again ?: newSubmission(), wire = wire)
    }

    /**
     * The draft goes now, as a turn of its own (karga-dev #24, #21: the one road every message takes, a waiting one too).
     * [composer] is the composer as the person has it when a message that waited goes from the line: what is typed
     * there, and what is staged with it, stays.
     */
    private fun sendNow(before: TypedChatState, composer: TypedChatState? = null, submission: String, wire: String? = null) {
        // BL-12: a picture that is not on the server yet goes with the turn, its bytes with it: the port puts it up inside
        // the send, right before the submit that names it, from any connection, and never sends the text without it
        val request = ++generation
        val ready = before.staged.going()
        // BL-11: the text that goes out is worked out once: the turn keeps it, so that a send again under its id, and a
        // Retry, use it as it came, with its references (Hermes knows the message under the id by that text)
        val text = wire ?: composedPrompt(before)
        val begun = before.begin(Submission(submission, admitted = false), text, ready)
        // the pictures go with the text; their thumbnails are kept with the row the server gives the message (F19.05)
        val pictures = picturesOf(ready)
        val sent = begun.copy(
            staged = emptyList(),
            turns = begun.turns.dropLast(1) + begun.turns.last().copy(attachments = ready.map { it.attachment }),
        )
        mutableState.write {
            composer?.let {
                sent.copy(draft = it.draft, draftSource = it.draftSource, staged = it.staged, composerNote = it.composerNote)
            } ?: sent
        }
        // a new message ends the listening for the previous turn, so its late review summary is not shown here.
        // BL-11: [wire] is the text that went out the first time, when the message is sent again under its id; it is
        // the kept message's too, so that only a message that left before is kept as Sent. The message is the outbox's
        // from here, before its frame goes out. BL-12: the pictures go with it as it holds them, for the submit to name
        stream(text, request, pictures, submission, kept = WaitingMessage(before.draft, before.draftSource, ready, id = submission, wire = wire), staged = ready)
    }

    /**
     * Follows the reply to [text], the turn just begun in the state. [request] is that turn's, so an older reply never
     * lands on it. [submission] is the message's identity (BL-11); null for a command's turn, which is no message of
     * the outbox and goes as the port sends any prompt. [staged] is what went with the message as it left the composer
     * (BL-12): the port names the pictures that are on the server.
     */
    private fun stream(text: String, request: Long, pictures: List<SentPicture> = emptyList(), submission: String? = null, kept: WaitingMessage? = null, staged: List<StagedAttachment> = emptyList()) {
        turnBegunAt = System.nanoTime()
        sending = submission
        active?.cancel()
        active = scope.launch {
            // BL-12: the server would not take a picture as the send put it up: the message is the composer's again, and
            // its entry left with the port's word, so nothing more is withdrawn here
            var refused = false
            try {
                // BL-11: kept before the frame goes out, on this the one scope: the port then finds the entry and marks it Sent
                kept?.let { port.keep(it) }
                val flow = if (submission == null) port.send(text, pictures) else port.send(text, pictures, submission, staged)
                flow.takeWhile { update ->
                    if (request != generation) return@takeWhile false
                    if (update is TypedChatUpdate.Admitted) admittedAt[update.id] = System.nanoTime()
                    val was = mutableState.value
                    if (update is TypedChatUpdate.PicturesRefused) {
                        refused = true
                        picturesRefused(update.name)
                    }
                    mutableState.write { it.apply(update) }
                    madeWhole(was, update)
                    // a line the port puts above the composer goes as the controller's own do (Flow 44, W6)
                    if (update is TypedChatUpdate.ComposerNote) noteShown()
                    endedByServer(was, update)
                    ended(was)
                    // keep listening after Complete: Hermes sends its background review summary afterwards
                    true
                }.collect()
            } catch (_: IOException) {
                // Preserve the submitted text and any partial reply. Do not resend automatically.
            }
            if (request == generation) {
                val was = mutableState.value
                mutableState.write { it.streamEnded() }
                // BL-11: the turn ended before Hermes was heard to have the message: nothing more goes out for it, and
                // it keeps its id, so that Retry is safe
                if (!refused) mutableState.value.turns.lastOrNull()?.submission?.let { withdraw(it.id) }
                ended(was)
            }
            if (sending == submission) sending = null
        }
    }

    /**
     * BL-12: the server would not take the message's picture [name] as its send put it up. The turn does not stay: the
     * message is the composer's again, its text before what is typed now, that picture as the failed-upload tile with
     * nothing kept to put it up again, and the line that says so, as a picture refused before its message was. The
     * pictures that are the phone's still wait with it, Ready. Nothing goes out for it, and its entry left with the port.
     */
    private fun picturesRefused(name: String) {
        val current = mutableState.value
        val last = current.turns.lastOrNull() ?: return
        if (!last.madeHere || last.submission?.admitted != false) return
        mutableState.write {
            current.copy(
                turns = current.turns.dropLast(1),
                draft = listOfNotNull(last.prompt, current.draft.takeIf { it.isNotBlank() }).joinToString("\n\n"),
                draftSource = last.source,
                staged = last.staged.map { item ->
                    if (item.attachment.name != name) item.copy(id = ++attachmentSeq)
                    else item.copy(id = ++attachmentSeq, held = null, attachment = item.attachment.copy(state = KargaAttachState.Failed(ATTACH_FAILED_REASON)))
                } + current.staged,
                composerNote = com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_FAILED_NOTE,
            )
        }
        noteShown()
    }

    /**
     * Submits [message] as the next turn with the bubble showing [display]: a command's `send` directive (F20.04),
     * where Hermes' text goes on the wire and the user keeps the command as typed. The staged files are not this
     * turn's: they stay in the composer. False, and nothing sent, while a reply is running: a command does not steer
     * it, and the caller keeps the text. The same while a stored chat loads (BL-10): the port is not on it yet.
     */
    open fun submit(message: String, display: String): Boolean {
        val base = mutableState.value
        if (base.busy || base.loadingChat || message.isBlank() || display.isBlank()) return false
        // an attachment still uploading is not this turn's either; the command waits
        if (base.staged.any { it.attachment.state is KargaAttachState.Uploading }) return false
        val request = ++generation
        // the bubble is the command as it was typed; the staged files stay in the composer
        val begun = base.copy(draft = display, draftSource = PromptSource.Typed, staged = emptyList()).begin()
        mutableState.write { begun.copy(staged = base.staged) }
        stream(message, request)
        return true
    }

    /**
     * Answers the open approval on the active turn. The card changes only when the port delivered the answer, so a
     * failed delivery leaves it pending and the user can try again.
     */
    /**
     * Answers the masked input on the active turn (F13). An empty value declines. The sheet closes only when the answer
     * was delivered; the return value says whether it was.
     */
    open fun answerSecret(value: String): Boolean {
        val current = mutableState.value
        val turn = current.cardTurn() ?: return false
        val secret = turn.secret ?: return false
        if (!port.answerSecret(secret.requestId, value)) return false
        mutableState.write { current.withTurn(turn) { copy(secret = null) } }
        return true
    }

    /** Answers the open question on the active turn. An empty answer skips it. The card changes only when delivered. */
    open fun answerQuestion(answer: String) {
        val current = mutableState.value
        val turn = current.cardTurn() ?: return
        val question = turn.question ?: return
        if (question.answer != null) return
        if (!port.answerQuestion(question.requestId, answer)) return
        mutableState.write { current.withTurn(turn) { copy(question = question.copy(answer = answer)) } }
    }

    open fun answerApproval(answer: TurnApprovalAnswer) {
        val current = mutableState.value
        val turn = current.cardTurn() ?: return
        val approval = turn.approval ?: return
        if (approval.answered != null) return
        if (!port.answer(approval.requestId, answer)) return
        mutableState.write { current.withTurn(turn) { copy(approval = approval.copy(answered = answer)) } }
    }

    /** The turn whose cards are on screen (M2.0): the running one, else the last. */
    private fun TypedChatState.cardTurn(): TypedChatTurn? =
        turns.firstOrNull { it.turnId != null && it.turnId == runningTurnId } ?: turns.lastOrNull()

    private fun TypedChatState.withTurn(turn: TypedChatTurn, update: TypedChatTurn.() -> TypedChatTurn): TypedChatState {
        val index = turns.indexOfFirst { it === turn }
        return if (index < 0) this else copy(turns = turns.subList(0, index) + turn.update() + turns.subList(index + 1, turns.size))
    }

    /**
     * Stops the running reply (F06.04). The turn ends as interrupted and keeps the partial reply, and Hermes is asked
     * to stop too. A late update from the stopped stream is ignored.
     */
    open fun stop() {
        val current = mutableState.value
        if (!current.busy) return
        val runningHere = current.turns.firstOrNull { it.turnId != null && it.turnId == current.runningTurnId }
        if (runningHere != null && runningHere !== current.turns.last()) {
            // another device's turn runs and the phone's own prompt waits behind it: only the running turn ends here
            mutableState.write { current.runningEnded() }
        } else {
            generation++
            active?.cancel()
            mutableState.write { current.streamEnded() }
            // BL-11: the turn is no longer wanted: its message leaves the outbox, and keeps its id on the turn for Retry
            current.turns.lastOrNull()?.submission?.let { withdraw(it.id) }
        }
        giveBackWaiting()
        scope.launch { port.interrupt() }
    }

    private var historyLoaded = false

    /**
     * The chat Retry opens again ([retryOpen]): the stored id of a chat that could not be opened; null for the chat a
     * launch restores. It says nothing while [TypedChatState.openFailed] is false.
     */
    private var failedOpen: String? = null

    /**
     * How many chats have been shown on this screen: a new chat, one opened from the list, a bot's chat, or the last one
     * a launch restored. The screen reads a chat's model and level again whenever it changes: the restored chat is on
     * screen with no chat id of its own, so New chat over it changed nothing the screen reads by (karga-dev #27: the
     * new chat kept the restored chat's level).
     */
    private val shown = MutableStateFlow(0)
    val chatsShown = shown.asStateFlow()

    /**
     * No chat is current from this moment, before the screen shows a new one: a read for the new chat must not find the
     * chat before's session while its record is still being forgotten (karga-dev #27). The work is the caller's to wait
     * for (BL-63: a file staged in the chat before goes up again in the new one once it is forgotten).
     */
    private fun leaveForNewChat(): Job? {
        port.leaveChat()
        return scope.launch { port.forgetSession(); bringBack(emptyList()) }
    }

    /** The turn the port marked as running in a transcript it read: none when the server has nothing in flight. */
    private fun runningId(turns: List<TypedChatTurn>): String? = turns.lastOrNull { it.turnId != null && it.status == TypedChatTurn.Status.Sending }?.turnId

    /** Loads the stored chat's earlier turns, once: the chat a launch restores (F06). A chat that already has turns is left as it is. */
    fun loadHistory() {
        if (historyLoaded) return
        historyLoaded = true
        restore()
    }

    /** The chat a launch restores is read and shown; again from Retry when it could not be (F17). */
    private fun restore() {
        val mine = ++opens
        // a chat that already has turns is left as it is: its rows are read, which settles the chat on the port, and not shown
        val had = mutableState.value.turns.isNotEmpty()
        mutableState.write { if (it.turns.isEmpty()) it.copy(loadingChat = true, openFailed = false) else it }
        tell(ChatOpening.Started(PaintTiming.Kind.RESTORE))
        open(mine, retry = null, read = { port.history() }, opened = { turns -> if (!had && turns.isNotEmpty()) shown.write { it + 1 } }) { result, live ->
            when {
                result is ChatOpen.Opened && had -> live.copy(loadingChat = false, openFailed = false)
                // a turn the server has running as the chat is read is shown in flight, and followed (M2.0)
                result is ChatOpen.Opened -> opened(result, live).copy(loadingChat = false, openFailed = false)
                result == ChatOpen.None -> live.copy(loadingChat = false, openFailed = false)
                // refused, or not answered: a launch has no chat before, so the greeting stays, with the line
                else -> live.copy(loadingChat = false, openFailed = true)
            }
        }
    }

    /**
     * BL-14: whether [id] is the chat on screen, or on its way there. A chat that a launch restored or that was started
     * here has no [TypedChatState.openId]: the port knows its stored id. A chat that could not be opened is not the one
     * on screen: the one before is back, or a new one.
     */
    fun shows(id: String): Boolean = (mutableState.value.openId ?: port.storedChat()) == id

    /**
     * Replaces the chat on screen with a stored one (F17): from the drawer, the search, a tapped notice (BL-14) or
     * Branch from here (BL-21). A reply that runs in the chat on screen goes on in its chat on the server, as a switch
     * of bots leaves it (BL-24): its follower here ends, and the chat it ran in is left as a switch leaves it, so when
     * the chat asked for cannot be opened, a new chat is there, never that one half followed. A message that waits for
     * the connection (BL-11) runs nothing: the chat opens over it, its send is given up, and the message stays its own
     * chat's in the outbox. The chat on screen already ([shows]), or on its way there, is not read again and its reply
     * is not left: the drawer or the search closes, and that is all; unless the line of a chat that could not be opened
     * is showing, which goes as any open does. Returns true when the chat asked for is on screen or being loaded.
     *
     * BL-63: what is staged goes with the draft, made fit for the chat being opened ([forAnotherChat]); when the chat
     * cannot be opened it is the composer's still, once, whatever chat is on screen then.
     */
    fun openChat(id: String): Boolean {
        val current = mutableState.value
        if (shows(id) && !current.openFailed) return true
        val left = current.busy && !current.unsent
        generation++
        if (current.unsent || left) active?.cancel()
        shown.write { it + 1 }
        val mine = ++opens
        val before = mutableState.value
        // the chat being opened shows placeholders at once, not the previous chat and not the empty greeting, and is the
        // chat on screen from now on (its id marks it in the drawer). The draft stays and can be edited: what is typed
        // and staged from here on is the chat's when it opens. BL-63: what was staged goes with it
        val staged = before.staged.map { it.forAnotherChat() }
        mutableState.write { TypedChatState(draft = before.draft, draftSource = before.draftSource, staged = staged, loadingChat = true, openId = id) }
        comeOff(before.staged)
        startAgain(staged)
        tell(ChatOpening.Started(PaintTiming.Kind.OPEN))
        // BL-11: the message that waited for the connection is not put back as it was: its send was given up with the
        // open, so the outbox brings it back, and sends it again under its id, with the chat's waiting ones behind it
        val unsent = current.unsent
        open(
            mine,
            retry = id,
            read = { port.openChat(id) },
            failed = {
                if (left) leaveForNewChat()
                else if (unsent) scope.launch { bringBack(before.turns.dropLast(1)) }
            },
        ) { result, live ->
            if (result is ChatOpen.Opened) {
                // a turn the server has running as the chat is read is shown in flight, and followed (M2.0)
                opened(result, live).copy(loadingChat = false)
            } else if (left) {
                // the chat it opened over was left: a new chat is here, with the line, as a switch of bots leaves one
                live.copy(loadingChat = false, openFailed = true, openId = null)
            } else {
                // the chat before comes back as it was, with what was typed and staged meanwhile (what was sent is back in
                // the composer, and the chat's own waiting alone stays): the port never moved. BL-63: what was staged
                // before went with the draft, and is the composer's still, once
                live.copy(
                    turns = (if (unsent) before.turns.dropLast(1) else before.turns) + live.turns,
                    runningTurnId = before.runningTurnId ?: live.runningTurnId,
                    waiting = before.waiting + live.waiting,
                    loadingChat = false,
                    openFailed = true,
                    openId = before.openId,
                )
            }
        }
        return true
    }

    /**
     * Bots (F38.01–F38.05): the bot on screen changed. The chat on screen is left as it is on the server — a reply
     * still running keeps running in its own bot — and [id], that bot's chat, opens in its place with [draft] in the
     * composer and [staged], what was staged in that bot's composer when it was left (BL-63, made fit for the chat it
     * opens, [forAnotherChat]); null opens a new chat. A chat that cannot be opened leaves that bot's new chat, with the
     * line that says so, never the other bot's.
     */
    fun switchBot(id: String?, draft: String, staged: List<StagedAttachment> = emptyList()) {
        generation++
        shown.write { it + 1 }
        active?.cancel()
        opening?.cancel()
        val before = mutableState.value
        comeOff(before.staged)
        val travelled = staged.map { it.forAnotherChat() }
        if (id == null) {
            // BL-11: what waits in the chat left, and what has not left the phone, stays the outbox's under its key, and
            // comes back in that bot's next new chat
            opens++
            val left = leaveForNewChat()
            mutableState.write { TypedChatState(draft = draft, staged = travelled) }
            startAgain(travelled, left)
            tell(ChatOpening.Started(PaintTiming.Kind.BOT))
            tell(ChatOpening.Answered(0))
            return
        }
        val mine = ++opens
        mutableState.write { TypedChatState(draft = draft, staged = travelled, loadingChat = true, openId = id) }
        startAgain(travelled)
        tell(ChatOpening.Started(PaintTiming.Kind.BOT))
        open(
            mine,
            retry = id,
            read = { port.openChat(id) },
            // a chat that cannot be opened leaves a new chat: no chat is current, as a new chat leaves none
            failed = { leaveForNewChat() },
        ) { result, live ->
            if (result is ChatOpen.Opened) {
                opened(result, live).copy(loadingChat = false)
            } else {
                live.copy(loadingChat = false, openFailed = true, openId = null)
            }
        }
    }

    /**
     * One operation opens a stored chat on screen, for the three ways a chat comes up (F17): from the list, by a
     * launch's restore, with its bot. [read] asks the port for it. With no connection the answer is [ChatOpen.NotConnected]
     * at once: the screen keeps its placeholders, with the connection line, and the chat is asked again once the
     * connection is up, for as long as [mine] is the newest open; the greeting is never shown for a chat that has a
     * record. The open before, if one is under way, is cancelled first, and this one is cancelled by the next open, new
     * chat or bot switch: that is [opens]' second line. When [mine] is no longer [opens] as an answer lands, the answer
     * gives up silently and nothing is written. What was typed and staged meanwhile is the state as it is when the
     * answer lands, which [show] is given, never a snapshot from before the load; what was sent meanwhile waited for
     * this chat: it goes as the chat's when the chat is open, and comes back to the composer when it is not. A chat
     * that cannot be opened leaves its line, and [retry] is the chat Retry opens then (null for the chat a launch
     * restores); [failed] is what else that means, and [opened] is told the rows that were shown.
     */
    private fun open(
        mine: Long,
        retry: String?,
        read: suspend () -> ChatOpen,
        failed: () -> Unit = {},
        opened: (List<TypedChatTurn>) -> Unit = {},
        show: (ChatOpen, TypedChatState) -> TypedChatState,
    ) {
        // while the screen shows a chat on its way, what is sent waits for that chat: it comes back if the chat does not open
        val held = mutableState.value.loadingChat
        opening?.cancel()
        opening = scope.launch {
            var result = ask(read)
            while (result == ChatOpen.NotConnected) {
                // BL-08: wait for the connection. It can still say Online for a moment while the ask fails at once (the
                // status is written on another thread), so a connection that is up at once is waited for a moment longer
                // before the ask: never a spin on the chat's thread
                val up = withTimeoutOrNull(REASK_MS) { port.connection().first { it == ConnectionNote.Online }; true } ?: false
                if (up) delay(REASK_MS) else port.connection().first { it == ConnectionNote.Online }
                if (mine != opens) return@launch
                result = ask(read)
            }
            if (mine != opens) return@launch
            if (result is ChatOpen.Opened) {
                failedOpen = null
                mutableState.write { show(result, it) }
                tell(ChatOpening.Answered(result.turns.size))
                opened(result.turns)
                // BL-11: what the outbox holds for the chat comes back first, oldest first; then what was sent while the
                // chat loaded goes, as its next turn
                scope.launch { bringBack(result.turns, result.ids); release() }
            } else {
                failedOpen = retry
                if (result == ChatOpen.None) {
                    // BL-11: a chat without a record is a new one: what was sent while it loaded is its, and goes; what was
                    // typed into it before is its too
                    mutableState.write { live -> show(result, live) }
                    tell(ChatOpening.Answered(0))
                    scope.launch { bringBack(emptyList()); release() }
                    return@launch
                }
                // BL-11: the chat did not open: what was sent for it is back in the composer in a moment, and nothing goes
                // out for it on its own: its entries leave
                if (held) mutableState.value.waiting.forEach { withdraw(it.id) }
                mutableState.write { live -> show(result, if (held) live.unsent() else live) }
                tell(ChatOpening.Answered(null))
                failed()
            }
        }
    }

    /** The port's answer; one the port could not give at all is a failure with no reason. */
    private suspend fun ask(read: suspend () -> ChatOpen): ChatOpen = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ChatOpen.Failed(null)
    }

    /**
     * Retry on the line of a chat that could not be opened (F17): the same chat is opened again, as [openChat] opens
     * one, and the chat a launch restores is read again. Nothing while no line is shown.
     */
    fun retryOpen() {
        if (!mutableState.value.openFailed) return
        val id = failedOpen ?: run {
            restore()
            return
        }
        openChat(id)
    }

    /** The chats for the drawer (F17), or that they could not be read (BL-25). */
    suspend fun chats(): ChatListRead = port.chats()

    /** BL-26: the chats the server finds for a search's query ([TypedChatPort.searchChats]). */
    suspend fun searchChats(query: String): ChatListRead = port.searchChats(query)

    /** BL-21: whether the wire can branch the chat on screen at a reply's row. */
    fun branchesAtRows(): Boolean = port.branchesAtRows()

    /** BL-21: Branch from here for the chat on screen ([TypedChatPort.branchAt]). */
    open suspend fun branchAt(row: Long, requestKey: String): ChatBranchResult = port.branchAt(row, requestKey)

    /** BL-21: the stored id of the chat on screen as [shows] compares it: the one opened, else the port's. */
    fun shownChat(): String? = mutableState.value.openId ?: port.storedChat()

    open suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult = port.renameChat(id, title, requestKey)

    open suspend fun setPinned(chat: ChatSummary, pinned: Boolean, requestKey: String): ChatPinResult = port.setPinned(chat, pinned, requestKey)

    open suspend fun exportChat(chat: ChatSummary): ChatExportResult = port.exportChat(chat)

    open suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult = port.branchChat(parentId, requestKey)

    /** BL-24: the key of the delete of each chat whose answer is not confirmed yet: the same tap again sends the same write. */
    private val deleteKeys = HashMap<String, String>()

    /**
     * Deletes a stored chat (F17.05) and answers how it ended ([ChatDeleteResult]). BL-24: on [ChatDeleteResult.Deleted]
     * the chat deleted is left when it is on screen now ([shows]), as [newChat] leaves one and without its early return: its
     * follower and its opening end, the port forgets it, and a new chat is there with nothing of it, what waited included
     * (the port's outbox dropped it with the chat). A chat opened by the person while the delete was on its way stays.
     * Any other outcome changes nothing here; the key is kept only for one that was not confirmed.
     */
    open suspend fun deleteChat(id: String): ChatDeleteResult {
        val key = deleteKeys[id] ?: UUID.randomUUID().toString().also { deleteKeys[id] = it }
        val result = port.deleteChat(id, key)
        if (result != ChatDeleteResult.Unconfirmed) deleteKeys -= id
        if (result == ChatDeleteResult.Deleted && shows(id)) leaveScreenForNewChat()
        return result
    }

    /** A Hermes setting, read only (Settings, F24). */
    open suspend fun setApprovalMode(mode: String): Boolean? = port.setApprovalMode(mode)
    suspend fun setting(key: String): String? = port.setting(key)

    /** F06.07 Retry under the last turn: that turn's, as [retry] sends it. */
    open fun retry() {
        val last = mutableState.value.turns.lastOrNull() ?: return
        retry(last)
    }

    /**
     * Sends a prompt again as a new turn (F06.07 Retry): the turn the action stands under, old or new (BL-21), not only
     * the last. The new turn goes at the end, whatever place the first had, and the turn it came from stays where it
     * is; any text the user had typed stays in the composer. While a reply runs, a chat loads or a message waits for
     * the connection, it waits as the next message, as one typed now would, and goes after: before, it did nothing,
     * and the banner's Retry under an older interrupted turn sent the newest prompt.
     *
     * BL-12: it is the turn's own message that goes again, with what was staged with it as the turn holds it (pictures
     * on the server by their place, with their bytes while it has them; files by their reference), never what is in the
     * composer by then, which is the next message's: before, the composer's pictures and files went with the old
     * message, under an id Hermes might have under another text. A picture of the turn's that is marked, the server
     * having lost it with no bytes to put it up again, can go with nothing; nor can the tile of a picture in a chat
     * read from the server's rows, which names no place and holds no bytes (BL-21): the message is the composer's
     * again with all the turn holds, the picture to attach it again, and nothing is sent. A reference the prompt's
     * text holds already is not added again ([withReferences]).
     */
    open fun retry(turn: TypedChatTurn) {
        val current = mutableState.value
        if (current.turns.isEmpty() || turn.prompt.isBlank()) return
        // BL-12: a picture the server lost, with no bytes left to put it up again, is marked on the turn
        val lost = turn.staged.any { it.attachment.state is KargaAttachState.Failed }
        // BL-21: a tile of a picture with no staged picture beside it is one the rows of a stored chat gave: it names no
        // place on the server and the phone holds no bytes of it, so nothing of it can go again. It was sent: it comes
        // back as a tile to attach again or remove
        val fromRows = turn.attachments
            .takeIf { tiles -> tiles.any { it.kind == KargaAttachKind.Image } && turn.staged.none { it.attachment.kind == KargaAttachKind.Image } }
            .orEmpty()
            .map { StagedAttachment(0, it.copy(state = KargaAttachState.Failed(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN_OR_REMOVE)), ref = null) }
        if (lost || fromRows.isNotEmpty()) {
            mutableState.write { state ->
                state.copy(
                    draft = listOfNotNull(turn.prompt, state.draft.takeIf { it.isNotBlank() }).joinToString("\n\n"),
                    draftSource = turn.source,
                    // all the turn holds comes back, as it holds it, and nothing of it is dropped without a word: a
                    // picture to attach again as it is marked, a good one Ready where the server keeps it or with its
                    // bytes, a file Ready by its reference; then the rows' tile
                    staged = (turn.staged + fromRows).map { it.copy(id = ++attachmentSeq) } + state.staged,
                    composerNote = if (lost) com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_FAILED_NOTE else com.karga.android.ui.karga.chat.KargaChatCopy.PICTURE_NOT_ON_PHONE_NOTE,
                )
            }
            noteShown()
            return
        }
        // BL-11: a turn whose admission is not known goes again under its own id, which is safe, with the text that went
        // out under it (Hermes knows the message by that text; another is refused), where the wire repeats under an id;
        // an admitted one is a new message, and so is every Retry on the older wire, where nothing is admitted and
        // nothing goes again under an id: as before BL-11. A new message keeps no text as gone out: it never did
        val again = turn.submission?.takeIf { !it.admitted }?.id?.takeIf { port.repeatsUnderId() != false }
        val ready = turn.staged.filter { it.attachment.state == KargaAttachState.Ready }
        val submission = again ?: newSubmission()
        // the text that went out under the id, as it came; a new message is composed as the first was ([withReferences])
        val wire = again?.let { turn.wire }
        if (current.busy || current.loadingChat || current.waiting.isNotEmpty()) {
            // as a message typed now: it waits as this chat's, with what the turn held, and goes when the chat is open or nothing runs
            val message = WaitingMessage(turn.prompt, turn.source, ready, id = submission, wire = wire)
            mutableState.write { current.copy(waiting = current.waiting + message) }
            scope.launch { port.keep(message) }
            return
        }
        val text = wire ?: withReferences(turn.prompt, ready)
        val request = ++generation
        // the pictures go with the text; their thumbnails are kept with the row the server gives the message (F19.05)
        val pictures = picturesOf(ready)
        mutableState.write {
            it.again(turn, Submission(submission, admitted = false), text, ready).let { begun ->
                begun.copy(turns = begun.turns.dropLast(1) + begun.turns.last().copy(attachments = ready.map { it.attachment }))
            }
        }
        // a new message ends the listening for the previous turn, so its late review summary is not shown here
        stream(text, request, pictures, submission, kept = WaitingMessage(turn.prompt, turn.source, ready, id = submission, wire = wire), staged = ready)
    }

    /** The text sent to Hermes: the draft, with the references of the attachments that are ready (F19), as [withReferences] gives it. */
    private fun composedPrompt(state: TypedChatState): String = withReferences(state.draft, state.staged)

    /**
     * The text a message goes out under (F19): its words, then the reference of each file staged with it. A reference
     * the words hold already is not added again (BL-21): the row of a merged turn keeps the row's text, references and
     * all, beside what was staged with the message, and a Retry of it goes by this road as every message does, at
     * once or once what it waited for has ended.
     */
    private fun withReferences(text: String, staged: List<StagedAttachment>): String =
        (listOf(text) + staged.mapNotNull { it.ref }.filter { it !in text }).joinToString(" ")

    /** The pictures among what is staged, as they go with a message (F19.05). */
    private fun picturesOf(ready: List<StagedAttachment>): List<SentPicture> = ready.mapNotNull { staged ->
        val attachment = staged.attachment
        attachment.takeIf { it.kind == KargaAttachKind.Image }?.preview?.let { SentPicture(attachment.name, attachment.size, it) }
    }

    /**
     * BL-12: what goes with a message as it leaves: every ready tile, and a picture that failed with its bytes still on the
     * phone, Ready again, to be put up inside the send. Never a tile that failed without them.
     */
    private fun List<StagedAttachment>.going(): List<StagedAttachment> =
        map { if (it.attachment.state is KargaAttachState.Failed && it.held != null) it.copy(attachment = it.attachment.copy(state = KargaAttachState.Ready)) else it }
            .filter { it.attachment.state == KargaAttachState.Ready }

    /**
     * Stages a file or photo for the next prompt (F19). Its tile shows Uploading until the server takes it, then Ready,
     * or Failed with the reason. Only a ready attachment is sent with the message.
     */
    open fun addAttachment(name: String, size: String, kind: KargaAttachKind, mime: String, bytes: ByteArray) {
        // BL-12: Hermes takes at most [MAX_PICTURES] pictures with a message. Where it queues pictures itself it refuses
        // the next upload at ten, and the tile says so; on the wire of ids it keeps every upload, so the chip refuses the
        // next one as the server refuses it there, before any bytes go up
        if (kind == KargaAttachKind.Image && port.repeatsUnderId() != false &&
            mutableState.value.staged.count { it.attachment.kind == KargaAttachKind.Image && it.attachment.state !is KargaAttachState.Failed } >= MAX_PICTURES
        ) {
            refuseAttachment(name, size, kind, ATTACH_FAILED_REASON)
            return
        }
        val id = ++attachmentSeq
        val tile = KargaAttachment(name, size, kind, KargaAttachState.Uploading(null))
        // BL-63: its bytes are the tile's from here, a picture's as [StagedAttachment.held] and a file's as [StagedAttachment.fileBytes]:
        // a tile that goes to another chat before its upload answers starts again there, from them ([forAnotherChat])
        val kept = HeldAttachment(mime, bytes)
        mutableState.write {
            it.copy(staged = it.staged + StagedAttachment(id, tile, ref = null, held = kept.takeIf { kind == KargaAttachKind.Image }, fileBytes = kept.takeIf { kind == KargaAttachKind.File }))
        }
        scope.launch { upload(id, name, kind, kept, ATTACH_FAILED_REASON) }
    }

    /**
     * The upload of the tile [id] (F19), from the bytes [kept]: the tiles show the photo itself where the phone can open
     * one (F19.03–F19.05); a file keeps its glyph. Made before the upload so the ring runs over the picture, and off the
     * main thread. Then Uploading until the server takes it, then Ready, or Failed with [refused]. Only a ready attachment
     * is sent with the message. BL-63: a tile that left for another chat meanwhile ([forAnotherChat]) is left to the
     * upload started there: this one's answer lands on nothing, and on the older wire its picture comes off the session
     * it went up on.
     */
    private suspend fun upload(id: Int, name: String, kind: KargaAttachKind, kept: HeldAttachment, refused: String) {
        val bytes = kept.bytes()
        val preview = if (kind != KargaAttachKind.Image || bytes == null) {
            null
        } else {
            runCatching { withContext(previewDispatcher) { picturePreview(bytes) } }.getOrNull()
        }
        mutableState.write {
            it.withStaged(id) { item ->
                item.copy(attachment = item.attachment.copy(preview = preview))
            }
        }
        // karga-dev #21: while a reply runs, or a message waits, the picture stays on the phone: the server hands what it
        // holds to whichever turn starts next. It goes up right before its own message.
        if (mutableState.value.let { it.busy || it.waiting.isNotEmpty() }) {
            mutableState.write {
                it.withStaged(id) { item ->
                    item.copy(attachment = item.attachment.copy(state = KargaAttachState.Ready), held = kept)
                }
            }
            return
        }
        if (bytes == null) {
            // BL-63: a tile whose kept bytes are gone is one nothing can put up
            mutableState.write { it.withStaged(id) { item -> item.copy(attachment = item.attachment.copy(state = KargaAttachState.Failed(refused)), held = null, fileBytes = null) } }
            return
        }
        val attached = try {
            port.attach(name, kept.mime, bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AttachOutcome.Refused
        }
        if (mutableState.value.staged.none { it.id == id }) {
            // BL-63: the tile is gone from the composer, gone to another chat or removed: its answer lands on nothing, and
            // on the older wire the picture comes off the session it went up on, for the next prompt there
            val path = (attached as? AttachOutcome.Up)?.path
            if (path != null && port.repeatsUnderId() == false) detachQuietly(path)
            return
        }
        mutableState.write {
            it.withStaged(id) { item ->
                when (attached) {
                    is AttachOutcome.Up -> {
                        // BL-12: on the wire of ids the bytes stay with the picture the server holds, until Hermes has its message
                        val keeps = kind == KargaAttachKind.Image && attached.path != null && port.repeatsUnderId() != false
                        item.copy(
                            attachment = item.attachment.copy(state = KargaAttachState.Ready), ref = attached.ref, path = attached.path, mime = attached.mime,
                            held = if (keeps) kept else null,
                        )
                    }
                    // BL-12: no socket is up, or the upload was lost with the connection: the picture stays on the phone, Ready
                    // with its bytes, and goes up right before its message ([TypedChatPort.send]). A file has no bytes kept
                    // for it: its tile is the failed one, as before, and no message goes without it
                    AttachOutcome.Lost -> if (kind == KargaAttachKind.Image) item.copy(attachment = item.attachment.copy(state = KargaAttachState.Ready), held = kept)
                    else item.copy(attachment = item.attachment.copy(state = KargaAttachState.Failed(refused)), fileBytes = null)
                    AttachOutcome.Refused -> item.copy(attachment = item.attachment.copy(state = KargaAttachState.Failed(refused)), held = null, fileBytes = null)
                }
            }
        }
    }

    /**
     * BL-63: [this], staged in the chat before, as it goes with the draft to another chat: nothing staged is gone
     * without a word. A picture with its bytes goes up again inside its message there: Ready, its place on the server
     * dropped, since the server keeps a picture for the message that names it and another chat may be another bot's, whose
     * folder is another one. A file's reference was made in the chat before's folder: a file with its bytes goes up again
     * in the other chat once it is open and online ([startAgain]), Uploading meanwhile, as when it was added; so does a
     * picture still going up, under an id of its own, so that the answer of the upload it had lands on nothing. Without
     * bytes a picture or a file is Failed, to attach again or remove; on the wire of ids the server keeps a picture for
     * the message that names it, so its place stays. A tile that failed stays as it is.
     */
    private fun StagedAttachment.forAnotherChat(): StagedAttachment {
        val state = attachment.state
        if (state is KargaAttachState.Failed) return this
        val again = KargaAttachState.Failed(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN_OR_REMOVE)
        return when (attachment.kind) {
            KargaAttachKind.Image -> when {
                held == null -> copy(path = path.takeIf { port.repeatsUnderId() != false }, attachment = attachment.copy(state = again))
                state == KargaAttachState.Ready -> copy(path = null, mime = null)
                else -> copy(id = ++attachmentSeq, path = null, mime = null, attachment = attachment.copy(state = KargaAttachState.Uploading(null)))
            }
            KargaAttachKind.File -> fileBytes?.let { copy(id = ++attachmentSeq, ref = null, attachment = attachment.copy(state = KargaAttachState.Uploading(null))) }
                ?: copy(ref = null, attachment = attachment.copy(state = again))
        }
    }

    /**
     * BL-63: the tiles [forAnotherChat] left going up go up again in the chat they travelled to, once that chat is open
     * and online, from their bytes as when they were added ([upload]); a chat left for a new one is forgotten first
     * ([after]). One removed meanwhile goes up for nobody.
     */
    private fun startAgain(staged: List<StagedAttachment>, after: Job? = null) {
        staged.filter { it.attachment.state is KargaAttachState.Uploading }.forEach { tile ->
            val kept = tile.held ?: tile.fileBytes ?: return@forEach
            scope.launch {
                after?.join()
                port.connection().first { it == ConnectionNote.Online }
                // a file goes up while nothing runs or waits there: behind a reply its reference could not be made yet
                mutableState.first { !it.loadingChat && (tile.attachment.kind == KargaAttachKind.Image || (!it.busy && it.waiting.isEmpty())) }
                if (mutableState.value.staged.none { it.id == tile.id }) return@launch
                upload(tile.id, tile.attachment.name, tile.attachment.kind, kept, com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_AGAIN_OR_REMOVE)
            }
        }
    }

    /** Shows a staged tile that was refused before upload, such as a file over the size limit (F19.06). */
    fun refuseAttachment(name: String, size: String, kind: KargaAttachKind, reason: String) {
        val id = ++attachmentSeq
        val tile = KargaAttachment(name, size, kind, KargaAttachState.Failed(reason))
        mutableState.write { it.copy(staged = it.staged + StagedAttachment(id, tile, ref = null)) }
    }

    /** The context counters for this chat (F21), read only. */
    suspend fun contextUsage(): ContextUsage? = port.contextUsage()

    /** The model Hermes is set to use (top bar title), read only. */
    suspend fun defaultModel(): String? = port.defaultModel()

    /** The models for the model sheet (F18.02), read only. */
    suspend fun modelChoices(): ModelChoices? = port.modelChoices()

    /** Switches this chat's model (F18.03). */
    open suspend fun switchModel(model: String, providerSlug: String, effort: String? = null, confirm: Boolean = false): ModelSwitch? =
        port.switchModel(model, providerSlug, effort, confirm)

    /** The reasoning effort Hermes is set to use for new chats (F18.05), read only. */
    suspend fun defaultReasoningEffort(): String? = port.defaultReasoningEffort()

    /** Makes the model and the effort the default for new chats (F18.05–F18.07). */
    open suspend fun setDefaultModel(model: String, providerSlug: String, effort: String? = null, confirm: Boolean = false): ModelSwitch? =
        port.setDefaultModel(model, providerSlug, effort, confirm)

    /** The reasoning effort this chat uses (F18.02), read only. */
    suspend fun reasoningEffort(): String? = port.reasoningEffort()

    /** Sets this chat's reasoning effort (F18.02). */
    open suspend fun setReasoningEffort(effort: String): SettingResult = port.setReasoningEffort(effort)

    suspend fun showReasoning(): Boolean? = port.showReasoning()

    suspend fun mediaSessionId(): String? = port.mediaSessionId()

    open suspend fun setShowReasoning(show: Boolean): SettingResult = port.setShowReasoning(show)

    /** Compresses the older turns of the chat on screen (F21.03, BL-65): how it ended. */
    open suspend fun compressContext(): ContextCompression = port.compressContext()

    /** Slash commands for the draft (F20). */
    suspend fun commandsFor(text: String): List<KargaCommand> = port.commandsFor(text)

    /** Hermes' catalog of commands for this chat (F20). Null when it cannot be read. */
    suspend fun commandCatalog(): KargaSlashCatalog? = port.commandCatalog()

    /** Runs a slash command on the chat (F20). Null when Hermes could not be asked. */
    open suspend fun runCommand(typed: String): SlashCommands.Outcome? = port.runCommand(typed)

    /** The chat's goal as Hermes prints it (F20.04). Null when it cannot be read. */
    suspend fun goalStatus(): String? = port.goalStatus()

    /** The goal lines Hermes streams while it replies (F20.04). */
    val goalLines: Flow<String> get() = port.goalLines

    /** The server's scheduled jobs for the automations list (F22). */
    suspend fun automations(): List<AutomationJob>? = port.automations()

    /** Pauses or resumes one scheduled job by its name (F22). */
    open suspend fun setAutomationPaused(jobId: String, paused: Boolean): Boolean = port.setAutomationPaused(jobId, paused)

    /** Removes one scheduled job by its id. */
    open suspend fun deleteAutomation(jobId: String): Boolean? = port.deleteAutomation(jobId)

    /** The places a job may report to. */
    open suspend fun deliveryTargets(): List<DeliveryTarget>? = port.deliveryTargets()

    /** Changes where one job reports to. */
    open suspend fun setAutomationDelivery(jobId: String, deliver: String): DeliveryChange = port.setAutomationDelivery(jobId, deliver)

    /** Restarts Hermes' gateway (K86). */
    open suspend fun restartHermes(): HermesRestart = port.restartHermes()

    suspend fun hermesRestartStatus(): HermesRestartStatus? = port.hermesRestartStatus()

    /** K35: Hermes's own verdict on a schedule string, for the review screen. */
    open suspend fun parseSchedule(text: String): ScheduleVerdict = port.parseSchedule(text)

    /** K35: creates a job. Null means the reply was lost; never replay blindly. */
    open suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = port.createAutomation(name, schedule, prompt)

    /** The skills the server lists, by category (F23). */
    suspend fun skills(): List<SkillGroup>? = port.skills()

    /** The toolsets the server lists (F23, Tools tab). */
    suspend fun toolsets(profile: String? = null): List<ToolsetSummary>? = port.toolsets(profile)

    open suspend fun setToolsetEnabled(name: String, enabled: Boolean): Boolean? = port.setToolsetEnabled(name, enabled)

    /** Turns a skill on or off for new chats. */
    open suspend fun setSkillEnabled(name: String, enabled: Boolean): Boolean? = port.setSkillEnabled(name, enabled)

    /** Turns an MCP server on or off for new chats. */
    open suspend fun setMcpServerEnabled(name: String, enabled: Boolean): Boolean? = port.setMcpServerEnabled(name, enabled)

    /** Hermes memory status (F23, Memory tab). */
    suspend fun memory(): MemoryStatus? = port.memory()

    /** The MCP servers and their runtime state (F23, MCP tab). */
    suspend fun mcpServers(): List<McpServerRow>? = port.mcpServers()

    /** The connection to the server as the chat shows it (todo #134). */
    fun connection(): Flow<ConnectionNote> = port.connection()

    /**
     * karga-dev #21: the chip's cross removes the picture from the composer, and on the older wire from the server as well,
     * with a line above the composer saying so: there the server would hand a staged picture to the next prompt. One that
     * stayed on the phone was never there, and says nothing. When the server could not be told, the line says it still
     * holds the picture, since it would go with the next message. BL-12: on the wire of ids the server keeps a picture for
     * the message that names it alone, so the cross forgets it here and nothing is said.
     */
    fun removeAttachment(id: Int) {
        val current = mutableState.value
        val item = current.staged.firstOrNull { it.id == id } ?: return
        mutableState.write { current.copy(staged = current.staged.filter { it.id != id }) }
        val path = item.path ?: return
        if (port.repeatsUnderId() != false) return
        scope.launch {
            val off = try {
                port.detach(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                false
            }
            mutableState.write {
                it.copy(
                    composerNote = if (off) com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_REMOVED else com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_STILL_ON_SERVER,
                )
            }
            noteShown()
        }
    }

    /**
     * F06.01 New chat. BL-11: over a new chat that does not exist on the server ([TypedChatPort.storedChat] is null:
     * nothing reached the port from it) and has messages not sent yet (waiting for the connection, or waiting behind
     * one that does), New chat is that same chat and nothing changes: nothing could open the one on screen again, so
     * its messages would be lost. Over a stored chat, or one this phone's message started (it has a stored id), a new
     * chat opens, and its messages stay in the outbox for it.
     */
    open fun newChat() {
        val current = mutableState.value
        if ((current.unsent || current.waiting.isNotEmpty()) && port.storedChat() == null) return
        leaveScreenForNewChat()
    }

    /**
     * The chat on screen is left for a new one: by New chat, and by a delete of the chat on screen (BL-24). Nothing runs,
     * loads or waits for it here from now on, and its record is forgotten; a new chat is on screen at once.
     */
    private fun leaveScreenForNewChat() {
        generation++
        opens++
        shown.write { it + 1 }
        active?.cancel()
        opening?.cancel()
        leaveForNewChat()
        mutableState.write { TypedChatState() }
        tell(ChatOpening.Left)
    }
}
