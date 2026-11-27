package com.karga.android.net

/**
 * Offline outbox for outbound client calls (v1: prompt submits). Frames are
 * parked with their correlation ids; on reconnect they flush FIFO and their
 * awaiting callers resume through the normal response path.
 *
 * Pure data structure — the correlation bookkeeping around it lives in
 * [GatewayClient]; tests drive it directly.
 */
class Outbox(private val capacity: Int) {

    data class Entry(val id: Long, val wire: String)

    private val entries = ArrayDeque<Entry>()

    /** Adds FIFO; returns false (and refuses) when the capacity cap is hit. */
    @Synchronized
    fun add(id: Long, wire: String): Boolean {
        if (entries.size >= capacity) return false
        entries.addLast(Entry(id, wire))
        return true
    }

    /** Size snapshot. */
    @get:Synchronized
    val size: Int get() = entries.size

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    /** Drains every entry in arrival order without removing them (peek). */
    @Synchronized
    fun peekAll(): List<Entry> = entries.toList()

    /** Oldest entry without removing it (flush loop). */
    @Synchronized
    fun peekFirst(): Entry? = entries.firstOrNull()

    /** Removes the oldest entry (flush loop, after a successful send). */
    @Synchronized
    fun removeFirst(): Entry? = entries.removeFirstOrNull()

    /** Removes and returns every entry in arrival order — the flush order. */
    @Synchronized
    fun drainAll(): List<Entry> {
        val drained = entries.toList()
        entries.clear()
        return drained
    }

    /** Drops one parked entry (e.g. its caller timed out or cancelled). */
    @Synchronized
    fun remove(id: Long): Entry? {
        val entry = entries.firstOrNull { it.id == id } ?: return null
        entries.remove(entry)
        return entry
    }
}
