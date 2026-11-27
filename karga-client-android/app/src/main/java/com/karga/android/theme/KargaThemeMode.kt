package com.karga.android.theme

import android.content.SharedPreferences

/**
 * The user's theme choice, modelled exactly as Hermes Desktop models it (`ThemeMode = 'light' | 'dark' | 'system'`):
 * the same three values on the wire, the same default, and the same [resolve]. K40 (V, 2026-11-24); until then the
 * app only followed the phone (K21), and the Settings row that showed "System" was inert.
 */
enum class KargaThemeMode(val wire: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark"),
    ;

    /** Whether the palette is Light, given what the phone's night setting says. [SYSTEM] defers to the phone. */
    fun resolve(systemLight: Boolean): Boolean = when (this) {
        SYSTEM -> systemLight
        LIGHT -> true
        DARK -> false
    }

    companion object {
        /** The preference key inside the app's settings file. */
        const val KEY = "theme"

        val DEFAULT = SYSTEM

        /** Anything unknown (including nothing stored yet) is the default: never a crash, never a blank theme. */
        fun fromWire(wire: String?): KargaThemeMode = entries.firstOrNull { it.wire == wire } ?: DEFAULT

        fun load(prefs: SharedPreferences): KargaThemeMode = fromWire(prefs.getString(KEY, null))

        fun store(prefs: SharedPreferences, mode: KargaThemeMode) {
            prefs.edit().putString(KEY, mode.wire).apply()
        }
    }
}
