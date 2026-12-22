package com.karga.android.ui.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-06: the controller's state changes on one thread only. The rule is asserted through [TypedChatController]'s
 * `onOwnThread`: a write from a thread that is not the controller's fails with the rule, and writes nothing; by
 * default nothing is checked, so a port or a test that keeps its own thread is never refused.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatThreadTest {
    @Test
    fun `a write from another thread fails the check and changes nothing`() = runTest {
        val controller = TypedChatController(TypedChatPort { emptyFlow() }, this, onOwnThread = { false })
        val refused = runCatching { controller.edit("Check backup") }.exceptionOrNull()
        assertTrue("the rule is a failed check, not an exception of the port's", refused is IllegalStateException)
        assertEquals(OWN_THREAD_RULE, refused?.message)
        assertEquals("", controller.state.value.draft)
    }

    @Test
    fun `the check is off by default`() = runTest {
        val controller = TypedChatController(TypedChatPort { emptyFlow() }, this)
        withContext(Dispatchers.Default) { controller.edit("Check backup") }
        assertEquals("Check backup", controller.state.value.draft)
    }
}
