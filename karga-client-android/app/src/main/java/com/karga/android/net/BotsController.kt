package com.karga.android.net

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Where a server's [BotChoices] are kept on this phone (D5). */
interface BotChoicesStore {
    fun load(server: String): BotChoices
    fun save(server: String, choices: BotChoices)
}

/** [BotChoicesStore] in the app's private preferences, one JSON value per server address. */
class SharedPrefsBotChoicesStore(context: Context) : BotChoicesStore {
    private val prefs = context.applicationContext.getSharedPreferences("karga_bots", Context.MODE_PRIVATE)

    override fun load(server: String): BotChoices = decode(prefs.getString(server, null))

    override fun save(server: String, choices: BotChoices) {
        prefs.edit().putString(server, encode(choices)).apply()
    }

    companion object {
        fun encode(c: BotChoices): String = JSONObject()
            .put("active", c.active ?: JSONObject.NULL)
            .put("pinned", JSONArray(c.pinned))
            .put("hidden", JSONArray(c.hidden.toList()))
            .put("muted", JSONArray(c.muted.toList()))
            .put("last_chat", JSONObject(c.lastChat as Map<*, *>))
            .toString()

        fun decode(text: String?): BotChoices {
            if (text.isNullOrBlank()) return BotChoices()
            return try {
                val o = JSONObject(text)
                fun list(key: String): List<String> = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                val last = o.optJSONObject("last_chat")
                BotChoices(
                    active = if (o.isNull("active")) null else o.optString("active").takeIf { it.isNotBlank() },
                    pinned = list("pinned"),
                    hidden = list("hidden").toSet(),
                    muted = list("muted").toSet(),
                    lastChat = last?.keys()?.asSequence()?.associateWith { last.getString(it) }.orEmpty(),
                )
            } catch (e: Exception) {
                BotChoices()
            }
        }
    }
}

/** In memory: tests and the demo. */
class InMemoryBotChoicesStore : BotChoicesStore {
    private val saved = HashMap<String, BotChoices>()
    override fun load(server: String): BotChoices = saved[server] ?: BotChoices()
    override fun save(server: String, choices: BotChoices) {
        saved[server] = choices
    }
}

/** What happened to the bot on screen that the screen must say (F41.02). */
sealed interface BotEvent {
    /** The bot on screen left the server; the app is back on the default bot. */
    data class Left(val bot: String, val server: String, val backTo: String) : BotEvent
}

/**
 * The bots of the server the app is on (Flows 37–43): the roster as the server's `/health` names it, refreshed when
 * the connection comes up, when the drawer opens and every [REFRESH_MS] while asked; this phone's choices about them
 * (D5); and the bot on screen, which [routing] names on every frame.
 */
class BotsController(
    private val scope: CoroutineScope,
    private val store: BotChoicesStore,
    /** The server's `/health` body; null when it cannot be read. */
    private val health: suspend (ConnectionConfig) -> String?,
) {
    private val _roster = MutableStateFlow<BotRoster?>(null)
    /** Null until the server has named its bots (or for a server from before K68). */
    val roster: StateFlow<BotRoster?> = _roster.asStateFlow()

    private val _choices = MutableStateFlow(BotChoices())
    val choices: StateFlow<BotChoices> = _choices.asStateFlow()

    private val _events = MutableSharedFlow<BotEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<BotEvent> = _events.asSharedFlow()

    @Volatile private var server: ConnectionConfig? = null
    private val lock = Mutex()

    /** The bot on screen, or null while the server has not named its bots (the default bot). */
    fun activeName(): String? = _roster.value?.let { BotOrder.active(it, _choices.value) } ?: _choices.value.active

    val routing = BotRouting(active = ::activeName, defaultName = { _roster.value?.defaultName })

    private fun key(config: ConnectionConfig) = "${config.host}:${config.port}"

    /** The app is on [config]: its choices are read, and its bots asked for. */
    fun onServer(config: ConnectionConfig?) {
        val before = server
        server = config
        if (config == null) {
            _roster.value = null
            _choices.value = BotChoices()
            return
        }
        if (before == null || key(before) != key(config)) {
            _roster.value = null
            _choices.value = store.load(key(config))
        }
        scope.launch { refresh() }
    }

    /** Asks the server for its bots now. A failed read keeps what the phone knew. */
    suspend fun refresh() {
        val config = server ?: return
        val text = health(config) ?: return
        val roster = BotRoster.fromHealth(text) ?: return
        lock.withLock {
            if (server?.let(::key) != key(config)) return
            val wasActive = activeName()
            _roster.value = roster
            val chosen = _choices.value.active
            if (chosen != null && !roster.has(chosen)) {
                // the bot on screen left the server (F41.02): back to the default bot, said once
                update { it.copy(active = null) }
                if (wasActive == chosen) _events.tryEmit(BotEvent.Left(chosen, config.host, roster.defaultName))
            }
        }
    }

    private fun update(change: (BotChoices) -> BotChoices) {
        val config = server ?: return
        val next = change(_choices.value)
        _choices.value = next
        store.save(key(config), next)
    }

    /** Makes [name] the bot on screen. Nothing is paired again; frames name it from now on. */
    fun switchTo(name: String) = update { it.copy(active = name.takeIf { n -> n != _roster.value?.defaultName }) }

    fun setPinned(name: String, pinned: Boolean) = update {
        it.copy(pinned = if (pinned) it.pinned.filter { n -> n != name } + name else it.pinned - name)
    }

    fun setHidden(name: String, hidden: Boolean) = update {
        it.copy(hidden = if (hidden) it.hidden + name else it.hidden - name)
    }

    fun setMuted(name: String, muted: Boolean) = update {
        it.copy(muted = if (muted) it.muted + name else it.muted - name)
    }

    /** The chat last open in [bot] (A5), or none when [storedId] is null (a new chat). */
    fun rememberChat(bot: String, storedId: String?) = update {
        if (it.lastChat[bot] == storedId) it
        else it.copy(lastChat = if (storedId == null) it.lastChat - bot else it.lastChat + (bot to storedId))
    }

    fun isMuted(bot: String): Boolean = bot in _choices.value.muted

    companion object {
        const val REFRESH_MS = 30_000L
    }
}
