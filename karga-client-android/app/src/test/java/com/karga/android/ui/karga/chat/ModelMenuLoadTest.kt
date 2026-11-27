package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ModelChoices
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The menu's "Loading models" line must end: a list that never arrives becomes "Could not load", not an endless wait.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelMenuLoadTest {

    @Test
    fun `a list that never arrives ends in a failed load after the timeout`() = runTest {
        val load = loadModelMenu(timeoutMs = 20_000L) { awaitCancellation() }
        assertEquals(ModelMenuLoad.Failed, load)
        assertTrue("the wait ended at the timeout, not before", testScheduler.currentTime >= 20_000L)
    }

    @Test
    fun `a list that arrives is loaded`() = runTest {
        val choices = ModelChoices(current = "glm-5.3", provider = "zai", rows = emptyList())
        assertEquals(ModelMenuLoad.Loaded(choices), loadModelMenu(timeoutMs = 20_000L) { choices })
    }

    @Test
    fun `a request that fails is a failed load, not an empty list`() = runTest {
        assertEquals(ModelMenuLoad.Failed, loadModelMenu(timeoutMs = 20_000L) { null })
    }
}
