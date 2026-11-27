package com.karga.android.net

import com.karga.android.domain.MenuFetch
import com.karga.android.domain.TelegramMenuEntry
import com.karga.android.domain.TelegramMenuSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * C1: fetches Telegram's command menu from the sidecar itself via
 * `GET /v1/commands/menu` (`sidecar/src/api.rs::commands_menu`). The sidecar
 * builds it one-shot with Hermes' own `telegram_menu_commands` — the same
 * entries/order/descriptions the gateway registers with setMyCommands — and
 * caches it briefly, so this is read-from-Hermes-at-runtime, never a bundled
 * list. Every call uses a fresh single-use challenge signed exactly like the
 * `/ws` handshake; only a paired device gets an answer.
 *
 * - 200 → the payload's entries (menu order)
 * - 404 / 503 / transport failure → [IOException]; the caller keeps the
 *   gateway's catalog menu (complete.slash), which is the required degrade.
 *
 * PF1-3b (docs/PROTOCOL.md §conditional requests, sidecar 70d2416): a 200
 * also carries a strong quoted `ETag`; the stored tag is re-sent verbatim as
 * `If-None-Match` and a 304 is [MenuFetch.NotModified] — the cached body is
 * current, nothing is re-parsed. A missing/odd ETag header never breaks the
 * fetch (treated as a plain 200); a 304 without a sent validator is a
 * contract violation and degrades like an error.
 */
class CommandsMenuHttp(
    private val config: () -> ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).build(),
) : TelegramMenuSource {

    /** PF1-3b: the validating fetch — the whole wire half of the contract. */
    @Throws(IOException::class)
    override suspend fun fetchValidated(ifNoneMatch: String?): MenuFetch {
        val cfg = config()
        if (!cfg.isConfigured) throw IOException("not paired")
        val nonce = suspendCancellableCoroutine { cont ->
            fetchChallenge.fetch(cfg.challengeUrl) { r ->
                if (!cont.isActive) return@fetch
                r.fold(
                    onSuccess = { cont.resume(it) },
                    onFailure = { e -> cont.resumeWithException(e as? IOException ?: IOException(e)) },
                )
            }
        }
        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("http://${cfg.host}:${cfg.port}$MENU_PATH")
                .get()
                .apply {
                    SidecarHandshake.headers(key, nonce).forEach { (k, v) -> header(k, v) }
                    // PF1-3b: the exact stored validator, verbatim (quotes
                    // included) — one header line, never a list (PROTOCOL.md)
                    if (!ifNoneMatch.isNullOrBlank()) header("If-None-Match", ifNoneMatch)
                }
                .build()
            client.newCall(request).execute().use { response ->
                when {
                    // the contract's 304: same ETag, empty body, nothing to parse.
                    // Only trusted when WE offered a validator — a bare 304 is a
                    // contract violation and degrades like an error below.
                    response.code == 304 && !ifNoneMatch.isNullOrBlank() -> MenuFetch.NotModified
                    !response.isSuccessful -> throw IOException("commands menu fetch failed: HTTP ${response.code}")
                    else -> MenuFetch.Fresh(
                        entries = parseMenu(response.body.string()),
                        // absent/odd validator: never breaks the fetch — the
                        // next one simply goes out without a validator
                        etag = response.header("ETag"),
                    )
                }
            }
        }
    }

    /** Legacy shape: no validator sent, entries only (today's callers). */
    override suspend fun fetch(): List<TelegramMenuEntry>? =
        when (val r = fetchValidated(ifNoneMatch = null)) {
            is MenuFetch.Fresh -> r.entries
            // unreachable: no validator was offered, so the sidecar answers 200
            MenuFetch.NotModified -> null
        }

    companion object {
        /** MUST match the route registered in `sidecar/src/proxy.rs`. */
        const val MENU_PATH = "/v1/commands/menu"
        private const val CALL_TIMEOUT_SECONDS = 25L

        /** Parse a `GET /v1/commands/menu` body:
         *  `{"source":"telegram","hidden":N,"commands":[{"name","description"}]}`. */
        fun parseMenu(text: String): List<TelegramMenuEntry> {
            val obj: JsonObject = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw IOException("malformed commands menu response", e)
            }
            val commands = obj["commands"]?.jsonArray ?: throw IOException("commands menu has no commands array")
            if (commands.isEmpty()) throw IOException("commands menu is empty")
            return commands.mapIndexed { i, el ->
                val entry = el as? JsonObject ?: throw IOException("menu entry $i is not an object")
                val name = entry["name"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() && it.all { c -> c.isLowerCase() || c.isDigit() || c == '_' } }
                    ?: throw IOException("menu entry $i has no telegram name")
                val description = entry["description"]?.jsonPrimitive?.contentOrNull ?: ""
                TelegramMenuEntry(name = name, description = description)
            }
        }
    }
}
