package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.SkillGroup
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Skills tab's groups (Figma F23, todo #132): categories and names in order, empty categories left out. */
class SkillGroupsTest {

    @Test
    fun `categories and names come in name order and empty categories are left out`() {
        val groups = skillGroupsOf(
            mapOf(
                "productivity" to listOf("notion", "calendar"),
                "devops" to listOf("restic-backups"),
                "empty" to emptyList(),
            ),
        )
        assertEquals(
            listOf(
                SkillGroup("devops", listOf("restic-backups")),
                SkillGroup("productivity", listOf("calendar", "notion")),
            ),
            groups,
        )
    }

    @Test
    fun `no categories give no groups`() {
        assertEquals(emptyList<SkillGroup>(), skillGroupsOf(emptyMap()))
    }
}
