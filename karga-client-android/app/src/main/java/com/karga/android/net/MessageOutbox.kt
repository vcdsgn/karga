package com.karga.android.net

import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * BL-11: a message of the phone's that is not yet known to be Hermes's, as the outbox keeps it on disk. [id] is the
 * message's identity from the tap (the `submission_id` it goes out under); [chat] is the stored chat it belongs to, or
 * [newChat] for one that did not exist yet; [wire] is the text that goes to Hermes and [shown] what the person typed;
 * [state] says whether the frame went out already ([State.Sent]: Hermes may have it) or never left the phone
 * ([State.Waiting]). [items] are the attachments that were staged with it, by name: their bytes are not kept here.
 */
@Serializable
internal data class OutboundMessage(
    val id: String,
    val chat: String,
    val server: String = "",
    val bot: String = "",
    val wire: String = "",
    val shown: String,
    val state: State,
    val created: Long,
    val items: List<OutboundItem> = emptyList(),
) {
    enum class State { Waiting, Sent }

    companion object {
        /**
         * The key of a chat that does not exist yet: what is typed into it belongs to the chat it becomes. The default
         * bot's is `new:`, another bot's `new:<name>`: the default bot has no name of its own before the roster is known,
         * and its key must not change when it is.
         */
        fun newChat(bot: String?): String = if (bot.isNullOrEmpty()) "new:" else "new:$bot"
    }
}

/**
 * What was staged with a message, as the outbox keeps it (BL-11): no bytes, and for a file the reference Hermes gave it.
 * BL-12: for a picture that is on the server, where it keeps it and its type, so that a message that left the phone goes
 * again under its id with the same list.
 */
@Serializable
internal data class OutboundItem(val name: String, val size: String, val kind: String, val ref: String? = null, val path: String? = null, val mime: String? = null)

/**
 * BL-11: the messages of the phone's that Hermes is not known to have. One message is one entry, under the id it is
 * sent under, wherever it is: an entry is written before its frame goes out, and leaves when Hermes is heard to have
 * the message, when the turn ends without it, or when the person takes the message back; a chat's go with the chat, a
 * server's with its pairing. The chat reads its entries when it opens again, after the app stopped or after a restart,
 * so a message that waits or whose answer was lost is sent once more under the same id, and never runs twice.
 *
 * Bounded ([MAX_ENTRIES]): the oldest Sent entry goes first, then the oldest Waiting one.
 */
internal interface MessageOutbox {
    /** Every entry, oldest first, a Sent one before a Waiting one. */
    suspend fun all(): List<OutboundMessage>

    /** The entries of [chat] (its stored id, or [OutboundMessage.newChat]'s key), oldest first, a Sent one before a Waiting one. */
    suspend fun of(chat: String): List<OutboundMessage>

    /**
     * Adds the entry, or replaces the one of its id: one that is there keeps the moment it was kept, so that a message
     * which starts to go does not move behind the ones kept after it.
     */
    suspend fun put(entry: OutboundMessage)

    /** BL-11: the frame of [id] is about to go out with [wire]: its entry says Sent. False when there is no such entry. */
    suspend fun sent(id: String, wire: String): Boolean

    /** The entry of [id] leaves: Hermes has the message, or nothing goes out for it again. */
    suspend fun remove(id: String)

    /** The chat [from] did not exist yet and is [to] now: its entries are [to]'s. */
    suspend fun rekey(from: String, to: String)

    suspend fun removeChat(chat: String)

    suspend fun removeServer(server: String)

    companion object {
        /** The most an outbox keeps: a phone that wrote more than this while never reaching Hermes has other problems. */
        const val MAX_ENTRIES = 200
    }
}

/** The entry list with the outbox's two orderings, as every [MessageOutbox] shows and trims it. */
internal object OutboundOrder {
    /** Oldest first, a Sent entry before a Waiting one of the same moment. */
    fun shown(entries: List<OutboundMessage>): List<OutboundMessage> =
        entries.sortedWith(compareBy({ it.state != OutboundMessage.State.Sent }, { it.created }))

