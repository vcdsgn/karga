package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.ClarifyQuestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** KARGA-F12-CLARIFY-SET: a set follows Hermes's batch contract, one lock at a time. */
class ClarifySequenceTest {
    private fun q(id: String) = ClarifyQuestion(qid = id, question = "Where is $id?", choices = null, multiSelect = false)

    @Test
    fun `the set is asked in Hermes's order, and the last lock completes it`() {
        val set = ClarifySequence("srq_1", listOf(q("a"), q("b"), q("c")))
        assertSame(set.questions[0], set.current)
        assertFalse(set.isLast)
        assertSame(set.questions[1], set.advance())
        assertSame(set.questions[2], set.advance())
        assertTrue(set.isLast)
        assertNull(set.advance())
    }

    @Test
    fun `the request id is the one the locks are sent under`() {
        assertEquals("srq_1", ClarifySequence("srq_1", listOf(q("a"), q("b"))).requestId)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a lone question is not a set`() {
        ClarifySequence("srq_1", listOf(q("a")))
    }
}
