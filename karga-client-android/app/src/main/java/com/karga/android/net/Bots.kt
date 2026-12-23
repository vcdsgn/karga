package com.karga.android.net

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Bots (Flows 37–43, karga-dev #15; BRIEF K79). A bot is a Hermes profile the server offers: the default bot (the
 * profile `karga setup` saved, K68) and the ones its config names. The phone learns them from the server's
 * `GET /health` (`profile`, and `profiles: [{name, served}]`, the default bot first). A bot the gateway lists but does
 * not serve is "not running" (F41).
 */
data class Bot(val name: String, val served: Boolean)

/** The bots of the server the app is on (D6), the default bot first, in the server's order. */
data class BotRoster(val defaultName: String, val bots: List<Bot>) {
    val several: Boolean get() = bots.size > 1

    fun has(name: String): Boolean = bots.any { it.name == name }

    fun bot(name: String): Bot? = bots.firstOrNull { it.name == name }

    companion object {
        /**
         * The roster in a health answer. A server from before K79 names only `profile`: one bot. One from before K68
         * names none: null, and the phone keeps the profile it stored at pairing.
         */
        fun fromHealth(text: String): BotRoster? = try {
            val root = Json.parseToJsonElement(text).jsonObject
            val default = root["profile"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val listed = (root["profiles"] as? JsonArray)?.mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val name = o["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                Bot(name, o["served"]?.jsonPrimitive?.booleanOrNull ?: true)
            }.orEmpty().distinctBy { it.name }
            when {
                default == null && listed.isEmpty() -> null
                default == null -> BotRoster(listed.first().name, listed)
                listed.none { it.name == default } -> BotRoster(default, listOf(Bot(default, true)) + listed)
                else -> BotRoster(default, listOf(listed.first { it.name == default }) + listed.filter { it.name != default })
            }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * What this phone keeps about the bots of one server (D5): the bot on screen, the pinned bots in the order they were
 * pinned, the hidden and the muted bots, and the chat last open in each bot (A5). Nothing syncs.
 */
data class BotChoices(
    val active: String? = null,
    val pinned: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val muted: Set<String> = emptySet(),
    val lastChat: Map<String, String> = emptyMap(),
)

/** The rail and Settings › Bots, in order (A1, A3). Pure, so the order is proven on the JVM. */
object BotOrder {
    /** The default bot, then the pinned bots (in the order they were pinned), then the rest, in the server's order. */
    fun ordered(roster: BotRoster, choices: BotChoices): List<Bot> {
        val default = roster.bots.filter { it.name == roster.defaultName }
        val rest = roster.bots.filter { it.name != roster.defaultName }
        val pinned = choices.pinned.mapNotNull { name -> rest.firstOrNull { it.name == name } }
        return default + pinned + rest.filter { it.name !in choices.pinned }
    }

    /** What the rail shows: every bot but the hidden ones, except the bot on screen, which stays with its bar (A3). */
    fun onRail(roster: BotRoster, choices: BotChoices, active: String): List<Bot> =
        ordered(roster, choices).filter { it.name !in choices.hidden || it.name == active || it.name == roster.defaultName }

    /** The bot on screen: the one that was, while the server still offers it, else the default bot (A2). */
    fun active(roster: BotRoster, choices: BotChoices): String =
        choices.active?.takeIf { roster.has(it) } ?: roster.defaultName
}

/**
 * Which bot a request goes to (K19, K68, K79): each frame names its bot's profile, and nothing ever changes Hermes'
 * active profile. A frame that names a session goes to that session's bot, whichever bot is on screen, so an answer
 * to an approval in a bot the user left still reaches it; any other frame goes to the bot on screen. The default bot
 * is named by naming no profile, as every frame did before bots, so a server from before K79 sees the frames it knows.
 *
 * The phone learns each session's bot from the answers that name sessions (`session.create`, `session.resume`,
 * `session.list`), and from the frames it sent with a session id.
 */
class BotRouting(
    /** The bot on screen; null or the default bot's name sends no profile. */
    private val active: () -> String?,
    /** The default bot's name, once the server said it. */
    private val defaultName: () -> String?,
) {
    /** Session id (runtime or stored) → its bot; [DEFAULT] for the default bot. */
    private val sessions = ConcurrentHashMap<String, String>()

    /** Runtime session id → the stored id it was resumed or created from (the drawer's rows are stored ids). */
    private val stored = ConcurrentHashMap<String, String>()

    /** The stored id of [sessionId] when the phone saw it resumed or created; else [sessionId] itself. */
    fun storedOf(sessionId: String): String = stored[sessionId] ?: sessionId

    /** The bot of [sessionId], when the phone has seen it: a bot's name, or the default bot's name when it is the default's. */
    fun botOf(sessionId: String?): String? {
        val bot = sessions[sessionId ?: return null] ?: return null
        return if (bot == DEFAULT) defaultName() ?: DEFAULT else bot
    }

    /** A frame as it goes out, and the bot it names (null: the default bot). */
    data class Scoped(val wire: String, val bot: String?, val method: String?, val params: JsonObject?)

    /** [wire] with its bot named; [pinned] overrides the bot on screen for frames that name no session. */
    fun scope(wire: String, pinned: BotPin? = null): Scoped {
        val frame = try {
            Json.parseToJsonElement(wire) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return Scoped(wire, null, null, null)
        val method = frame["method"]?.jsonPrimitive?.contentOrNull ?: return Scoped(wire, null, null, null)
        val params = frame["params"] as? JsonObject
        // a frame that names its profile already, and the `profiles.*` verbs that name their bot as `name`
        if (method in UNSCOPED || method.startsWith("profiles.")) return Scoped(wire, null, method, params)
        params?.get("profile")?.let { named ->
            val name = (named as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            return Scoped(wire, name?.takeIf { it != defaultName() }, method, params)
        }
        val sessionId = params?.get("session_id")?.jsonPrimitive?.contentOrNull
        val bot = when {
            sessionId != null && sessions.containsKey(sessionId) -> sessions[sessionId]?.takeIf { it != DEFAULT }
            pinned != null -> pinned.bot
            else -> active()
        }?.takeIf { it != defaultName() && it.isNotBlank() }
        if (bot == null) return Scoped(wire, null, method, params)
        val named = JsonObject((params ?: JsonObject(emptyMap())) + ("profile" to JsonPrimitive(bot)))
        val rewritten = JsonObject(frame + ("params" to named))
        return Scoped(rewritten.toString(), bot, method, named)
    }

    /** Learns the sessions an answer to [scoped] names, as [scoped]'s bot's. */
    fun learn(scoped: Scoped, result: JsonElement?) {
        val bot = scoped.bot ?: DEFAULT
        val params = scoped.params
        params?.get("session_id")?.jsonPrimitive?.contentOrNull?.let { if (scoped.method != null) sessions.putIfAbsent(it, bot) }
        val answer = result as? JsonObject ?: return
        when (scoped.method) {
            "session.create", "session.resume" -> {
                val runtime = answer["session_id"]?.jsonPrimitive?.contentOrNull
                val storedId = answer["stored_session_id"]?.jsonPrimitive?.contentOrNull
                    ?: params?.get("session_id")?.jsonPrimitive?.contentOrNull?.takeIf { scoped.method == "session.resume" }
                runtime?.let { sessions[it] = bot }
                storedId?.let { sessions[it] = bot }
                if (runtime != null && storedId != null) stored[runtime] = storedId
            }
            "session.list" -> (answer["sessions"] as? JsonArray)?.forEach { row ->
                (row as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.let { sessions[it] = bot }
            }
        }
    }

    /** Records that [sessionId] is [bot]'s (null: the default bot's). */
    fun remember(sessionId: String, bot: String?) {
        sessions[sessionId] = bot?.takeIf { it != defaultName() } ?: DEFAULT
    }

    companion object {
        /** The default bot in the session map. */
        const val DEFAULT = ""

        /** Frames that are the gateway's own and name no bot: `runtime.describe` takes no params at all, and refuses a `profile` (BL-12). */
        private val UNSCOPED = setOf("ping", "client.capabilities", "capabilities", "runtime.describe")
    }
}

/**
 * A bot named for every frame a block of work sends that names no session, whichever bot is on screen: the cron
 * channel and the wake digest read the bot they were started for. [bot] null is the default bot.
 */
class BotPin(val bot: String?) : AbstractCoroutineContextElement(BotPin) {
    companion object Key : CoroutineContext.Key<BotPin> {
        /** The default bot, named by naming none. */
        val DEFAULT = BotPin(null)

        suspend fun current(): BotPin? = currentCoroutineContext()[BotPin]
    }
}
