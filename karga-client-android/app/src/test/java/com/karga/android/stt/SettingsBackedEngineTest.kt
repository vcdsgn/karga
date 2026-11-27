package com.karga.android.stt

import com.karga.android.net.SttSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B0: engine selection never silently stubs. Unconfigured → not ready and
 * an immediate error (the controller blocks begin() earlier; this is the
 * backstop). `StubEngine` is tests-only and never selected here.
 */
class SettingsBackedEngineTest {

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
}
