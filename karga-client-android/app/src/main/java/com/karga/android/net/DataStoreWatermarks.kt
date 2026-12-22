package com.karga.android.net

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.watermarkDataStore: DataStore<Preferences> by preferencesDataStore(name = "gateway_cursors")

/**
 * DataStore-backed [WatermarkStore] — survives process death so
 * `session.events.since` resumes from the last persisted seq after an app
 * kill (PROTOCOL.md "Open items" 4). Keys: one process epoch string, and per
 * session one seq string (`seq.<session_id>`) and, where it is known, the epoch
 * that seq counts in (`seq_epoch.<session_id>`, BL-09). A seq without the second
 * key was written by an older app: it is kept, and asked for without an epoch.
 */
class DataStoreWatermarks(private val store: DataStore<Preferences>) : WatermarkStore {

    override suspend fun snapshot(): WatermarkStore.Snapshot {
        val prefs = store.data.first()
        val epoch = prefs[EPOCH_KEY]
        val seqs = prefs.asMap().entries
            .filter { it.key.name.startsWith(SEQ_PREFIX) }
            .associate { it.key.name.removePrefix(SEQ_PREFIX) to seqStringToLong(it.value) }
        val sessionEpochs = prefs.asMap().entries
            .filter { it.key.name.startsWith(SEQ_EPOCH_PREFIX) }
            .mapNotNull { (key, value) -> (value as? String)?.let { key.name.removePrefix(SEQ_EPOCH_PREFIX) to it } }
            .toMap()
        return WatermarkStore.Snapshot(epoch, seqs, sessionEpochs)
    }

    override suspend fun setEpoch(epoch: String) {
        store.edit { it[EPOCH_KEY] = epoch }
    }

    override suspend fun setSeq(sessionId: String, seq: Long, epoch: String?) {
        store.edit { prefs ->
            val key = seqKey(sessionId)
            val epochKey = seqEpochKey(sessionId)
            if (epoch != null && epoch != prefs[epochKey]) {
                // another epoch: the numbering starts over
                prefs[key] = seq.toString()
                prefs[epochKey] = epoch
            } else {
                val current = prefs[key]?.let(::seqStringToLong) ?: Long.MIN_VALUE
                if (current < seq) prefs[key] = seq.toString()
            }
        }
    }

    override suspend fun removeSeq(sessionId: String) {
        store.edit { prefs ->
            prefs.remove(seqKey(sessionId))
            prefs.remove(seqEpochKey(sessionId))
        }
    }

    override suspend fun clear(newEpoch: String) {
        store.edit { prefs ->
            prefs.asMap().keys.filter { it.name.startsWith(SEQ_PREFIX) || it.name.startsWith(SEQ_EPOCH_PREFIX) }.forEach { prefs.remove(it) }
            prefs[EPOCH_KEY] = newEpoch
        }
    }

    companion object {
        private const val SEQ_PREFIX = "seq."
        private const val SEQ_EPOCH_PREFIX = "seq_epoch."
        private val EPOCH_KEY = stringPreferencesKey("replay_epoch")

        private fun seqKey(sessionId: String) = stringPreferencesKey(SEQ_PREFIX + sessionId)

        private fun seqEpochKey(sessionId: String) = stringPreferencesKey(SEQ_EPOCH_PREFIX + sessionId)

        private fun seqStringToLong(value: Any?): Long =
            (value as? String)?.toLongOrNull() ?: Long.MIN_VALUE

        fun fromContext(context: Context): DataStoreWatermarks =
            DataStoreWatermarks(context.watermarkDataStore)
    }
}
