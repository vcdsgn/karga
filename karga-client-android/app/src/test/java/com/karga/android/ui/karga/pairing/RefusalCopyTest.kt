package com.karga.android.ui.karga.pairing

import com.karga.android.pairing.Refusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Copy pins for F04.06–F04.09 (refusal notices), F01.08–F01.10 (scanner feed and blocked camera).
 * The strings are the approved Figma copy, including the curly apostrophes in F04.06.
 */
class RefusalCopyTest {

    @Test
    fun `each refusal reads as its frame`() {
        assertEquals(
            KargaRefusalNotice("Phone key not verified", "The server couldn\u2019t verify this phone\u2019s key. Start again with a fresh code."),
            kargaRefusalNotice(Refusal.SignatureRejected),
        )
        assertEquals(
            KargaRefusalNotice("Code is no longer active", "Run karga pair on your server, then scan the new code."),
            kargaRefusalNotice(Refusal.NoSession),
        )
        assertEquals(
            KargaRefusalNotice("Pairing request refused", "Get a new pairing code from the server for this phone."),
            kargaRefusalNotice(Refusal.BadRequest),
        )
        assertEquals(
            KargaRefusalNotice("Too many attempts", "Wait before trying to pair again."),
            kargaRefusalNotice(Refusal.RateLimited),
        )
    }

    @Test
    fun `expired codes and an already-paired phone have their own screens, not a refusal notice`() {
        assertNull(kargaRefusalNotice(Refusal.Expired))
        assertNull(kargaRefusalNotice(Refusal.AlreadyPaired))
    }

    @Test
    fun `the scanner copy follows the feed state`() {
        assertEquals(
            ScanCopy("Scan the code from karga pair", "Codes expire after 5 minutes", "Paste a pairing link instead"),
            scanCopy(CameraFeed.LIVE),
        )
        assertEquals(
            ScanCopy("Starting camera\u2026", "Keep the code in view.", "Paste pairing code"),
            scanCopy(CameraFeed.STARTING),
        )
        assertEquals(
            ScanCopy("No camera feed", "Paste the pairing code instead, or close the scanner.", "Paste pairing code"),
            scanCopy(CameraFeed.NO_FEED),
        )
    }

    @Test
    fun `the blocked camera copy is the approved F01 10 text`() {
        assertEquals("Camera access is off", KargaCameraBlockedCopy.TITLE)
        assertEquals("Scan again", KargaCameraBlockedCopy.SCAN_AGAIN)
        assertEquals("Paste a link instead", KargaCameraBlockedCopy.PASTE)
    }
}