    /** What goes when the outbox is full: the oldest Sent entry, else the oldest Waiting one. */
    fun overflow(entries: List<OutboundMessage>): List<OutboundMessage> {
        var kept = entries
        while (kept.size > MessageOutbox.MAX_ENTRIES) {
            val gone = kept.filter { it.state == OutboundMessage.State.Sent }.minByOrNull { it.created }
                ?: kept.minByOrNull { it.created } ?: break
            kept = kept.filterNot { it.id == gone.id }
        }
        return kept
    }
}

/** A [MessageOutbox] in memory, for tests and for a runtime without a place on disk. */
internal class InMemoryMessageOutbox : MessageOutbox {
    private val mutex = Mutex()
    private var entries: MutableList<OutboundMessage> = mutableListOf()

    override suspend fun all(): List<OutboundMessage> = mutex.withLock { OutboundOrder.shown(entries) }

    override suspend fun of(chat: String): List<OutboundMessage> = all().filter { it.chat == chat }

    override suspend fun put(entry: OutboundMessage) = mutex.withLock {
        val kept = entry.copy(created = entries.firstOrNull { it.id == entry.id }?.created ?: entry.created)
        entries.removeAll { it.id == entry.id }
        entries = OutboundOrder.overflow(entries + kept).toMutableList()
        Unit
    }

    override suspend fun sent(id: String, wire: String): Boolean = mutex.withLock {
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) return@withLock false
        entries[index] = entries[index].copy(state = OutboundMessage.State.Sent, wire = wire)
        true
    }

    override suspend fun remove(id: String) = mutex.withLock { entries.removeAll { it.id == id }; Unit }

    override suspend fun rekey(from: String, to: String) = mutex.withLock {
        entries = entries.map { if (it.chat == from) it.copy(chat = to) else it }.toMutableList()
        Unit
    }

    override suspend fun removeChat(chat: String) = mutex.withLock { entries.removeAll { it.chat == chat }; Unit }

    override suspend fun removeServer(server: String) = mutex.withLock { entries.removeAll { it.server == server }; Unit }
}

/**
 * A [MessageOutbox] in one JSON file, written whole on every change through [AtomicFile], every read and write on
 * [io]. Read once, when it is first used, with what [legacy] kept elsewhere ([OutboxLegacy]). A file that cannot be
 * read is set aside as `<name>.damaged` and the outbox starts empty: a damaged outbox is not a crash, and the old file
 * stays for the person to look at. A write that fails is not a throw either: it is logged by the failure's class, and
 * the outbox goes on in memory for this run, since a disk that cannot be written to must not end a send or undo an
 * admission. A write, once begun, ends: the caller's cancellation does not cut it.
 */
