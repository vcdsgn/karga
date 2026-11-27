package com.karga.android.net

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.sessionDataStore: DataStore<Preferences> by preferencesDataStore(name = "sessions")

/**
 * The app's OWN chat session (A16): the app never adopts
 * `session.most_recent` — that returns whichever surface is live
 * (the Telegram gateway's session, live-proven 10:5x) and prompt.submit
 * into a foreign session is a 4001. Instead the app persists its own
 * durable handle and resumes or creates:
 *
 *   launch → [own] present?  → session.resume(own.storedSessionId)
 *                              (4001 = backend restarted → session.create)
 *            else             → session.create {source: "karga"}
 *
 * The runtime id is persisted too — it keys the replay watermarks
 * (DataStoreWatermarks) across same-process reconnects.
 */
interface SessionStore {

    suspend fun own(): OwnSession?

    suspend fun save(session: OwnSession)

    suspend fun clear()

    /** [storedSessionId] is the durable resume handle; [runtimeSessionId] keys watermarks. */
    data class OwnSession(
        val storedSessionId: String,
        val runtimeSessionId: String,
        val title: String? = null,
        /**
         * NS1-C: true while the handle was saved from a `session.create` that
         * returned zero messages — the server row may not exist yet (upstream
         * persists lazily, on the first message). Resuming such a key
         * MATERIALIZES an empty row ("minted-but-unpersisted key", gui.log)
         * instead of 4007ing, so the acquire probes the fresh two-store list
         * first and never resumes an unlisted one. Any successful resume or
         * a listed row proves the handle — the flag clears.
         */
        val mintedShell: Boolean = false,
    )
}

/** In-memory [SessionStore] — tests. */
class InMemorySessionStore : SessionStore {
    private var value: SessionStore.OwnSession? = null

    override suspend fun own(): SessionStore.OwnSession? = value

    override suspend fun save(session: SessionStore.OwnSession) {
        value = session
    }

    override suspend fun clear() {
        value = null
    }
}

/** DataStore-backed [SessionStore]; survives process death alongside the watermarks. */
class DataStoreSessionStore(private val store: DataStore<Preferences>) : SessionStore {

    override suspend fun own(): SessionStore.OwnSession? {
        val prefs = store.data.first()
        val stored = prefs[STORED_KEY] ?: return null
        val runtime = prefs[RUNTIME_KEY] ?: return null
        return SessionStore.OwnSession(stored, runtime, prefs[TITLE_KEY], prefs[MINTED_KEY] ?: false)
    }

    override suspend fun save(session: SessionStore.OwnSession) {
        store.edit { prefs ->
            prefs[STORED_KEY] = session.storedSessionId
            prefs[RUNTIME_KEY] = session.runtimeSessionId
            session.title?.let { prefs[TITLE_KEY] = it } ?: prefs.remove(TITLE_KEY)
            if (session.mintedShell) prefs[MINTED_KEY] = true else prefs.remove(MINTED_KEY)
        }
    }

    override suspend fun clear() {
        store.edit { it.clear() }
    }

    companion object {
        private val STORED_KEY = stringPreferencesKey("own_stored_session_id")
        private val RUNTIME_KEY = stringPreferencesKey("own_runtime_session_id")
        private val TITLE_KEY = stringPreferencesKey("own_session_title")
        private val MINTED_KEY = booleanPreferencesKey("own_session_minted_shell")

        fun fromContext(context: Context): DataStoreSessionStore =
            DataStoreSessionStore(context.applicationContext.sessionDataStore)
    }
}
