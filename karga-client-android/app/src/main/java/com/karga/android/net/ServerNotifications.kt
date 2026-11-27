package com.karga.android.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException

/**
 * K44: the notification mode of the server this phone is paired with. The
 * server is the only place it is set (`karga setup` › Manage notifications);
 * the phone reads it from `GET /v1/notifications` and acts on it. It never
 * changes to another mode on its own.
 */
enum class ServerNotificationMode {
    OFF, INSTANT, TIME;

    /** The server's own spelling (`NotificationMode::as_str`, `sidecar/src/config.rs`). */
    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String?): ServerNotificationMode? = values().firstOrNull { it.wire == value }
    }
}

/** How ready Instant is on the server: its `status`, in its own words. */
enum class InstantStatus {
    READY, KEY_MISSING, UNVERIFIED, KEY_REJECTED, MESSAGING_DISABLED, APP_NOT_REGISTERED;

    /** The server's own spelling (`InstantStatus::as_str`, `sidecar/src/notifications.rs`). */
    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String?): InstantStatus? = values().firstOrNull { it.wire == value }
    }
}

/** The Firebase project's public client settings; the server sends them only once its key is checked. */
data class FirebaseClientSettings(
    val applicationId: String,
    val projectId: String,
    val apiKey: String,
    val senderId: String,
)

/** One answer of `GET /v1/notifications`. */
data class ServerNotifications(
    val mode: ServerNotificationMode,
    val intervalMinutes: Int,
    /** Present only while the mode is Instant. */
    val instant: Instant? = null,
) {
    data class Instant(
        val status: InstantStatus,
        val projectId: String,
        val registered: Boolean,
        /** Null unless the status is Ready. */
        val firebase: FirebaseClientSettings?,
    )

    /** Instant can wake this phone now: a checked key, and the settings to hear it with. */
    val instantReady: Boolean
        get() = instant != null &&
            mode == ServerNotificationMode.INSTANT &&
            instant.status == InstantStatus.READY &&
            instant.firebase != null

    companion object {
        /**
         * Parses a `GET /v1/notifications` body strictly: anything this app
         * does not understand throws, so the caller keeps what it had.
         */
        @Throws(IOException::class)
        fun parse(text: String): ServerNotifications = try {
            val obj = Json.parseToJsonElement(text).jsonObject
            val mode = ServerNotificationMode.fromWire(obj.text("mode"))
                ?: throw IOException("notifications: unknown or missing mode")
            val interval = obj["interval_minutes"]?.jsonPrimitive?.intOrNull
                ?: throw IOException("notifications: missing interval_minutes")
            if (interval < 1) throw IOException("notifications: interval_minutes must be positive")
            val instant = when (val raw = obj["instant"]) {
                null, is JsonNull -> null
                else -> {
                    val view = raw.jsonObject
                    Instant(
                        status = InstantStatus.fromWire(view.text("status"))
                            ?: throw IOException("notifications: unknown or missing instant status"),
                        projectId = view.text("project_id").orEmpty(),
                        registered = view["registered"]?.jsonPrimitive?.booleanOrNull
                            ?: throw IOException("notifications: missing registered"),
                        firebase = when (val firebase = view["firebase"]) {
                            null, is JsonNull -> null
                            else -> firebase.jsonObject.let { f ->
                                FirebaseClientSettings(
                                    applicationId = f.text("application_id")
                                        ?: throw IOException("notifications: client settings without application_id"),
                                    projectId = f.text("project_id")
                                        ?: throw IOException("notifications: client settings without project_id"),
                                    apiKey = f.text("api_key")
                                        ?: throw IOException("notifications: client settings without api_key"),
                                    senderId = f.text("sender_id")
                                        ?: throw IOException("notifications: client settings without sender_id"),
                                )
                            }
                        },
                    )
                }
            }
            if (mode == ServerNotificationMode.INSTANT && instant == null) {
                throw IOException("notifications: instant mode without its status")
            }
            ServerNotifications(mode, interval, instant)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("malformed notifications response", e)
        }

        /** What the store kept: null for nothing, and for text this version cannot read. */
        fun fromStored(text: String?): ServerNotifications? {
            val trimmed = text?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            return runCatching { parse(trimmed) }.getOrNull()
        }

        private fun JsonObject.text(name: String): String? =
            (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }

    /** The same shape as the wire answer, so the store is read back through [parse]. */
    fun toJson(): String = buildJsonObject {
        put("mode", mode.wire)
        put("interval_minutes", intervalMinutes)
        instant?.let { i ->
            put("instant", buildJsonObject {
                put("status", i.status.wire)
                put("project_id", i.projectId)
                put("registered", i.registered)
                i.firebase?.let { f ->
                    put("firebase", buildJsonObject {
                        put("project_id", f.projectId)
                        put("sender_id", f.senderId)
                        put("application_id", f.applicationId)
                        put("api_key", f.apiKey)
                    })
                }
            })
        }
    }.toString()
}
