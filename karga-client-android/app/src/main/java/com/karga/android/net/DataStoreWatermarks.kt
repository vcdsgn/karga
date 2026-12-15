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
 * kill (PROTOCOL.md "Open items" 4). Keys: one epoch string + one seq
 * string per session (`seq.<session_id>`).
 */
class DataStoreWatermarks(private val store: DataStore<Preferences>) : WatermarkStore {

    override suspend fun snapshot(): WatermarkStore.Snapshot {
        val prefs = store.data.first()
        val epoch = prefs[EPOCH_KEY]
        val seqs = prefs.asMap().entries
            .filter { it.key.name.startsWith(SEQ_PREFIX) }
            .associate { it.key.name.removePrefix(SEQ_PREFIX) to seqStringToLong(it.value) }
        return WatermarkStore.Snapshot(epoch, seqs)
    }

    override suspend fun setEpoch(epoch: String) {
        store.edit { it[EPOCH_KEY] = epoch }
    }

    override suspend fun setSeq(sessionId: String, seq: Long) {
        store.edit { prefs ->
            val key = seqKey(sessionId)
            val current = prefs[key]?.let(::seqStringToLong) ?: Long.MIN_VALUE
            if (current < seq) prefs[key] = seq.toString()
        }
    }

    override suspend fun removeSeq(sessionId: String) {
        store.edit { prefs -> prefs.remove(seqKey(sessionId)) }
    }

    override suspend fun clear(newEpoch: String) {
        store.edit { prefs ->
            prefs.asMap().keys.filter { it.name.startsWith(SEQ_PREFIX) }.forEach { prefs.remove(it) }
            prefs[EPOCH_KEY] = newEpoch
        }
    }

    companion object {
        private const val SEQ_PREFIX = "seq."
        private val EPOCH_KEY = stringPreferencesKey("replay_epoch")

        private fun seqKey(sessionId: String) = stringPreferencesKey(SEQ_PREFIX + sessionId)

        private fun seqStringToLong(value: Any?): Long =
            (value as? String)?.toLongOrNull() ?: Long.MIN_VALUE

        fun fromContext(context: Context): DataStoreWatermarks =
            DataStoreWatermarks(context.watermarkDataStore)
    }
}
