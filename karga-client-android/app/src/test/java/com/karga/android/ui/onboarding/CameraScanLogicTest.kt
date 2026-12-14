package com.karga.android.ui.onboarding

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Camera page (Figma 4:144): spec parity with the frame, the back arrow
 * copied verbatim (the A30 icon bug was a converter eating path
 * separators), the embedded-preview layout, and the QR -> pairing handoff.
 */
class CameraScanLogicTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path")
    }

    @Test
    fun `spec matches Figma 4-144`() {
        assertEquals(412f, CameraSpec.FRAME_W, 0f)
        assertEquals(917f, CameraSpec.FRAME_H, 0f)
        assertEquals(0xFF0D0D0D, CameraSpec.BG)
        // black viewport rect: 364 x 513.826 at y=201.59, centered horizontally, r=24
        assertEquals(364f, CameraSpec.VIEWPORT_W, 0f)
        assertEquals(513.826f, CameraSpec.VIEWPORT_H, 0.0005f)
        assertEquals(201.59f, CameraSpec.VIEWPORT_Y, 0.0005f)
        assertEquals((CameraSpec.FRAME_W - CameraSpec.VIEWPORT_W) / 2f, CameraSpec.VIEWPORT_X, 0f)
        assertEquals(24f, CameraSpec.VIEWPORT_RADIUS, 0f)
        // back button: (24, 90), 44dp = 20dp icon + 2 x 12dp padding, white @ 4%
        assertEquals(24f, CameraSpec.BACK_X, 0f)
        assertEquals(90f, CameraSpec.BACK_Y, 0f)
        assertEquals(CameraSpec.BACK_ICON + 2 * 12f, CameraSpec.BACK_SIZE, 0f)
        assertEquals(0.04f, CameraSpec.BACK_FILL_ALPHA, 0f)
    }

    @Test
    fun `back arrow drawable carries the Figma path verbatim`() {
        val svgD = Regex("\\sd=\"([^\"]+)\"").find(moduleFile("brand/camera_back.svg").readText())!!.groupValues[1]
        val xml = moduleFile("src/main/res/drawable/ic_camera_back.xml").readText()
        val vectorD = Regex("android:pathData=\"([^\"]+)\"").find(xml)!!.groupValues[1]
        assertEquals("pathData must equal the SVG's d attribute character for character", svgD, vectorD)
        // Figma: 16.25x12.5 arrow at (1.875, 3.75) in a 20x20 box rotated 180deg
        assertTrue(xml.contains("android:rotation=\"180\""))
        assertTrue(xml.contains("android:translateX=\"1.875\"") && xml.contains("android:translateY=\"3.75\""))
        assertTrue(xml.contains("android:viewportWidth=\"20\"") && xml.contains("android:viewportHeight=\"20\""))
    }

    @Test
    fun `embedded preview is a texture-view centre-crop QR barcode view`() {
        val layout = moduleFile("src/main/res/layout/view_qr_scan.xml").readText()
        assertTrue(layout.contains("com.journeyapps.barcodescanner.BarcodeView"))
        assertTrue("TextureView so the rounded viewport clips it", layout.contains("zxing_use_texture_view=\"true\""))
        assertTrue("fills the viewport", layout.contains("zxing_preview_scaling_strategy=\"centerCrop\""))
    }

    @Test
    fun `a karga-pair v1 QR is classified valid and keeps its payload`() {
        val nonce = "a".repeat(43)
        val uri = "karga-pair://192.168.1.20:7777/fold/$nonce?v=1"
        val r = classifyQr(uri)
        assertTrue(r is QrScanResult.Valid)
        val p = (r as QrScanResult.Valid).payload
        assertEquals("192.168.1.20", p.host)
        assertEquals(7777, p.port)
        assertEquals("fold", p.deviceName)
        assertEquals(nonce, p.nonce)
    }

    @Test
    fun `a legacy vexline-pair QR is no longer accepted by the Karga app`() {
        assertEquals(QrScanResult.InvalidPairingCode, classifyQr("vexline-pair://192.168.1.20:7777/fold/bm9uY2U="))
    }

    @Test
    fun `foreign QR codes are not Karga's`() {
        for (text in listOf("https://example.com", "WIFI:T:WPA;S:x;P:y;;", "karga-pair://nohost", "", "karga-pair://h:0/n/x?v=1", "vexline-pair://h:8904/n/x")) {
            assertEquals("'$text'", QrScanResult.InvalidPairingCode, classifyQr(text))
        }
    }

    @Test
    fun `the continuous decoder is debounced - same code once, new code immediately`() {
        val gate = QrScanGate(cooldownMs = 2_000L)
        assertTrue(gate.accept("a", 0L))
        assertFalse("same code re-decoded next frame", gate.accept("a", 33L))
        assertFalse(gate.accept("a", 1_999L))
        assertTrue("different code goes straight through", gate.accept("b", 2_000L))
        assertTrue("same code after the cooldown", gate.accept("b", 4_001L))
    }
}
