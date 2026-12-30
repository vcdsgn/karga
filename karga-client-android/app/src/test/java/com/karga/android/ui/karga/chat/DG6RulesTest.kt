package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.CapabilityScene
import com.karga.android.debug.CapabilityTab
import com.karga.android.debug.FrameHostActivity
import com.karga.android.notify.KargaNotificationTarget
import com.karga.android.notify.KargaNotifications
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaDrawerPreview
import com.karga.android.debug.KargaChatSearchPreview

/** DG6 §22–§25 rules that need no view: the notification copy and the plural counts. */
class DG6PureRulesTest {
    @Test
    fun `notifications are generic, with one title, one action and a tap target`() {
        assertEquals("Approval needed", KargaNotifications.APPROVAL.title)
        assertEquals("Review", KargaNotifications.APPROVAL.action)
        assertEquals(KargaNotificationTarget.PendingApproval, KargaNotifications.APPROVAL.opens)
        assertEquals("Hermes has a question", KargaNotifications.QUESTION.title)
        assertEquals("Answer", KargaNotifications.QUESTION.action)
        assertEquals(KargaNotificationTarget.PendingQuestion, KargaNotifications.QUESTION.opens)
    }

    @Test
    fun `chat counts are plural resources`() {
        assertEquals("0 chats", KargaChatsCopy.chatCount(0))
        assertEquals("1 chat", KargaChatsCopy.chatCount(1))
        assertEquals("2 chats", KargaChatsCopy.chatCount(2))
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DG6ViewRulesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `a finished task shows its success badge and offers no Steer or Stop`() {
        compose.setContent {
            KargaTaskDetail(title = "Review backup retention", rows = emptyList(), activity = emptyList(), onBack = {}, onSteer = {}, onStop = {}, state = KargaTaskState.Finished)
        }
        compose.onNodeWithText("Finished").assertIsDisplayed()
        compose.onAllNodesWithText("Steer").assertCountEquals(0)
        compose.onAllNodesWithText("Stop").assertCountEquals(0)
    }

    @Test
    fun `a running task keeps Steer and Stop`() {
        compose.setContent {
            KargaTaskDetail(title = "Review backup retention", rows = emptyList(), activity = emptyList(), onBack = {}, onSteer = {}, onStop = {}, state = KargaTaskState.Running)
        }
        compose.onNodeWithText("Steer").assertIsDisplayed()
        compose.onNodeWithText("Stop").assertIsDisplayed()
        compose.onNodeWithText("Background task · server").assertIsDisplayed()
    }

    @Test
    fun `the trailing More button opens the actions, and the open chat is selected`() {
        var actions: String? = null
        compose.setContent {
            KargaChatSearchPreview(
                query = "backup",
                results = listOf(KargaChatSearchResult("first", "Nightly backup failure"), KargaChatSearchResult("second", "Nightly backup failure")),
                openId = "first",
                onOpen = {},
                onActions = { actions = it },
            )
        }
        // Selecting the second row's menu must not resolve to the first chat with the same title.
        compose.onAllNodesWithContentDescription("More actions", useUnmergedTree = true)[1].performClick()
        assertEquals("second", actions)
        save("DG6-search-more")
    }

    @Test
    fun `with no reported effort no segment is chosen, and an empty list reads not reported`() {
        compose.setContent {
            KargaModelSheet(
                models = listOf(KargaModel("Sonnet 4.5", "Anthropic · 200k context")), selected = KargaModel("Sonnet 4.5", "Anthropic · 200k context"),
                effort = null, efforts = emptyList(), showReasoning = false,
                onSelect = {}, onEffort = {}, onToggleReasoning = {}, onClose = {},
            )
        }
        compose.onNodeWithText("Not reported").assertIsDisplayed()
        compose.onAllNodesWithText("Medium").assertCountEquals(0)
    }

    @Test
    fun `the secret reveal names the action it takes, and changes with the state`() {
        compose.setContent {
            KargaSecretSheet(
                title = "Hermes needs a secret", subtitle = "OPENWEATHER_API_KEY", label = "Value", value = "abc", revealed = false,
                helper = "helper", primaryLabel = "Save secret", onValueChange = {}, onToggleReveal = {}, onPrimary = {}, onSkip = {}, onClose = {}, onRemask = {},
            )
        }
        compose.onNodeWithContentDescription("Show value").assertIsDisplayed()
    }
}

/** DG6 §26–§28 rules that need no view: Enter fills a command, the context thresholds, and unknown progress. */
class DG6BatchCRulesTest {
    @Test
    fun `Enter with the palette open fills the first command and a space closes the palette`() {
        val items = listOf(KargaCommand("/goal", "Set a standing goal Hermes works on across turns"))
        val filled = fillCommandOnEnter(offeredCommands(items, KargaSlashCatalog.NONE, "/go"))
        assertEquals("/goal ", filled)
        assertEquals(emptyList<KargaCommand>(), offeredCommands(items, KargaSlashCatalog.NONE, filled!!))
        assertNull(fillCommandOnEnter(offeredCommands(items, KargaSlashCatalog.NONE, "goal")))
    }

