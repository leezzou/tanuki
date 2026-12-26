package com.tanuki

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只在已有全套工具、无真实数据的普通后端执行同一条固定复核命令。不模拟系统授权。 */
class BaseReviewDeviceTest {
    /** 在已验证的普通环境重复检测，终端、安装和启动均不依赖本用例。 */
    @Test fun manualInspectionRechecksVerifiedBaseWithoutChangingPreferences(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val manager = (context.applicationContext as TanukiApp).runtime
        val owner = manager.backends
        check(manager.awaitInitialized() && manager.components.baseReady())
        check(!manager.hasLiveChild && !manager.hasActiveOperation && !owner.stopped)
        check(manager.state.value.remote.usingPhone && !owner.rootAccess.allowed && !owner.picker().fallback)
        val preference = EngineLaunchPreferences.snapshot(context)
        val access = owner.rootAccess.status
        owner.requireIdle()
        withTimeout(180_000) {
            manager.checkExistingBase(retry = true)
            check(manager.components.verification.status.value == BaseStatus.VERIFIED)
            val first = manager.requiredTools.value
            manager.checkExistingBase(retry = true)
            assertSame(first, manager.requiredTools.value)
            val result = manager.control.handle("inspect", null, null) { true }
            assertNull(result["error"])
            assertEquals("VERIFIED", result["baseStatus"])
            assertNotSame(first, manager.requiredTools.value)
            assertTrue(manager.components.toolsMatch())
        }
        owner.requireIdle()
        assertEquals(access, owner.rootAccess.status)
        assertEquals(preference, EngineLaunchPreferences.snapshot(context))
        assertFalse(owner.stopped)
    }

    @Test fun installedGuestRunsFullOfflineCheckWithoutChangingSelectionOrRequestingRoot(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val manager = (context.applicationContext as TanukiApp).runtime
        val owner = manager.backends
        check(manager.awaitInitialized() && manager.components.baseReady() && manager.components.toolsMatch())
        check(!manager.hasLiveChild && !manager.hasActiveOperation && !owner.stopped)
        check(manager.state.value.remote.usingPhone && !owner.rootAccess.allowed && !owner.picker().fallback)
        val backend = owner.current
        check(!backend.getCapabilities().privileged)
        val access = owner.rootAccess.status
        val proof = manager.components.verification.status.value
        val tools = manager.requiredTools.value
        owner.requireIdle()
        withTimeout(75_000) {
            backend.attach().use {
                assertTrue(backend.checkInstalledBase())
            }
        }
        owner.requireIdle()
        assertEquals(access, owner.rootAccess.status)
        assertEquals(backend.id, owner.current.id)
        assertEquals(tools, manager.requiredTools.value)
        assertEquals(proof, manager.components.verification.status.value)
        assertFalse(owner.stopped)
    }
}
