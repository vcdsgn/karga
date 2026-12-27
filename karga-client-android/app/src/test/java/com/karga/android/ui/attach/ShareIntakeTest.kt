package com.karga.android.ui.attach

import com.karga.android.ui.karga.chat.KargaAttachKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * BL-20: the Share sheet's handoff point keeps what was shared in order, across offers, until the chat can take it;
 * what it cannot take yet keeps its place.
 */
class ShareIntakeTest {
    @After
    fun clear() = ShareIntake.clear()

    private val link = Shared.Text("https://example.com/a")
    private val picture = Shared.Attachment("p.jpg", "1 B", KargaAttachKind.Image, "image/jpeg", byteArrayOf(1))
    private val file = Shared.Attachment("f.pdf", "1 B", KargaAttachKind.File, "application/pdf", byteArrayOf(1))

    @Test
    fun `an offer waits, in the order shared, and a second offer is kept beside the first`() {
        ShareIntake.offer(listOf(link))
        ShareIntake.offer(listOf(picture))
        assertEquals(listOf(link, picture), ShareIntake.pending.value)
        ShareIntake.offer(emptyList())
        assertEquals("an empty offer changes nothing", listOf(link, picture), ShareIntake.pending.value)
    }

    @Test
    fun `take removes and returns what can be taken now, and the rest keeps its place`() {
        val second = Shared.Text("second")
        ShareIntake.offer(listOf(link, picture, file, second))
        val taken = ShareIntake.take { it !is Shared.Attachment || it.kind == KargaAttachKind.Image }
        assertEquals(listOf(link, picture, second), taken)
        assertEquals(listOf(file), ShareIntake.pending.value)
        assertEquals("a file still waits", emptyList<Shared>(), ShareIntake.take { false })
        assertEquals(listOf(file), ShareIntake.take { true })
        assertEquals(emptyList<Shared>(), ShareIntake.pending.value)
    }

    @Test
    fun `an offer that lands while a take is under way is kept whole`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val start = CountDownLatch(1)
            val offers = (1..200).map { n ->
                pool.submit {
                    start.await()
                    ShareIntake.offer(listOf(Shared.Text("offer $n")))
                }
            }
            val takes: List<Future<Int>> = (1..200).map {
                pool.submit(Callable { start.await(); ShareIntake.take { true }.size })
            }
            start.countDown()
            val taken = takes.sumOf { it.get(10, TimeUnit.SECONDS) }
            offers.forEach { it.get(10, TimeUnit.SECONDS) }
            // an offer slower than the last take waits, as it should: the next take has it
            val late = ShareIntake.take { true }.size
            assertEquals("every offer is taken exactly once", 200, taken + late)
            assertEquals(emptyList<Shared>(), ShareIntake.pending.value)
        } finally {
            pool.shutdownNow()
        }
    }
}