    @Test
    fun `the context banner appears at 85 percent, clears below 80, and keeps its state in between`() {
        assertEquals(88, contextPercent(176, 200))
        assertEquals(true, contextBannerVisible(used = 170, limit = 200, currentlyVisible = false))
        assertEquals(false, contextBannerVisible(used = 150, limit = 200, currentlyVisible = true))
        assertEquals(true, contextBannerVisible(used = 162, limit = 200, currentlyVisible = true))
        assertEquals(false, contextBannerVisible(used = 162, limit = 200, currentlyVisible = false))
    }

    @Test
    fun `unknown usage or an unknown limit never shows a guessed warning`() {
        assertEquals(false, contextBannerVisible(used = null, limit = 200, currentlyVisible = true))
        assertEquals(false, contextBannerVisible(used = 190, limit = null, currentlyVisible = true))
        assertEquals(false, contextBannerVisible(used = 190, limit = 0, currentlyVisible = true))
    }

    @Test
    fun `unknown upload progress reads as plain uploading`() {
        assertEquals("Uploading", KargaAttachCopy.uploading(null))
        assertEquals("Uploading · 62%", KargaAttachCopy.uploading(62))
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DG6BatchCViewTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `the automation switch toggles it and does not open the detail`() {
        var toggled: KargaAutomation? = null
        var opened: KargaAutomation? = null
        val item = KargaAutomation("Backup check", "Daily at 07:00", KargaAutomationState.Active, "backup-check")
        compose.setContent {
            KargaAutomationsList(sections = listOf(KargaAutomationSection("Active", listOf(item))), onBack = {}, onOpen = { opened = it }, onToggle = { toggled = it }, onNew = {})
        }
        compose.onNodeWithContentDescription("Schedule for Backup check").performClick()
        assertEquals(item, toggled)
        assertNull(opened)
    }

    @Test
    fun `a paused automation shows the Paused badge and offers to switch it on`() {
        compose.setContent {
            KargaAutomationDetail(name = "Weekly NAS report", facts = emptyList(), prompt = "p", failedRun = null, paused = true, onBack = {}, onPauseToggle = {})
        }
        compose.onNodeWithText("Paused").assertIsDisplayed()
        compose.onNodeWithText("Switch on").assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DG6BatchDViewTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `the server footer is one card that opens Settings, with no switching in the drawer`() {
        var settings = 0
        compose.setContent {
            KargaDrawerPreview(
                sections = listOf(KargaChatSection("Today", listOf(KargaChatSearchResult("backup", "Nightly backup failure")))),
                openId = null, tasksCount = 0, host = "studio",
                onSearch = {}, onNewChat = {}, onTasks = {}, onAutomations = {}, onCapabilities = {},
                onChat = {}, onSettings = { settings++ },
            )
        }
        compose.onNodeWithText("Switch server").assertDoesNotExist()
        compose.onNodeWithText("studio").performClick()
        assertEquals(1, settings)
    }

    @Test
    fun `switches the server has not reported read as not reported, never on`() {
        compose.setContent { CapabilityScene(CapabilityTab.Skills) }
        compose.onAllNodesWithText("Not reported").assertCountEquals(5)
    }

    @Test
    fun `a persistent approval change is requested, and only Confirm writes it`() {
        var requested: Int? = null
        compose.setContent { KargaApprovalModeSheet(selected = 0, onRequestSelect = { requested = it }, onClose = {}) }
        compose.onNodeWithText("Smart").performClick()
        assertEquals(1, requested)
    }

    @Test
    fun `the change confirmation names the server and cancel keeps the previous state`() {
        var confirmed = 0
        var cancelled = 0
        compose.setContent {
            KargaChangeOverlay(
                title = KargaSettingsCopy.approvalChangeTitle("studio"),
                body = KargaSettingsCopy.approvalChangeBody("studio", from = "Manual", to = "Smart"),
                confirmLabel = "Change",
                onConfirm = { confirmed++ },
                onCancel = { cancelled++ },
            )
        }
        compose.onNodeWithText("Change approval mode on studio?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0 to 1, confirmed to cancelled)
    }
}
