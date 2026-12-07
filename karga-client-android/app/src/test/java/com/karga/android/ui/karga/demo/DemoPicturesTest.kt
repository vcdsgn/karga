package com.karga.android.ui.karga.demo

import android.app.Application
import android.graphics.BitmapFactory
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The demo's pictures (Flow 36, task 9): two synthetic ones, drawn in the app, in the shapes the frames draw; and the
 * demo's relay, which fetches the chart every time and the bay every time but the first.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class DemoPicturesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `the two pictures are the shapes the frames draw - a wide chart and a tall bay - as PNG`() {
        for ((bytes, width, height) in listOf(Triple(DemoPictures.temperatures(), 760, 440), Triple(DemoPictures.bay(), 480, 768))) {
            assertArrayEquals("a PNG", byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()), bytes.copyOf(4))
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(width, bitmap.width)
            assertEquals(height, bitmap.height)
            // the same every time: what a retry fetches is what was claimed
            assertArrayEquals(bytes, if (width == 760) DemoPictures.temperatures() else DemoPictures.bay())
        }
    }

    @Test
    fun `the bay fails the first time it is fetched, as over a connection that dropped, and arrives after - the chart always arrives`() {
        var sheets = 0
        val relay = DemoMediaGateway { sheets++ }
        val chart = runBlocking { relay.claim(DemoContent.SESSION, DemoContent.TEMPERATURES_PNG) }
        assertEquals("image", chart.kind)
        assertEquals("image/png", chart.mime)
        assertEquals("drive-temperatures.png", chart.name)
        assertEquals("a claim's size is what the download brings", DemoPictures.temperatures().size.toLong(), chart.size)
        val bay = runBlocking { relay.claim(DemoContent.SESSION, DemoContent.BAY_PNG) }
        assertEquals("image/png", bay.mime)
        assertEquals("drive-bay.png", bay.name)
        assertEquals(DemoPictures.bay().size.toLong(), bay.size)

        val chartFile = temp.newFile("chart")
        runBlocking { relay.download(chart.mediaId, chartFile) {} }
        assertArrayEquals(DemoPictures.temperatures(), chartFile.readBytes())

        val bayFile = temp.newFile("bay")
        val dropped = assertThrows(IOException::class.java) { runBlocking { relay.download(bay.mediaId, bayFile) {} } }
        assertTrue("a transport failure, which the engine can retry: ${dropped.message}", dropped.message!!.contains("HTTP 502"))
        runBlocking { relay.download(bay.mediaId, bayFile) {} }
        assertArrayEquals(DemoPictures.bay(), bayFile.readBytes())
        assertEquals("no sheet for a picture: looking is free", 0, sheets)
    }

    @Test
    fun `the files still fetch nothing - a tap raises the sheet, and the card says so`() {
        var sheets = 0
        val relay = DemoMediaGateway { sheets++ }
        val pdf = runBlocking { relay.claim(DemoContent.SESSION, DemoContent.REPORT_PDF) }
        val refused = assertThrows(com.karga.android.domain.MediaDelivery.RouteMissingException::class.java) {
            runBlocking { relay.download(pdf.mediaId, temp.newFile("pdf")) {} }
        }
        assertEquals(KargaDemoCopy.NOT_AVAILABLE, refused.message)
        assertEquals(1, sheets)
        assertThrows(com.karga.android.domain.MediaDelivery.TerminalException::class.java) {
            runBlocking { relay.claim(DemoContent.SESSION, "/home/user/karga/anything-else.png") }
        }
    }
}
