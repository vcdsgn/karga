package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** K44: `GET /v1/notifications` bodies, in the server's own spelling. */
class ServerNotificationsTest {

    private val settings =
        """{"project_id":"karga-1234","sender_id":"1234567890","application_id":"1:1234567890:android:abc123","api_key":"AIza-test-key"}"""

    @Test
    fun `off carries no instant and cannot wake this phone`() {
        val view = ServerNotifications.parse("""{"mode":"off","interval_minutes":15,"instant":null}""")
        assertEquals(ServerNotificationMode.OFF, view.mode)
        assertNull(view.instant)
        assertFalse(view.instantReady)
    }

    @Test
    fun `time-based keeps the server's interval`() {
        val view = ServerNotifications.parse("""{"mode":"time","interval_minutes":60,"instant":null}""")
        assertEquals(ServerNotificationMode.TIME, view.mode)
        assertEquals(60, view.intervalMinutes)
        assertFalse(view.instantReady)
    }

    @Test
    fun `instant that is ready carries the client settings and can wake this phone`() {
        val view = ServerNotifications.parse(
            """{"mode":"instant","interval_minutes":15,"instant":{"status":"ready","project_id":"karga-1234","registered":true,"firebase":$settings}}""",
        )
        assertTrue(view.instantReady)
        assertEquals("1:1234567890:android:abc123", view.instant!!.firebase!!.applicationId)
        assertTrue(view.instant!!.registered)
    }

    @Test
    fun `instant that is not ready carries the server's status and no settings`() {
        for (status in listOf("key_missing", "unverified", "key_rejected", "messaging_disabled", "app_not_registered")) {
            val view = ServerNotifications.parse(
                """{"mode":"instant","interval_minutes":15,"instant":{"status":"$status","project_id":"karga-1234","registered":false,"firebase":null}}""",
            )
            assertEquals(status, InstantStatus.fromWire(status), view.instant!!.status)
            assertFalse(status, view.instantReady)
            assertNull(status, view.instant!!.firebase)
        }
    }

    @Test
    fun `instant that is ready without its settings cannot wake this phone`() {
        // The server answers this when its client record cannot be read: well formed,
        // and the row reads Needs attention rather than keeping an older answer.
        val view = ServerNotifications.parse(
            """{"mode":"instant","interval_minutes":15,"instant":{"status":"ready","project_id":"karga-1234","registered":true,"firebase":null}}""",
        )
        assertEquals(InstantStatus.READY, view.instant!!.status)
        assertNull(view.instant!!.firebase)
        assertFalse(view.instantReady)
    }

    @Test
    fun `what is not understood is refused, never guessed`() {
        for (body in listOf(
            "{}",
            "not json",
            """{"mode":"sometimes","interval_minutes":15,"instant":null}""",
            """{"mode":"time","instant":null}""",
            """{"mode":"time","interval_minutes":0,"instant":null}""",
            """{"mode":"instant","interval_minutes":15,"instant":null}""",
            """{"mode":"instant","interval_minutes":15,"instant":{"status":"fine","project_id":"karga-1234","registered":true,"firebase":null}}""",
            """{"mode":"instant","interval_minutes":15,"instant":{"status":"ready","project_id":"karga-1234","registered":true,"firebase":{"project_id":"karga-1234"}}}""",
        )) {
            try {
                ServerNotifications.parse(body)
                fail("expected IOException for $body")
            } catch (expected: IOException) {
                // the caller keeps what it had
            }
        }
    }

    @Test
    fun `what the store keeps reads back unchanged`() {
        val view = ServerNotifications.parse(
            """{"mode":"instant","interval_minutes":30,"instant":{"status":"ready","project_id":"karga-1234","registered":false,"firebase":$settings}}""",
        )
        assertEquals(view, ServerNotifications.fromStored(view.toJson()))
        val time = ServerNotifications(ServerNotificationMode.TIME, 15)
        assertEquals(time, ServerNotifications.fromStored(time.toJson()))
        assertNull(ServerNotifications.fromStored(null))
        assertNull(ServerNotifications.fromStored(""))
        assertNull(ServerNotifications.fromStored("{oops"))
    }
}
