package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.onNodeWithTag
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F05.03 (home, dictation off) and F06.06 (done, dictation on): copy, composer variants, callbacks, renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatFramesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val suggestions = listOf(
        KargaSuggestion("Check my server", "disk, services, backups"),
        KargaSuggestion("Summarize my inbox", "since yesterday"),
        KargaSuggestion("Continue the NAS plan", "from Tuesday"),
        KargaSuggestion("What runs tonight?", "scheduled automations"),
    )

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F05 03 home shows the greeting and a send-first composer`() {
        var picked: KargaSuggestion? = null
        compose.setContent {
            var draft by remember { mutableStateOf("") }
            KargaChatScreen(
                state = TypedChatState(draft = draft),
                model = "Sonnet 4.5",
                subtitle = "studio · karga",
                suggestions = suggestions,
                dictationOn = false,
                onDraftChange = { draft = it },
                onSend = {},
                onNewChat = {},
                onMenu = {},
                onModel = {},
                onSuggestion = { picked = it },
                onAttach = {},
                onDictate = {},
            )
        }
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertIsDisplayed()
        compose.onNodeWithText("Sonnet 4.5").assertIsDisplayed()
        compose.onNodeWithText("studio · karga").assertIsDisplayed()
        // F05.03 (221:28919): the mark and the greeting only; the starters are gone
        compose.onNodeWithText("Summarize my inbox").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Dictate").assertDoesNotExist()
        save("F05.03-chat-home")
    }

    @Test
    fun `F05 send is enabled once there is text, and sends`() {
        var sent = 0
        compose.setContent {
            var draft by remember { mutableStateOf("") }
            KargaChatScreen(
                state = TypedChatState(draft = draft),
                model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = suggestions, dictationOn = false,
                onDraftChange = { draft = it }, onSend = { sent++ }, onNewChat = {}, onMenu = {}, onModel = {},
                onSuggestion = {}, onAttach = {}, onDictate = {},
            )
        }
        compose.onNodeWithContentDescription("Ask anything").performTextInput("hello")
        compose.onNodeWithContentDescription("Send").performClick()
        assertEquals(1, sent)
    }

    @Test
    fun `F06 06 done shows the user turn, the prose answer and the dictation composer`() {
        var dictated = 0
        compose.setContent {
            KargaChatScreen(
                state = TypedChatState(
                    turns = listOf(
                        TypedChatTurn(
                            "Why did the nightly backup fail?",
                            "The backup stopped at 03:12: the disk was full. /var/backups is at 98% (38 GB free of 1.8 TB).\n\nSnapshots older than 30 days take 41 GB. Want me to prune them?",
                            TypedChatTurn.Status.Complete,
                        ),
                    ),
                ),
                model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = suggestions, dictationOn = true,
                onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = {},
                onSuggestion = {}, onAttach = {}, onDictate = { dictated++ },
            )
        }
        compose.onNodeWithText("Why did the nightly backup fail?").assertIsDisplayed()
        compose.onNodeWithText("Snapshots older than 30 days take 41 GB. Want me to prune them?").assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dictate").performClick()
        assertEquals(1, dictated)
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        save("F06.06-chat-done")
    }

    @Test
    fun `F06 07 an interrupted reply keeps its partial text, shows the banner, and Retry asks again`() {
        var retried = 0
        val partial = "The backup stopped at 03:12: the disk was full. /var/backups is at 98%"
        compose.setContent {
            KargaChatScreen(
                state = TypedChatState(
                    turns = listOf(TypedChatTurn("Why did the nightly backup fail?", partial, TypedChatTurn.Status.Interrupted)),
                ),
                model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = suggestions, dictationOn = true,
                onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {}, onModel = {},
                onSuggestion = {}, onAttach = {}, onDictate = {},
                onMessageAction = { action, _ -> if (action == KargaMessageAction.Retry) retried++ },
            )
        }
        compose.onNodeWithText("Why did the nightly backup fail?").assertIsDisplayed()
        compose.onNodeWithText(partial).assertIsDisplayed()
        compose.onNodeWithText("Reply interrupted. Your message is still here.").assertIsDisplayed()
        // a partial reply has no actions: they appear once the reply is complete
        compose.onNodeWithContentDescription("Copy").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retried)
        save("F06.07-reply-interrupted")
    }
}