internal class FileMessageOutbox(
    private val file: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
    private val legacy: OutboxLegacy? = null,
) : MessageOutbox {
    @Serializable
    private data class Kept(val version: Int = 1, val entries: List<OutboundMessage> = emptyList())

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private var entries: MutableList<OutboundMessage>? = null
    private val atomic get() = AtomicFile(file)

    override suspend fun all(): List<OutboundMessage> = mutex.withLock { OutboundOrder.shown(loaded()) }

    override suspend fun of(chat: String): List<OutboundMessage> = all().filter { it.chat == chat }

    override suspend fun put(entry: OutboundMessage) = change { OutboundOrder.overflow(it.filterNot { e -> e.id == entry.id } + entry.keptSince(it)) }

    override suspend fun sent(id: String, wire: String): Boolean {
        var found = false
        change { kept ->
            kept.map { e ->
                if (e.id != id) e else { found = true; e.copy(state = OutboundMessage.State.Sent, wire = wire) }
            }
        }
        return found
    }

    override suspend fun remove(id: String) = change { it.filterNot { e -> e.id == id } }

    override suspend fun rekey(from: String, to: String) = change { it.map { e -> if (e.chat == from) e.copy(chat = to) else e } }

    override suspend fun removeChat(chat: String) = change { it.filterNot { e -> e.chat == chat } }

    override suspend fun removeServer(server: String) = change { it.filterNot { e -> e.server == server } }

    /**
     * Loads the entries once: from the file, or from nothing when the file is damaged. What an older version kept
     * elsewhere is part of this load, so that the chat a launch restores finds it at its first read; it is this
     * phone's from here, and the other place is cleared once the file holds it.
     */
    private suspend fun loaded(): MutableList<OutboundMessage> {
        entries?.let { return it }
        val read = withContext(io) { read() }.toMutableList()
        legacy?.takeIf { it.pending() }?.let { moved ->
            val kept = OutboundOrder.overflow(read + moved.read().filter { old -> read.none { it.id == old.id } }).toMutableList()
            entries = kept
            if (write(kept)) moved.done()
            return kept
        }
        entries = read
        return read
    }

    private suspend fun change(edit: (List<OutboundMessage>) -> List<OutboundMessage>): Unit = mutex.withLock {
        val kept = edit(loaded()).toMutableList()
        entries = kept
        write(kept)
    }

    /** The entry as [put] replaces one of its id with it: that one's [OutboundMessage.created] stays. */
    private fun OutboundMessage.keptSince(kept: List<OutboundMessage>): OutboundMessage =
        kept.firstOrNull { it.id == id }?.let { copy(created = it.created) } ?: this

    private fun read(): List<OutboundMessage> {
        if (!file.exists()) return emptyList()
        try {
            val text = atomic.openRead().bufferedReader().use { it.readText() }
            return json.decodeFromString(Kept.serializer(), text).entries
        } catch (damaged: Exception) {
            // set aside, not a crash
            runCatching {
                file.renameTo(File(file.parentFile, file.name + ".damaged"))
                atomic.delete()
            }
            Log.w(TAG, "the message outbox could not be read; set aside as ${file.name}.damaged: ${damaged.javaClass.simpleName}")
            return emptyList()
        }
    }

    /**
     * Writes the whole file on [io]; begun, it ends whatever became of the caller. False when the write failed, which
     * is logged by the failure's class only and leaves what the app keeps in memory standing.
     */
    private suspend fun write(kept: List<OutboundMessage>): Boolean = withContext(NonCancellable + io) {
        try {
            file.parentFile?.mkdirs()
            val stream = atomic.startWrite()
            try {
                stream.write(json.encodeToString(Kept.serializer(), Kept(entries = kept)).toByteArray())
                atomic.finishWrite(stream)
            } catch (failure: Exception) {
                atomic.failWrite(stream)
                throw failure
            }
            true
        } catch (failure: Exception) {
            Log.w(TAG, "the message outbox could not be written; it goes on in memory for this run: ${failure.javaClass.simpleName}")
            false
        }
    }

    companion object {
        /** The file's name in `noBackupFilesDir`: the outbox is this phone's, and is not restored onto another. */
        const val FILE = "message_outbox.json"

        private const val TAG = "KargaOutbox"

        /** A fresh id for a message that has none (the move from the preferences). */
        fun freshId(): String = UUID.randomUUID().toString()

        /** A [MessageOutbox] in the app's `noBackupFilesDir`. */
        fun from(dir: File, io: CoroutineDispatcher = Dispatchers.IO, legacy: OutboxLegacy? = null): FileMessageOutbox = FileMessageOutbox(File(dir, FILE), io, legacy = legacy)
    }
}

/** BL-11: what an older version kept elsewhere, for the outbox's first load: [read] once, and [done] once the file holds it. */
internal interface OutboxLegacy {
    fun pending(): Boolean
    fun read(): List<OutboundMessage>
    fun done()
}
