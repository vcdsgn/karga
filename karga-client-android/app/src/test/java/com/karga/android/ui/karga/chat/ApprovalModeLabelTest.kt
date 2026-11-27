package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Approvals row's value in Settings (Figma F24, todo #122). */
class ApprovalModeLabelTest {

    @Test
    fun `the three Hermes modes have their labels`() {
        assertEquals("Manual", approvalModeLabel("manual"))
        assertEquals("Smart", approvalModeLabel("smart"))
        assertEquals("Off", approvalModeLabel("off"))
    }

    @Test
    fun `Hermes reads an off setting as false`() {
        assertEquals("Off", approvalModeLabel("false"))
        assertEquals("Off", approvalModeLabel(" FALSE "))
    }

    @Test
    fun `a missing or empty value gives no label`() {
        assertNull(approvalModeLabel(null))
        assertNull(approvalModeLabel(""))
    }

    @Test
    fun `an unknown value is shown as it was read`() {
        assertEquals("auto", approvalModeLabel(" auto "))
    }
}
