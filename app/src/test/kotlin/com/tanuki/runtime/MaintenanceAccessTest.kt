package com.tanuki.runtime

import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MaintenanceAccessTest {
    private class Synthetic(
        var ready: Boolean,
        override val supportsFixedHealth: Boolean = false,
        override val completeTools: (suspend () -> Unit)? = null,
        override val dshInstaller: DshInstaller? = null,
    ) : BackendMaintenance {
        var checks = 0
        override fun baseReady(): Boolean { checks++; return ready }
        override fun canRunNode(): Boolean { checks++; return true }
    }

    private fun backend(support: BackendMaintenance) =
        Proxy.newProxyInstance(RuntimeBackend::class.java.classLoader, arrayOf(RuntimeBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "getMaintenance" -> support
                else -> error("准入不应执行 ${method.name}")
            }
        } as RuntimeBackend

    @Test fun stoppedAndUnavailableManualSelectionRejectEveryActionBeforeAnyChecks() {
        val stopped = selectMaintenance(true) { error("停机不应尝试选择") }
        val manual = selectMaintenance(false) { throw LaunchSelectionRequired() }
        for (task in MaintenanceTask.entries) {
            val end = assertThrows(MaintenanceUnavailable::class.java) { stopped.requireReady(task) }
            assertTrue(end.reason.contains("启动环境"))
            val change = assertThrows(MaintenanceUnavailable::class.java) { manual.requireReady(task) }
            assertTrue(change.reason.contains("运行方式"))
        }
    }

    @Test fun installedBackendWithoutExplicitCapabilitiesDoesNotStartWork() {
        val support = Synthetic(true)
        val access = selectMaintenance(false) { backend(support) }
        for (task in MaintenanceTask.entries) {
            assertThrows(MaintenanceUnavailable::class.java) { access.requireReady(task) }
        }
        assertEquals(0, support.checks)
    }

    @Test fun menuIsInMemoryAndAcceptedWorkRevalidatesTheRealBase(): Unit = runBlocking {
        var calls = 0
        val support = Synthetic(false, supportsFixedHealth = true, completeTools = { calls++ })
        val owner = backend(support)
        val access = selectMaintenance(false) { owner }
        assertNull(access.hints.tools)
        assertNull(access.hints.health)
        assertNotNull(access.hints.switchDsh)
        assertEquals(0, support.checks)
        for (task in listOf(MaintenanceTask.TOOLS, MaintenanceTask.HEALTH)) {
            assertThrows(MaintenanceUnavailable::class.java) { access.requireReady(task) }
        }
        assertEquals(2, support.checks)
        assertEquals(0, calls)
        support.ready = true
        assertSame(owner, access.requireReady(MaintenanceTask.HEALTH))
        assertEquals(0, calls)
        checkNotNull(access.requireReady(MaintenanceTask.TOOLS).maintenance.completeTools).invoke()
        assertEquals(1, calls)
    }

    @Test fun selectingInstalledProgramsNeverInstallsOrUpgradesDependencies() {
        val packages = object : DshInstaller {
            override suspend fun prepareTools(): Unit = error("不允许准备工具")
            override suspend fun prepare(range: String?, upgradeNode: Boolean): Unit = error("不允许安装依赖")
            override fun installedBase(): DshPackageBase = error("不重建安装元数据")
        }
        val owner = backend(Synthetic(false, dshInstaller = packages))
        val access = selectMaintenance(false) { owner }
        assertNull(access.hints.switchDsh)
        assertNotNull(access.hints.health)
        assertNotNull(access.hints.tools)
        assertSame(owner, access.requireReady(MaintenanceTask.SWITCH_DSH))
    }
}
