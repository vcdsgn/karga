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
            KargaRefusalNotice("The server didn’t recognise this phone", "Its key couldn’t be verified. Start again with a fresh code."),
            kargaRefusalNotice(Refusal.SignatureRejected),
        )
        assertEquals(
            KargaRefusalNotice("That code no longer works", "Run karga pair on your server and scan the new one."),
            kargaRefusalNotice(Refusal.NoSession),
        )
        assertEquals(
            KargaRefusalNotice("The server said no", "Run karga pair there for a new code, then try again."),
            kargaRefusalNotice(Refusal.BadRequest),
        )
        assertEquals(
            KargaRefusalNotice("Too many attempts", "Give it a minute, then pair again."),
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
            ScanCopy("The camera isn’t showing anything", "Paste the pairing code instead, or close the scanner.", "Paste pairing code"),
            scanCopy(CameraFeed.NO_FEED),
        )
    }

    @Test
    fun `the blocked camera copy is the approved F01 10 text`() {
        assertEquals("The camera is off for Karga", KargaCameraBlockedCopy.TITLE)
        assertEquals("Scan again", KargaCameraBlockedCopy.SCAN_AGAIN)
        assertEquals("Paste a link instead", KargaCameraBlockedCopy.PASTE)
    }
}
