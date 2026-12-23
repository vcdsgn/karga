package com.karga.android.net

import android.util.AtomicFile
import android.util.Log
import com.karga.android.ui.chat.HeldAttachment
import com.karga.android.ui.chat.MAX_PICTURES
import com.karga.android.ui.karga.chat.ATTACH_LIMIT_BYTES
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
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
 *
 * BL-12: [file] names the file in the outbox's picture folder that holds the picture's bytes, by the message's id and the
 * picture's place in it, never by the picture's name; [length] is how many bytes it holds. Null when none is kept (a
 * file, a picture whose bytes were not kept). The bytes are never in the entry itself.
 */
@Serializable
internal data class OutboundItem(val name: String, val size: String, val kind: String, val ref: String? = null, val path: String? = null, val mime: String? = null, val file: String? = null, val length: Long = 0)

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
     *
     * BL-12: [held] are the bytes staged with the entry, by item (null where the item has none). A picture's are kept in
     * a file of the outbox's own before the entry that names it is written, and a file lives exactly as long as its entry.
     */
    suspend fun put(entry: OutboundMessage, held: List<HeldAttachment?> = emptyList())

    /** BL-12: the bytes of the file [item] names, read when they are needed, never at the first load; null when it names none, or the file is missing or short. */
    suspend fun bytes(item: OutboundItem): ByteArray? = null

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

/** BL-12: the files of the outbox's picture folder, and the names their entries give them. */
internal object OutboxPictures {
    /** The files [entries] name, one per picture kept. */
    fun named(entries: List<OutboundMessage>): Set<String> = entries.flatMap { it.items.mapNotNull { item -> item.file } }.toSet()

    /** The files [before] named that [after] does not: they go with the entries that left, or the pictures that lost their bytes. */
    fun gone(before: List<OutboundMessage>, after: List<OutboundMessage>): Set<String> = named(before) - named(after)

    /**
     * The name of the file that keeps a message's [index]th picture: the message's id and the picture's place in it, never
     * the picture's name. Null for an id that cannot be a file's name (it is this app's minters' own: a UUID).
     */
    fun name(id: String, index: Int): String? = id.takeIf { it.isNotEmpty() && it.none { c -> c == '/' || c == '\\' || c == '.' } }?.let { "$it-$index" }
}

/** A [MessageOutbox] in memory, for tests and for a runtime without a place on disk. BL-12: the pictures' bytes are kept in memory, under the same rule: a file lives exactly as long as its entry (the folder's bound is a disk's, and is not applied). */
internal class InMemoryMessageOutbox : MessageOutbox {
    private val mutex = Mutex()
    private var entries: MutableList<OutboundMessage> = mutableListOf()

    /** BL-12: each kept picture's bytes, by the file its item names. */
    private val files = HashMap<String, ByteArray>()

    override suspend fun all(): List<OutboundMessage> = mutex.withLock { OutboundOrder.shown(entries) }

    override suspend fun of(chat: String): List<OutboundMessage> = all().filter { it.chat == chat }

    override suspend fun put(entry: OutboundMessage, held: List<HeldAttachment?>) {
        // read before the lock: the bytes may be this outbox's own, read under it
        val pictures = held.map { it?.let { keep -> keep.bytes()?.let { bytes -> keep.mime to bytes } } }
        mutex.withLock {
            val fresh = entry.withFiles(pictures)
            fresh.items.forEachIndexed { index, item ->
                val picture = pictures.getOrNull(index) ?: return@forEachIndexed
                item.file?.let { files[it] = picture.second }
            }
            val kept = fresh.copy(created = entries.firstOrNull { it.id == fresh.id }?.created ?: fresh.created)
            entries.removeAll { it.id == kept.id }
            entries = OutboundOrder.overflow(entries + kept).toMutableList()
            files.keys.retainAll(OutboxPictures.named(entries))
        }
    }

    override suspend fun bytes(item: OutboundItem): ByteArray? = mutex.withLock { item.file?.let { files[it] }?.takeIf { it.size.toLong() == item.length } }

