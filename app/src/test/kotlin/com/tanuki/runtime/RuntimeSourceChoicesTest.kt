package com.tanuki.runtime

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RuntimeSourceChoicesTest {
    private val ubuntu = RuntimeComponent.UBUNTU
    private val node = RuntimeComponent.NODE
    private var saved: String? = null
    private var writes = 0
    private fun reopen() = RuntimeSourceChoices({ saved }, { saved = it; writes++ })

    @Test fun aVerifiedFallbackIsForThisAttemptOnlyWhenTheFirstMirrorIsPinned() {
        for (component in RuntimeComponent.entries) {
            val store = reopen()
            store.select(component, "tuna")
            val initial = store.choice(component)
            val before = writes
            val remembered = store.remember(component, "huawei", initial.mode)
            assertEquals("manual", reopen().choice(component).mode)
            assertEquals("tuna", reopen().choice(component).id)
            assertEquals(before, writes)
            assertFalse(remembered)
        }
    }

    @Test fun autoRemembersItsVerifiedSourceWithoutOverwritingTheOtherComponent() {
        val store = reopen()
        store.select(node, "official")
        val initial = store.choice(ubuntu)
        assertEquals("auto", initial.mode)
        assertTrue(store.remember(ubuntu, "huawei", initial.mode))
        assertEquals("huawei", reopen().choice(ubuntu).id)
        assertEquals("auto", reopen().choice(ubuntu).mode)
        assertEquals("official", reopen().choice(node).id)
        assertEquals("manual", reopen().choice(node).mode)
        assertEquals("huawei", JSONObject(saved!!).getJSONObject("UBUNTU").getString("id"))
    }

    @Test fun lateFinishesCannotOverrideNewManualChoicesOrCarryThemBackToAuto() {
        val store = reopen()
        val automatic = store.choice(node)
        store.select(node, "tuna")
        val staleAuto = store.remember(node, "official", automatic.mode)
        val manual = store.choice(node)
        assertEquals("tuna", manual.id)
        assertFalse(staleAuto)
        store.select(node, "auto")
        val staleManual = store.remember(node, "huawei", manual.mode)
        assertEquals("tuna", reopen().choice(node).id)
        assertFalse(staleManual)
        assertTrue(store.remember(node, "npmmirror", store.choice(node).mode))
        assertEquals("npmmirror", reopen().choice(node).id)
        assertEquals("auto", reopen().choice(node).mode)
    }
}
