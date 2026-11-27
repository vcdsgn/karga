package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Capabilities rows' detail lines (Figma F23, todo #136). */
class CapabilityRowsTest {

    @Test
    fun `a toolset says how many tools it has`() {
        assertEquals("1 tool", toolsetDetail(1))
        assertEquals("12 tools", toolsetDetail(12))
    }

    @Test
    fun `an MCP server reads its state, with a disabled server first`() {
        assertEquals("Connected", mcpStatusLine(connected = true, needsAuth = false, disabled = false))
        assertEquals("Needs sign-in", mcpStatusLine(connected = false, needsAuth = true, disabled = false))
        assertEquals("Disabled", mcpStatusLine(connected = true, needsAuth = true, disabled = true))
        assertEquals("Not connected", mcpStatusLine(connected = false, needsAuth = false, disabled = false))
    }
}
