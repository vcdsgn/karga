package com.karga.android.stt

import com.karga.android.net.SttSettings
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * B0: engine selection never silently stubs. Unconfigured → not ready and
 * an immediate error (the controller blocks begin() earlier; this is the
 * backstop). `StubEngine` is tests-only and never selected here.
 *
 * K75: the locale hint is sent under Auto and only then (the second block).
 */
class SettingsBackedEngineTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun `unconfigured settings report not ready`() {
        val engine = SettingsBackedEngine { SttSettings() }
        assertFalse(engine.isReady())
    }

    @Test
    fun `configured settings report ready`() {
        val engine = SettingsBackedEngine {
            SttSettings(baseUrl = "http://100.64.0.25:8905", token = "t")
        }
        assertTrue(engine.isReady())
    }

    @Test
    fun `forced start while unconfigured immediately errors`() = runTest {
        val engine = SettingsBackedEngine { SttSettings() }
        val result = engine.start().results.first()
        assertTrue("must be an Error, never a silent stub", result is SttResult.Error)
        assertEquals(STT_NOT_CONFIGURED_MESSAGE, (result as SttResult.Error).message)
    }

    // ---- K75: the locale hint -------------------------------------------------------------------

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    /** A configured engine's settings for [language]; the fake server is given its answer up front. */
    private fun configured(language: String): SttSettings {
        server.enqueue(MockResponse().setBody("{\"final\":\"done\"}\n"))
        return SttSettings(baseUrl = server.url("/").toString().trimEnd('/'), token = "t", language = language)
    }

    /**
     * One take through [engine]: fed, stopped, its `final` awaited, then what the server recorded.
     * Every wait is bounded: a take that never arrives fails here instead of hanging the build.
     */
    private fun recordedTake(engine: SttEngine): okhttp3.mockwebserver.RecordedRequest {
        val session = engine.startTake("take")
        val seen = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { seen.add(it) } }
        session.feed(ByteArray(640))
        session.stop()
        val deadline = System.currentTimeMillis() + 8_000
        while (seen.none { it is SttResult.Final || it is SttResult.Error } && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals("the take is answered", SttResult.Final("done"), seen.lastOrNull())
        session.cancel()
        return server.takeRequest(2, TimeUnit.SECONDS) ?: throw AssertionError("the take never reached the server")
    }

    @Test
    fun `under auto the phone's locale rides every take as the hint`() {
        val asked = AtomicInteger()
        val engine = SettingsBackedEngine(languageHint = { asked.incrementAndGet(); "de" }) { configured(SttSettings.LANGUAGE_AUTO) }
        repeat(2) {
            val recorded = recordedTake(engine)
            assertEquals("auto", recorded.getHeader(HttpSttEngine.LANGUAGE_HEADER))
            assertEquals("de", recorded.getHeader(HttpSttEngine.LANGUAGE_HINT_HEADER))
        }
        assertEquals("the locale is read per take, not captured once", 2, asked.get())
    }

    @Test
    fun `a fixed language sends no hint however the phone is set`() {
        val engine = SettingsBackedEngine(languageHint = { "de" }) { configured("tr") }
        val recorded = recordedTake(engine)
        assertEquals("tr", recorded.getHeader(HttpSttEngine.LANGUAGE_HEADER))
        assertNull("a fixed language needs no hint", recorded.getHeader(HttpSttEngine.LANGUAGE_HINT_HEADER))
    }

    @Test
    fun `no locale to hint with means no header`() {
        val engine = SettingsBackedEngine(languageHint = { null }) { configured(SttSettings.LANGUAGE_AUTO) }
        val recorded = recordedTake(engine)
        assertEquals("auto", recorded.getHeader(HttpSttEngine.LANGUAGE_HEADER))
        assertNull(recorded.getHeader(HttpSttEngine.LANGUAGE_HINT_HEADER))
    }

    @Test
    fun `the locale becomes a whisper language code`() {
        assertEquals("de", systemLanguageHint(Locale.GERMANY))
        assertEquals("en", systemLanguageHint(Locale.US))
        assertEquals("en", systemLanguageHint(Locale.forLanguageTag("en-GB")))
        assertEquals("tr", systemLanguageHint(Locale.forLanguageTag("tr-TR")))
        assertEquals("zh", systemLanguageHint(Locale.TRADITIONAL_CHINESE))
        assertEquals("yue", systemLanguageHint(Locale.forLanguageTag("yue-Hant-HK")))
        // the three ISO codes Java still reports the old way are the ones Whisper knows
        assertEquals("he", systemLanguageHint(Locale.forLanguageTag("iw-IL")))
        assertEquals("id", systemLanguageHint(Locale.forLanguageTag("in-ID")))
        assertEquals("yi", systemLanguageHint(Locale.forLanguageTag("ji")))
        // nothing useful: no language, or undetermined
        assertNull(systemLanguageHint(Locale.ROOT))
        assertNull(systemLanguageHint(Locale.forLanguageTag("und")))
    }
}
