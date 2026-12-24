package com.tanuki.chat

import org.junit.Assert.*
import org.junit.Test

class WorkbenchLifetimeTest {
    @Test fun parentIsRemovedFirstAndReleaseWaitsForEveryView() {
        val events=mutableListOf<String>()
        val lifetime=WorkbenchLifetime { events.add("销毁") }
        val first=lifetime.acquire()
        val second=lifetime.acquire()
        lifetime.close()
        lifetime.close()
        assertTrue(events.isEmpty())
        events.add("分离旧视图")
        first.close()
        first.close()
        assertFalse(events.contains("销毁"))
        assertThrows(IllegalStateException::class.java) { lifetime.acquire() }
        events.add("分离第二个视图")
        second.close()
        lifetime.close()
        assertEquals(listOf("分离旧视图","分离第二个视图","销毁"),events)
    }

    @Test fun hiddenPageCanReattachBeforeParentDisposal() {
        var count=0
        val lifetime=WorkbenchLifetime { count++ }
        lifetime.acquire().close()
        lifetime.acquire().close()
        assertEquals(0,count)
        lifetime.close()
        lifetime.close()
        assertEquals(1,count)
    }

    @Test fun unusedEngineCanCloseWithoutAnyView() {
        var count=0
        val lifetime=WorkbenchLifetime { count++ }
        lifetime.close()
        assertEquals(1,count)
        assertThrows(IllegalStateException::class.java) { lifetime.acquire() }
    }
}
