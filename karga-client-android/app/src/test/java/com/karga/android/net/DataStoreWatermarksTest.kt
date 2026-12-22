package com.karga.android.net

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * BL-09: the watermark store on disk keeps, per session, the epoch its `seq` counts in beside the seq, and gives both
 * back after a restart. A seq an older app wrote has no epoch: it reads as one kept without, and is asked for without one.
 */
class DataStoreWatermarksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** One launch of the app over a file: the store as the runtime builds it, over the file's raw preferences. */
    private class Launch(val file: File) {
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val raw = PreferenceDataStoreFactory.create(scope = scope) { file }
        val store = DataStoreWatermarks(raw)

        /** What an older app left in the file: the seq alone, under the key it always wrote (`seq.<session id>`). */
        suspend fun legacySeq(sessionId: String, seq: Long) {
            raw.edit { it[stringPreferencesKey("seq.$sessionId")] = seq.toString() }
        }

        /** The file as the next launch finds it: a copy, since a file has one store open at a time. */
        fun saved(): File = file.copyTo(tmpFile(), overwrite = true)

        private fun tmpFile(): File = File.createTempFile("gateway_cursors", ".preferences_pb", file.parentFile)

        fun end() = scope.cancel()
    }

    private val launches = mutableListOf<Launch>()

    @After
    fun tearDown() {
        launches.forEach { it.end() }
    }

    private fun launch(file: File) = Launch(file).also { launches += it }

    @Test
    fun `a seq kept by an older app has no epoch, and one kept with its epoch gives both back`() = runBlocking {
        val older = launch(tmp.newFile("gateway_cursors.preferences_pb"))
        older.legacySeq("s1", 10)

        // the app as updated reads it: the seq is there, and no epoch with it
        val before = older.store.snapshot()
        assertEquals(mapOf("s1" to 10L), before.seqs)
        assertTrue("kept without an epoch: ${before.sessionEpochs}", before.sessionEpochs.isEmpty())
        older.store.setSeq("s1", 11, "p1")

        val next = launch(older.saved())
        val kept = next.store.snapshot()
        assertEquals(mapOf("s1" to 11L), kept.seqs)
        assertEquals(mapOf("s1" to "p1"), kept.sessionEpochs)
    }

    @Test
    fun `another epoch replaces the seq and the epoch on disk`() = runBlocking {
        val first = launch(tmp.newFile("gateway_cursors.preferences_pb"))
        first.store.setEpoch("e1")
        first.store.setSeq("s1", 10, "p1")
        first.store.setSeq("s1", 7, "p1")
        first.store.setSeq("s1", 3, "p2")

        val next = launch(first.saved())
        assertEquals(mapOf("s1" to 3L), next.store.snapshot().seqs)
        assertEquals(mapOf("s1" to "p2"), next.store.snapshot().sessionEpochs)
        next.store.removeSeq("s1")
        assertTrue(next.store.snapshot().sessionEpochs.isEmpty())
    }
}
