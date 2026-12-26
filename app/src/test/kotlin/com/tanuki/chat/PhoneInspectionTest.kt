package com.tanuki.chat

import com.tanuki.runtime.BackendDecision
import com.tanuki.runtime.BackendProbe
import com.tanuki.runtime.RuntimePicker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneInspectionTest {
    private val option = BackendProbe("fixture", true, null, privileged = false)
    private val picker = RuntimePicker(listOf(option), null, BackendDecision("fixture", null, false, false))

    @Test fun requiresAnAvailableUnprivilegedAndUnoccupiedBackend() {
        assertTrue(picker.canInspectPhone("fixture"))
        assertFalse(picker.copy(inUse = true).canInspectPhone("fixture"))
        assertFalse(picker.copy(options = listOf(option.copy(privileged = true))).canInspectPhone("fixture"))
        assertFalse(picker.copy(options = listOf(option.copy(available = false))).canInspectPhone("fixture"))
    }

    @Test fun anOlderPageCannotRequestAnInspectionAfterTheSelectionChanges() {
        assertFalse(picker.canInspectPhone(null))
        assertFalse(picker.canInspectPhone("other"))
        assertFalse(picker.copy(requested = "other").canInspectPhone("fixture"))
        assertFalse(picker.copy(options = emptyList()).canInspectPhone("fixture"))
    }
}
