package com.karga.android.ui.chat

import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F19.05 (issue #4): Hermes keeps the pictures of a message in the transcript row as text plumbing, and the reopened
 * chat used to show that plumbing as what V typed. The row now shows his words and the pictures.
 */
class TranscriptPicturesTest {

    private val path = "/home/user/.hermes/native-inputs/0a1b/IMG_0004.jpg"

    @Test
    fun `a row with no plumbing is returned as it is`() {
        val typed = "Describe the picture.\n\n- a list\n- with a [bracket] line"
        assertEquals(RowPrompt(typed, emptyList()), promptWithoutPictures(typed))
    }

    @Test
    fun `the server's path and marker are not shown, only the typed words are`() {
        val row = promptWithoutPictures("Describe the picture.\n\n[Image attached at: $path]\n[screenshot]")
        assertEquals("Describe the picture.", row.text)
        assertEquals(listOf(PictureRef("IMG_0004.jpg")), row.pictures)
    }

    @Test
    fun `a picture sent with nothing typed shows no caption of Hermes'`() {
        val row = promptWithoutPictures("What do you see in this image?\n\n[Image attached at: $path]\n[screenshot detail=low]")
        assertEquals("", row.text)
        assertEquals(listOf(PictureRef("IMG_0004.jpg")), row.pictures)
    }

    @Test
    fun `several pictures keep their order and take their names from the hints`() {
        val row = promptWithoutPictures(
            "Compare these\n\n[Image attached at: /p/a.png]\n[Image attached: https://x.test/files/b.jpg]\n[screenshot]\n[screenshot]",
        )
        assertEquals("Compare these", row.text)
        assertEquals(listOf("a.png", "b.jpg"), row.pictures.map { it.name })
    }

    @Test
    fun `a marker with no hint is still a picture, with no name`() {
        val row = promptWithoutPictures("[screenshot]")
        assertEquals(RowPrompt("", listOf(PictureRef(null))), row)
    }

    @Test
    fun `a pill never claims a picture the phone has not kept`() {
        val kept = listOf(SentPicture("IMG_0004.jpg", "2.4 MB", byteArrayOf(1)))
        val pills = sentAttachments(kept, listOf(PictureRef("IMG_0004.jpg"), PictureRef("IMG_0005.jpg"), PictureRef(null)))
        assertEquals(listOf("IMG_0004.jpg", "IMG_0005.jpg", "Photo"), pills.map { it.name })
        assertEquals(listOf("2.4 MB", "", ""), pills.map { it.size })
        assertEquals(listOf(true, false, false), pills.map { it.preview != null })
        assertTrue(pills.all { it.kind == KargaAttachKind.Image && it.state == KargaAttachState.Ready })
        assertTrue(sentAttachments(kept, emptyList()).isEmpty())
    }
}
