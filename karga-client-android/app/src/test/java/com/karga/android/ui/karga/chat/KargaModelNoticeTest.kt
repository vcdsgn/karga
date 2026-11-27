package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the model menu says in place of its list: while it loads, when it cannot load, or when the server lists none. */
class KargaModelNoticeTest {

    @Test
    fun `a loaded list shows no notice`() {
        assertNull(modelsNoticeFor(loading = false, failed = false, count = 12))
    }

    @Test
    fun `a list still loading says so`() {
        assertEquals(KargaModelCopy.MODELS_LOADING, modelsNoticeFor(loading = true, failed = false, count = 0))
    }

    @Test
    fun `a failed load says it failed, not that there are no models`() {
        assertEquals(KargaModelCopy.MODELS_FAILED, modelsNoticeFor(loading = false, failed = true, count = 0))
    }

    @Test
    fun `a loaded empty list says the server lists no models`() {
        assertEquals(KargaModelCopy.MODELS_NONE, modelsNoticeFor(loading = false, failed = false, count = 0))
    }
}