    /**
     * BL-12: the entry with each picture's bytes kept, which its items then name. [pictures] are the bytes staged with
     * the entry, by item, each with the type it goes up under; an item with none names no file.
     */
    private fun OutboundMessage.withFiles(pictures: List<Pair<String, ByteArray>?>): OutboundMessage {
        if (items.isEmpty()) return this
        val kept = items.mapIndexed { index, item ->
            val picture = pictures.getOrNull(index)
            val name = picture?.let { OutboxPictures.name(id, index) }
            if (picture == null || name == null) item.copy(file = null, length = 0) else item.copy(file = name, length = picture.second.size.toLong(), mime = item.mime ?: picture.first)
        }
        return copy(items = kept)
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
 *
 * BL-12: a picture's bytes are kept in [PICTURES], a folder of the outbox's own beside the file: one file per picture,
 * written on io before the entry that names it, atomically and within [maxKeptBytes], and gone the moment its entry
 * goes. The first load sweeps files no entry names, and marks a file that is missing or short as none. A picture over
 * the bound is not kept, and the tile says to attach it again after a restart, as before. The bytes are read only when
 * they are asked for ([bytes]), never at the first load.
 */
internal class FileMessageOutbox(
    private val file: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
    private val legacy: OutboxLegacy? = null,
    /** BL-12: the most the picture folder keeps, in bytes; [MAX_KEPT_BYTES] unless a test says otherwise. */
    private val maxKeptBytes: Long = MAX_KEPT_BYTES,
) : MessageOutbox {
    @Serializable
    private data class Kept(val version: Int = 1, val entries: List<OutboundMessage> = emptyList())

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private var entries: MutableList<OutboundMessage>? = null
    private val atomic get() = AtomicFile(file)

    /** BL-12: the folder beside the file, in the same `noBackupFilesDir`. */
    private val folder get() = File(file.parentFile, PICTURES)

    override suspend fun all(): List<OutboundMessage> = mutex.withLock { OutboundOrder.shown(loaded()) }

    override suspend fun of(chat: String): List<OutboundMessage> = all().filter { it.chat == chat }

    override suspend fun put(entry: OutboundMessage, held: List<HeldAttachment?>) {
        // BL-12: read on io before the lock, so a picture of this outbox's own is never read while it is held
        val pictures = if (held.isEmpty()) emptyList() else withContext(io) { held.map { it?.let { keep -> keep.bytes()?.let { bytes -> keep.mime to bytes } } } }
        mutex.withLock {
            val before = loaded()
            // BL-12: the files, then the entry that names them, then the files of what left: one write on io, begun it
            // ends whatever became of the caller (Stop, a chat left, the admission), so no file stays that no entry names
            withContext(NonCancellable + io) {
                val kept = entry.keptSince(before).withFiles(pictures)
                val after = OutboundOrder.overflow(before.filterNot { e -> e.id == kept.id } + kept).toMutableList()
                entries = after
                writeNow(after, OutboxPictures.gone(before, after))
            }
        }
    }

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
     * phone's from here, and the other place is cleared once the file holds it. BL-12: the picture folder is swept in
     * the same step, on io, and nothing of its files is read.
     */
    private suspend fun loaded(): MutableList<OutboundMessage> {
        entries?.let { return it }
        val read = withContext(io) { sweep(read()) }.toMutableList()
        legacy?.takeIf { it.pending() }?.let { moved ->
            val all = read + moved.read().filter { old -> read.none { it.id == old.id } }
            val kept = OutboundOrder.overflow(all).toMutableList()
            entries = kept
            if (write(kept, OutboxPictures.gone(all, kept))) moved.done()
            return kept
        }
        entries = read
        return read
    }

    private suspend fun change(edit: (List<OutboundMessage>) -> List<OutboundMessage>): Unit = mutex.withLock {
        val before = loaded()
        val kept = edit(before).toMutableList()
        entries = kept
        write(kept, OutboxPictures.gone(before, kept))
    }

    /** The entry as [put] replaces one of its id with it: that one's [OutboundMessage.created] stays. */
    private fun OutboundMessage.keptSince(kept: List<OutboundMessage>): OutboundMessage =
        kept.firstOrNull { it.id == id }?.let { copy(created = it.created) } ?: this

    /**
     * BL-12: the files of the folder no entry names go (a write cut between a file and its entry, an entry whose leaving
     * was never written, a leftover of an atomic write), and an entry that names a file that is not there, whole, names
     * none: the picture is then as one whose bytes were never kept. Nothing of a file is read.
     */
    private fun sweep(entries: List<OutboundMessage>): List<OutboundMessage> {
        val named = OutboxPictures.named(entries)
        folder.listFiles()?.filter { it.isFile }?.forEach { if (it.name !in named) forget(it.name) }
        if (named.isEmpty()) return entries
        return entries.map { entry ->
            if (entry.items.any { it.file != null }) entry.copy(items = entry.items.map { if (whole(it)) it else it.copy(file = null, length = 0) }) else entry
        }
    }

    /** BL-12: whether the file [item] names is there with as many bytes as it says. */
    private fun whole(item: OutboundItem): Boolean = item.file?.let { File(folder, it).let { target -> target.isFile && target.length() == item.length } } == true

    /**
     * BL-12: the entry with each picture's bytes kept in a file its item names. [pictures] are the bytes staged with the
     * entry, by item, each with the type it goes up under. A file the same picture filled already is left as it is (a
     * message put again as it goes); one that would take the folder over [maxKeptBytes], or that the disk did not take,
     * is not kept, and its item says so. On io, under the lock.
     */
    private fun OutboundMessage.withFiles(pictures: List<Pair<String, ByteArray>?>): OutboundMessage {
        if (items.isEmpty()) return this
        var used = folder.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        val kept = items.mapIndexed { index, item ->
            val picture = pictures.getOrNull(index)
            val name = picture?.let { OutboxPictures.name(id, index) }
            if (picture == null || name == null) return@mapIndexed item.copy(file = null, length = 0)
            val bytes = picture.second
            val target = File(folder, name)
            if (target.isFile && target.length() == bytes.size.toLong()) return@mapIndexed item.copy(file = name, length = bytes.size.toLong(), mime = item.mime ?: picture.first)
            used -= target.length()
            if (used + bytes.size > maxKeptBytes) {
                Log.i(TAG, "a picture's bytes are not kept: the folder is at its bound")
                return@mapIndexed item.copy(file = null, length = 0)
            }
            if (!keep(target, bytes)) return@mapIndexed item.copy(file = null, length = 0)
            used += bytes.size
            item.copy(file = name, length = bytes.size.toLong(), mime = item.mime ?: picture.first)
        }
        return copy(items = kept)
    }

    /** BL-12: [bytes] into the file [target], atomically; false when the disk did not take them, logged by the failure's class only. */
    private fun keep(target: File, bytes: ByteArray): Boolean = try {
        target.parentFile?.mkdirs()
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            atomic.failWrite(stream)
            throw failure
        }
        true
    } catch (failure: Exception) {
        Log.w(TAG, "a picture's bytes could not be kept: ${failure.javaClass.simpleName}")
        false
    }

    /** BL-12: the files [names], and whatever their atomic write left beside them, gone; a failure is logged by its class. */
    private fun forget(names: Collection<String>) {
        names.forEach { name ->
            try {
                AtomicFile(File(folder, name)).delete()
            } catch (failure: Exception) {
                Log.w(TAG, "a kept picture could not be removed: ${failure.javaClass.simpleName}")
            }
        }
    }

    /** BL-12: one file gone, as [forget] takes a collection of names. */
    private fun forget(name: String) = forget(setOf(name))

    /** BL-12: the bytes of the file [item] names, read on io when they are asked for; null when it names none, or the file is missing or short. */
    override suspend fun bytes(item: OutboundItem): ByteArray? = withContext(io) {
        if (!whole(item)) return@withContext null
        try {
            File(folder, item.file!!).readBytes()
        } catch (failure: IOException) {
            Log.w(TAG, "a kept picture could not be read: ${failure.javaClass.simpleName}")
            null
        }
    }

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
     * is logged by the failure's class only and leaves what the app keeps in memory standing. BL-12: the files of the
     * entries that left, [leaving], go in the same step, write or no write: the outbox's memory is this run's truth.
     */
    private suspend fun write(kept: List<OutboundMessage>, leaving: Set<String> = emptySet()): Boolean = withContext(NonCancellable + io) { writeNow(kept, leaving) }

    private fun writeNow(kept: List<OutboundMessage>, leaving: Set<String>): Boolean {
        val written = try {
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
        forget(leaving)
        return written
    }

    companion object {
        /** The file's name in `noBackupFilesDir`: the outbox is this phone's, and is not restored onto another. */
        const val FILE = "message_outbox.json"

        /** BL-12: the folder beside it where a picture's bytes are kept, one file per picture, for as long as its entry. */
        const val PICTURES = "message_outbox_pictures"

        /**
         * BL-12: the most the folder keeps, in bytes: ten pictures ([MAX_PICTURES], the most Hermes takes with one message) of
         * the largest size the app stages ([ATTACH_LIMIT_BYTES]), so the message that may carry the most goes whole. Over it
         * a picture is not kept, and its tile stands after a restart; what is kept already stays, being closer to going.
         */
        const val MAX_KEPT_BYTES = MAX_PICTURES * ATTACH_LIMIT_BYTES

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
