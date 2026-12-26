package com.tanuki.runtime

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DshInstallerTest {
    private class Alternate(
        val ready: Boolean,
        override val dshInstaller: DshInstaller? = null,
        override val controls: ComponentControls = ComponentControls(),
    ) : BackendMaintenance {
        var reads = 0
        override fun baseReady(): Boolean { reads++; return ready }
        override fun canRunNode() = true
    }

    private val requests = mutableListOf<Pair<String?, Boolean>>()
    private val packages = object : DshInstaller {
        override suspend fun prepareTools(): Unit = error("准入和修复不应安装基础工具")
        override suspend fun prepare(range: String?, upgradeNode: Boolean) { requests.add(range to upgradeNode) }
        override fun installedBase() = DshPackageBase("image-2", "26.13.0")
    }

    @Test fun legacySnapshotRetainsExtraFieldsAndRecordsActualInstalledVersions() {
        val old = JSONObject().put("dsh", "1.0.0").put("node", "22.0.0").put("extra", 17)
        val meta = packages.installedBase().metadata("2.0.0", old)
        assertEquals("image-2", meta.getString("ubuntu"))
        assertEquals("26.13.0", meta.getString("node"))
        assertEquals("2.0.0", meta.getString("dsh"))
        assertEquals(17, meta.getInt("extra"))
        assertTrue(meta.getBoolean("ready"))
    }

    @Test fun stoppedOrUnconfirmedRuntimeCannotUseTheRepairLoader() {
        val stopped = assertThrows(DshInstallUnavailable::class.java) {
            selectDshInstaller(true) { error("停止后不能触发选择") }
        }
        assertTrue(stopped.reason.contains("启动环境"))
        val selection = assertThrows(DshInstallUnavailable::class.java) {
            selectDshInstaller(false) { throw LaunchSelectionRequired() }
        }
        assertTrue(selection.reason.contains("运行方式"))
    }

    @Test fun installedNodeAndEvenStandaloneComponentAccessDoNotImplyOfficialDshSupport() {
        val other = Alternate(true, controls = ComponentControls.UBUNTU_NODE)
        assertThrows(DshInstallUnavailable::class.java) { selectDshInstaller(false) { other } }
        assertEquals(0, other.reads)
        val incomplete = Alternate(false, packages)
        assertTrue(incomplete.canRunNode())
        val target = selectDshInstaller(false) { incomplete }
        assertEquals(0, incomplete.reads)
        assertThrows(DshInstallUnavailable::class.java) { target.requireReady() }
        assertEquals(1, incomplete.reads)
        assertTrue(requests.isEmpty())
    }

    @Test fun standbyAndRepairCannotChangeNodeAndUpgradeRequiresBackendPermission(): Unit = runBlocking {
        for (supportsNode in listOf(false, true)) {
            val controls = if (supportsNode) ComponentControls.UBUNTU_NODE else ComponentControls()
            val other = Alternate(true, packages, controls)
            val selected = selectDshInstaller(false) { other }
            selected.requireReady()
            assertEquals(1, other.reads)
            selected.prepare(">=26", activate = false)
            selected.prepare(">=24", activate = true)
            assertEquals(listOf(">=26" to false, ">=24" to supportsNode), requests)
            requests.clear()
        }
    }
}
