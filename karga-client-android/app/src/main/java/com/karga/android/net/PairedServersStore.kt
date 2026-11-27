package com.karga.android.net

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A server this phone is paired with (Flow 27). The current one is also the [ConnectionConfigStore]'s config. */
@Serializable
data class PairedServer(
    val host: String,
    val port: Int,
    /** This phone's name on that server. */
    val deviceName: String,
    val profile: String = ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
) {
    val address: String get() = "$host:$port"
    fun same(other: PairedServer): Boolean = host == other.host && port == other.port
    fun asConfig(): ConnectionConfig = ConnectionConfig(host = host, port = port, deviceName = deviceName)
}

private val Context.pairedServersStore: DataStore<Preferences> by preferencesDataStore(name = "paired_servers")

/**
 * Every server this phone paired with, in pairing order. Nothing secret: the phone's key is the same for all of
 * them and lives in the keystore. Each server keeps its own chats and settings on the server itself.
 */
class PairedServersStore(context: Context) {
    private val store = context.applicationContext.pairedServersStore

    val servers: Flow<List<PairedServer>> = store.data.map { decode(it[LIST_KEY]) }

    /** Adds [server], or updates the entry for its address (a new name or profile after pairing again). */
    suspend fun remember(server: PairedServer) {
        store.edit { prefs -> prefs[LIST_KEY] = encode(upsert(decode(prefs[LIST_KEY]), server)) }
    }

    suspend fun forget(server: PairedServer) {
        store.edit { prefs -> prefs[LIST_KEY] = encode(decode(prefs[LIST_KEY]).filterNot { it.same(server) }) }
    }

    companion object {
        private val LIST_KEY = stringPreferencesKey("servers")
        private val json = Json { ignoreUnknownKeys = true }
        private val serializer = ListSerializer(PairedServer.serializer())

        fun upsert(list: List<PairedServer>, server: PairedServer): List<PairedServer> =
            if (list.any { it.same(server) }) list.map { if (it.same(server)) server else it } else list + server

        fun decode(text: String?): List<PairedServer> =
            if (text.isNullOrBlank()) emptyList() else runCatching { json.decodeFromString(serializer, text) }.getOrDefault(emptyList())

        fun encode(list: List<PairedServer>): String = json.encodeToString(serializer, list)
    }
}
