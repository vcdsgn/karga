package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.R
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.SkillGroup
import com.karga.android.ui.chat.SkillState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A Capabilities tab that could not be read never looks like an empty one, and an empty one is not a blank page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class CapabilityBlanksTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun screen(tab: Int, failed: Set<Int> = emptySet(), onRetry: () -> Unit = {}) = compose.setContent {
        KargaCapabilitiesScreen(emptyList(), emptyList(), emptyList(), null, tab, onTab = {}, onBack = {}, failedTabs = failed, onRetry = onRetry)
    }

    @Test
    fun `a tab that got no answer says so and reads again`() {
        var retries = 0
        screen(0, failed = setOf(0)) { retries++ }
        compose.onNodeWithText(KargaCapabilityCopy.NO_SKILLS).assertDoesNotExist()
        compose.onNodeWithText("Couldn’t load the skills").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
    }

    @Test
    fun `no skills is said, with what would fill the page`() {
        screen(0, failed = setOf(2))
        compose.onNodeWithText("No skills yet").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun `no MCP servers is said`() {
        screen(2)
        compose.onNodeWithText("No MCP servers").assertIsDisplayed()
    }

    @Test
    fun `karga-core's list gives each skill its reason and its switch, and an older one only names`() {
        val groups = knownSkillGroups("""{"skills":[{"name":"zeta","category":"work","description":"Last.","enabled":false},{"name":"alpha","category":"work","description":"","enabled":true},{"name":"loose","category":""}]}""")!!
        assertEquals(listOf("Other" to listOf("loose"), "work" to listOf("alpha", "zeta")), groups.map { it.category to it.names })
        assertEquals(SkillState("Last.", enabled = false), groups[1].known["zeta"])
        assertEquals(true, groups.switched("zeta", true)[1].known.getValue("zeta").enabled)
        assertEquals("another skill stays", true, groups.switched("zeta", true)[1].known.getValue("alpha").enabled)

        val asked = mutableListOf<Pair<String, Boolean>>()
        compose.setContent {
            KargaCapabilitiesScreen(groups + SkillGroup("zz", listOf("old")), emptyList(), emptyList(), null, 0, onTab = {}, onBack = {}, onSkill = { name, on -> asked += name to on })
        }
        compose.onNodeWithText("Last.").assertIsDisplayed()
        compose.onNodeWithText("zeta").performClick()
        compose.onNodeWithText("old").assertHasNoClickAction()
        assertEquals(listOf("zeta" to true), asked)
    }

    @Test
    fun `a toolset wears its tools' glyph`() {
        assertEquals(toolLookOf("terminal").icon, toolsetGlyph("terminal"))
        assertEquals(toolLookOf("delegate_task").icon, toolsetGlyph("delegation"))
        assertEquals(R.drawable.karga_tool_other, toolsetGlyph("something-new"))
    }
}
