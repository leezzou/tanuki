package com.tanuki.runtime

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class RuntimePolicyTest {
    @Test fun failedRestartReportsCommittedStopWithoutPublishingProcessErrors() {
        val failure = IllegalStateException("synthetic-private-path")
        for (root in listOf(RootSession.Status.AVAILABLE, RootSession.Status.REVOKED, RootSession.Status.UNASKED)) {
            val result = runtimeActionFailure("restart", failure, null, true, root) { error("无需检查组件") }
            assertEquals(true, result["stopped"])
            assertEquals(root.name, result["rootStatus"])
            assertTrue(result["error"].toString().contains("环境已停止"))
            assertFalse(result.toString().contains("synthetic-private-path"))
        }
        val occupied = runtimeActionFailure("restart", failure, RuntimeBlocker.TERMINAL,
            false, RootSession.Status.AVAILABLE) { error("占用时不读组件") }
        assertEquals(RuntimeBlocker.TERMINAL.text, occupied["error"])
        assertEquals(false, occupied["stopped"])
        assertEquals(true, occupied["occupied"])
        val unchanged = runtimeActionFailure("restart", failure, null, false, RootSession.Status.UNASKED) { true }
        assertEquals(false, unchanged["stopped"])
        assertFalse(unchanged["error"].toString().contains("环境已停止"))
        assertFalse(unchanged.toString().contains("synthetic-private-path"))
    }

    @Test fun repairIsOnlyForAnExistingEnvironmentAndNeverOverridesPendingDataRestore() {
        val empty = ComponentInventory()
        assertFalse(canRepairBase(empty, false, false, false))
        val installed = empty.copy(ubuntuInstalled = true, nodeInstalled = true)
        assertTrue(canRepairBase(installed, true, false, false))
        assertTrue(canRepairBase(installed.copy(nodeInstalled = false, incompleteNode = true), false, false, false))
        assertTrue(canRepairBase(empty, false, true, false))
        assertFalse(canRepairBase(installed, true, true, true))
        assertFalse(canRepairBase(empty.copy(incompleteNode = true), false, false, true))
    }

    @Test fun damagedUbuntuRequiresExplicitReinstallUnlessAComponentTransactionNeedsRecovery() {
        val damaged = ComponentInventory(incompleteUbuntu = true)
        for (inventory in listOf(damaged, damaged.copy(nodeInstalled = true, npmMissing = true),
            damaged.copy(incompleteNode = true))) {
            assertFalse(canRepairBase(inventory, false, false, false))
            assertFalse(canRepairBase(inventory, true, false, false))
            assertTrue(canRepairBase(inventory, false, true, false))
            assertFalse(canRepairBase(inventory, false, true, true))
        }
    }

    @Test fun incompleteNodeRequiresExplicitReplacementAndDoesNotFollowLinks() {
        val dir = Files.createTempDirectory("partialNode").toFile()
        try {
            val node = File(dir,"node")
            assertFalse(hasComponentFiles(node))
            assertTrue(node.mkdir())
            assertFalse(hasComponentFiles(node))
            File(node,".component-version").writeText("v-test")
            assertTrue(hasComponentFiles(node))
            val link = Files.createSymbolicLink(File(dir,"alias").toPath(),node.toPath())
            assertFalse(hasComponentFiles(link.toFile()))
        } finally { dir.deleteRecursively() }
    }
    @Test fun stoppingNamesTheProcessThatActuallyBlocksTheOperation() {
        fun blocking(service: ServiceState=ServiceState.STOPPED, terminals: Int=0, clients: Int=0,
                     transfer: Boolean=false, maintenance: Boolean=false) =
            runtimeBlocker(service, terminals, clients, transfer, maintenance)
        assertNull(blocking())
        assertEquals(RuntimeBlocker.DSH, blocking(ServiceState.RUNNING, maintenance=true))
        assertEquals(RuntimeBlocker.SERVICE_START, blocking(ServiceState.STARTING))
        assertEquals(RuntimeBlocker.SERVICE_STOP, blocking(ServiceState.STOPPING))
        assertEquals(RuntimeBlocker.TERMINAL, blocking(ServiceState.RUNNING,1,2))
        assertEquals(RuntimeBlocker.CLIENTS, blocking(ServiceState.RUNNING,0,1))
        assertEquals(RuntimeBlocker.FILES, blocking(ServiceState.RUNNING,transfer=true))
        assertEquals(RuntimeBlocker.MAINTENANCE, blocking(maintenance=true))
        assertFalse(RuntimeBlocker.DSH.text.contains("Agent"))
    }

    private fun probe(key: String, ms: Long?, verified: Boolean = true) =
        BackendProbe(key, verified, ms, if (verified) "" else "检查未通过",
            privileged = key in setOf(RootLaunch.CONTAINER, RootLaunch.COMPAT))

    @Test fun recommendationRequiresWorkingProbesAndHonoursConsent() {
        val probes = listOf(probe("DROIDSPACES", 3), probe("CHROOT", 4),
            probe("TAWCROOT", 25), probe("DIRECT", 25), probe("PROOT", 180))
        assertEquals("DROIDSPACES", recommendBackend(probes, true))
        assertEquals("CHROOT", recommendBackend(probes.drop(1), true))
        assertEquals("TAWCROOT", recommendBackend(probes, false))
        assertEquals("DIRECT", recommendBackend(probes.drop(3), false))
        assertEquals("PROOT", recommendBackend(listOf(probe("TAWCROOT", 1, false), probes.last()), false))
        assertNull(recommendBackend(listOf(probe("CHROOT", 1), probe("PROOT", null, false)), false))
        assertNull(recommendBackend(emptyList(), false))
    }

    @Test fun verifiedGuestWinsOverAnUntestedOrClearlySlowerAlternative() {
        assertEquals("PROOT", recommendBackend(listOf(probe("TAWCROOT", null),probe("PROOT", 95)), false))
        assertEquals("DIRECT", recommendBackend(listOf(probe("TAWCROOT", 1200),probe("DIRECT", 42),
            probe("PROOT", 500)), false))
        assertEquals("PLUGIN", recommendBackend(listOf(probe("PLUGIN", 100)), false))
    }

    @Test fun smallTimingNoiseDoesNotReplaceThePreferredLoader() {
        assertEquals("TAWCROOT",recommendBackend(listOf(probe("TAWCROOT",234),probe("PROOT",218)),false))
        assertEquals("DIRECT",recommendBackend(listOf(probe("TAWCROOT",800),probe("DIRECT",102),probe("PROOT",97)),false))
        assertEquals("PROOT",recommendBackend(listOf(probe("TAWCROOT",250),probe("DIRECT",225),probe("PROOT",120)),false))
    }

    @Test fun leasesExcludeOtherWritersEvenDuringCreationOrFailedTransitions() {
        val gate = FilesystemLeases()
        val a = gate.acquire("/rootfs", RuntimeWriter("direct"))
        val b = gate.acquire("/rootfs", RuntimeWriter("direct"))
        gate.acquire("/other", RuntimeWriter("tawcroot")).close()
        assertThrows(IllegalStateException::class.java) { gate.acquire("/rootfs",RuntimeWriter("chroot", RuntimeSupervisor.privileged(1))) }
        a.close()
        a.close()
        assertEquals(1,gate.count("/rootfs"))
        assertThrows(IllegalStateException::class.java) { gate.transition("/rootfs") {} }
        b.close()
        assertThrows(IllegalArgumentException::class.java) {
            gate.transition("/rootfs") {
                assertThrows(IllegalStateException::class.java) { gate.acquire("/rootfs",RuntimeWriter("direct")) }
                throw IllegalArgumentException("安装中断")
            }
        }
        gate.acquire("/rootfs", RuntimeWriter("chroot", RuntimeSupervisor.privileged(1))).close()
    }

    @Test fun concurrentClaimsHaveOnlyOneBackendOwner() {
        val gate = FilesystemLeases()
        val ready = CountDownLatch(12)
        val complete = CountDownLatch(1)
        val open = AtomicInteger()
        val tasks = (0..11).map { n ->
            thread {
                val lease = runCatching { gate.acquire("/rootfs",RuntimeWriter("engine$n")) }.getOrNull()
                if (lease != null) open.incrementAndGet()
                ready.countDown()
                complete.await()
                lease?.close()
            }
        }
        ready.await()
        complete.countDown()
        tasks.forEach { it.join() }
        assertEquals(1,open.get())
        assertEquals(0,gate.count("/rootfs"))
    }

    @Test fun storageMetricsNeverTraverseOutsideTheGuestOrCountSymlinkLoops() {
        val root = Files.createTempDirectory("usage").toFile()
        try {
            val guest = File(root, "guest").apply { mkdir() }
            File(root, "secret").writeText("ignored")
            File(guest, "project").writeText("abc")
            Files.createSymbolicLink(File(guest,"external").toPath(),root.toPath())
            Files.createSymbolicLink(File(guest,"loop").toPath(),guest.toPath())
            assertEquals(3L, diskUsage(guest))
            val placeholder = File(guest, "data/user/0/mock/files/link-store").apply { mkdirs() }
            File(placeholder,"nested").writeText("duplicate")
            File(guest, "link-store").apply { mkdir() }.resolve("payload").writeText("ok")
            assertEquals(5L, diskUsage(guest, placeholder))
            assertEquals(14L, diskUsage(guest))
        } finally {
            File(root,"guest/external").delete()
            File(root,"guest/loop").delete()
            root.deleteRecursively()
        }
    }
    @Test fun projectMappingsNeverAcceptAnotherRootOrALink() {
        val root = Files.createTempDirectory("project-mapping").toFile()
        val projects = File(root,"projects").apply { mkdir() }
        val ok = File(projects,"项目一").apply { mkdir() }
        val link = File(projects,"redirect")
        Files.createSymbolicLink(link.toPath(),root.toPath())
        try {
            assertEquals(ok,checkedProject(projects,"项目一"))
            for (name in listOf("", "..","/","foo/bar", "name:ro", "a\nb", "."))
                assertThrows(IllegalArgumentException::class.java) { checkedProject(projects,name) }
            assertThrows(IllegalStateException::class.java) { checkedProject(projects,"redirect") }
        } finally { link.delete(); root.deleteRecursively() }
    }

    @Test fun statsKeepTerminalDescendantsAndRejectStaleOwners() {
        val row = parseGuestStat(7, "7 (task) name) R 2 1 7 0 0 0 0 0 0 0 20 3 0 0 0 0 0 0 55 0 81")
        assertEquals(GuestStat(7, 2, 55, 23, 81), row)
        val children = listOf(GuestStat(9,8,58,1,13), GuestStat(8,7,56,1,3), row!!, GuestStat(10,4,56,1,0))
        assertEquals(3,descendantStats(mapOf(7 to 55L), children).size)
        assertTrue(descendantStats(mapOf(7 to 1L), children).isEmpty())
        val cpu = GuestCpu()
        assertNull(cpu.percentage(children,1000,100))
        assertEquals(50.0,cpu.percentage(listOf(row.copy(ticks=73)),2000,100)!!,0.00001)
        assertNull(cpu.percentage(listOf(row.copy(born=61)),3000,100))
    }
}
