package com.karga.android.ui.karga.chat

import com.karga.android.net.SttSettings
import com.karga.android.stt.DictationInfoHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Flow 25: the Dictation page's facts (F25.05) and the language choices (F25.06). */
class DictationSettingsTest {

    @Test
    fun `a catalogued local model shows its role and measured indicators`() {
        val info = DictationInfoHttp.parse(
            """{"provider":"local","model":"small","role":"Balanced","speed_dots":4,"accuracy_dots":3,"speed_x":13.3}""",
        )!!
        val facts = KargaDictationCopy.facts(info, SttSettings(language = "tr", cleanup = false), KargaDictationCopy.NOT_CHECKED).toMap()
        assertEquals("This computer · karga-whisper", facts["Speech"])
        assertEquals("small · Balanced", facts["Model"])
        assertEquals("●●●●○ 13× real time", facts["Speed"])
        assertEquals("●●●○○", facts["Accuracy"])
        assertEquals("Turkish", facts["Language"])
        assertEquals("Off", facts["Clean up"])
    }

    @Test
    fun `an API shows its host and no indicators, an unknown server says so`() {
        val api = DictationInfoHttp.parse("""{"provider":"api","model":"whisper-1","host":"api.openai.com"}""")!!
        val facts = KargaDictationCopy.facts(api, SttSettings(), KargaDictationCopy.NOT_CHECKED).toMap()
        assertEquals("Your speech API · api.openai.com", facts["Speech"])
        assertNull(facts["Speed"])
        assertEquals("Auto", facts["Language"])
        assertEquals("Not reported", KargaDictationCopy.facts(null, SttSettings(), "").toMap()["Model"])
        assertNull(DictationInfoHttp.parse("nope"))
    }

    @Test
    fun `the language sheet offers Auto first, then the frame's languages`() {
        assertEquals(listOf("auto", "en", "tr", "de", "fr", "es"), KargaDictationCopy.LANGUAGES.map { it.first })
        assertEquals("NL", KargaDictationCopy.languageName("nl"))
    }
}
