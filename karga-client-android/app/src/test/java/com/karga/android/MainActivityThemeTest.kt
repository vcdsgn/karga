package com.karga.android

import android.content.Context
import android.content.res.Configuration
import android.content.res.Configuration.UI_MODE_NIGHT_MASK
import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.test.core.app.ApplicationProvider
import com.karga.android.theme.KargaThemeMode
import com.karga.android.ui.karga.chat.KARGA_CHAT_PREFS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * K40: the user's theme choice is applied to the activity's context in `MainActivity.attachBaseContext`, before any
 * code reads it. These tests build the real activity under a phone in day or night mode and read back what its
 * context reports; that value is what the window theme, the palette and the status-bar style all follow.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MainActivityThemeTest {
    private fun prefs() = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE)

    /** The night mode a freshly attached MainActivity reports, under the phone's current qualifiers. */
    private fun nightModeOfActivity(): Int {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        return activity.resources.configuration.uiMode and UI_MODE_NIGHT_MASK
    }

    private fun stored(wire: String?) {
        val editor = prefs().edit().clear()
        if (wire != null) editor.putString(KargaThemeMode.KEY, wire)
        editor.commit()
    }

    @Test
    fun `Light overrides a phone in night mode`() {
        stored("light")
        RuntimeEnvironment.setQualifiers("night")
        assertEquals(UI_MODE_NIGHT_NO, nightModeOfActivity())
    }

    @Test
    fun `Dark overrides a phone in day mode`() {
        stored("dark")
        RuntimeEnvironment.setQualifiers("notnight")
        assertEquals(UI_MODE_NIGHT_YES, nightModeOfActivity())
    }

    @Test
    fun `System leaves the phone's night setting alone`() {
        stored("system")
        RuntimeEnvironment.setQualifiers("notnight")
        assertEquals(UI_MODE_NIGHT_NO, nightModeOfActivity())
        RuntimeEnvironment.setQualifiers("night")
        assertEquals(UI_MODE_NIGHT_YES, nightModeOfActivity())
    }

    @Test
    fun `nothing stored yet behaves as System`() {
        stored(null)
        RuntimeEnvironment.setQualifiers("night")
        assertEquals(UI_MODE_NIGHT_YES, nightModeOfActivity())
    }

    @Test
    fun `a pick is stored and read back as the same choice`() {
        for (mode in KargaThemeMode.entries) {
            KargaThemeMode.store(prefs(), mode)
            assertEquals(mode, KargaThemeMode.load(prefs()))
        }
        // the file is the app's existing settings file, so the choice survives alongside the other settings
        assertTrue(prefs().contains(KargaThemeMode.KEY))
        assertFalse(prefs().getString(KargaThemeMode.KEY, "")!!.isEmpty())
    }
}
