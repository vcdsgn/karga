package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline outbox: FIFO order, capacity, withdrawal, mid-flush peek/remove. */
class OutboxTest {

    @Test
    fun `drain preserves arrival order`() {
        val outbox = Outbox(8)
        outbox.add(1, "one")
        outbox.add(2, "two")
        outbox.add(3, "three")
        assertEquals(listOf("one", "two", "three"), outbox.drainAll().map { it.wire })
        assertTrue(outbox.isEmpty())
    }

    @Test
    fun `capacity is enforced`() {
        val outbox = Outbox(2)
        assertTrue(outbox.add(1, "one"))
        assertTrue(outbox.add(2, "two"))
        assertFalse(outbox.add(3, "three"))
        assertEquals(2, outbox.size)
    }

    @Test
    fun `withdrawal removes a mid-queue entry and keeps the rest in order`() {
        val outbox = Outbox(8)
        outbox.add(1, "one")
        outbox.add(2, "two")
        outbox.add(3, "three")
        assertEquals("two", outbox.remove(2)?.wire)
        assertNull(outbox.remove(99))
        assertEquals(listOf("one", "three"), outbox.drainAll().map { it.wire })
    }

    @Test
    fun `flush pattern peek-send-remove keeps order and stops on send failure`() {
        val outbox = Outbox(8)
        outbox.add(1, "a")
        outbox.add(2, "b")
        outbox.add(3, "c")

        val sentOrder = mutableListOf<String>()
        var budget = 2 // the socket accepts two sends, then dies
        while (true) {
            val next = outbox.peekFirst() ?: break
            if (budget == 0) break
            budget--
            sentOrder.add(next.wire)
            outbox.removeFirst()
        }
        assertEquals(listOf("a", "b"), sentOrder)
        // the unsent entry stays parked for the next reconnect
        assertEquals(listOf("c"), outbox.peekAll().map { it.wire })
    }

    @Test
    fun `cancelled caller is skipped during flush`() {
        val outbox = Outbox(8)
        outbox.add(1, "kept")
        outbox.add(2, "cancelled")
        outbox.add(3, "kept-too")
        outbox.remove(2)
        val flushed = outbox.drainAll()
        assertEquals(listOf(1L, 3L), flushed.map { it.id })
    }
}
