package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B0: pure store semantics — the pairing screen's blank STT fields must
 * never wipe a fetched config; non-blank fields are the manual override.
 * (The DataStore-backed paths are exercised on-device; these cover the
 * merge rules that guard them.)
 */
class ConnectionConfigStoreTest {

    @Test
    fun `blank pairing fields keep stored stt values`() {
        val merged = ConnectionConfigStore.mergeManualStt(
            storedBaseUrl = "http://100.64.0.25:8905",
            storedToken = "server-token",
            fieldBaseUrl = "",
            fieldToken = "",
        )
        assertEquals("http://100.64.0.25:8905" to "server-token", merged)
    }

    @Test
    fun `non-blank pairing fields override stored values`() {
        val merged = ConnectionConfigStore.mergeManualStt(
            storedBaseUrl = "http://100.64.0.25:8905",
            storedToken = "server-token",
            fieldBaseUrl = "http://100.64.0.25:8906",
            fieldToken = "manual-token",
        )
        assertEquals("http://100.64.0.25:8906" to "manual-token", merged)
    }

    @Test
    fun `override normalizes a bare host and trims the token`() {
        val merged = ConnectionConfigStore.mergeManualStt(
            storedBaseUrl = null,
            storedToken = null,
            fieldBaseUrl = " 100.64.0.25:8905 ",
            fieldToken = " manual-token ",
        )
        assertEquals("http://100.64.0.25:8905" to "manual-token", merged)
    }

    @Test
    fun `blank fields with nothing stored stay empty`() {
        val merged = ConnectionConfigStore.mergeManualStt(null, null, "", "")
        assertEquals("" to "", merged)
    }

    @Test
    fun `stt settings enabled only with both base and token`() {
        assertFalse(SttSettings().isEnabled)
        assertFalse(SttSettings(baseUrl = "http://x:1").isEnabled)
        assertFalse(SttSettings(token = "t").isEnabled)
        assertTrue(SttSettings(baseUrl = "http://x:1", token = "t").isEnabled)
    }

    @Test
    fun `a server's notification answer belongs to that server only`() {
        assertTrue(ConnectionConfigStore.keepsNotifications("100.64.0.9", 8904, "100.64.0.9", 8904))
        assertFalse("another port is another server", ConnectionConfigStore.keepsNotifications("100.64.0.9", 8904, "100.64.0.9", 8905))
        assertFalse("another host is another server", ConnectionConfigStore.keepsNotifications("100.64.0.9", 8904, "100.64.0.10", 8904))
        assertFalse("nothing stored", ConnectionConfigStore.keepsNotifications(null, null, "100.64.0.9", 8904))
    }
}
