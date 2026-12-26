package com.tanuki.runtime

import com.tanuki.download.Downloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InstalledDshMaintenanceTest {
    private val old = "0.2.1-rc.5"

    @Test fun crossVersionRepairUsesTheInstalledArchiveEvenForNamesInTheNewArchive() = runBlocking {
        val home = Files.createTempDirectory("node-prior-").toFile()
        try {
            fun put(path: String, text: String) = File(home,path).apply { parentFile!!.mkdirs(); writeText(text) }
            val node = File(home,"original")
            val candidate = File(home,"candidate")
            val installed = File(home,"installed")
            for (name in listOf("original","installed","candidate")) {
                put("$name/.component-version", if (name == "candidate") "26.15.1" else "24.24.0")
                put("$name/bin/node","fixture")
            }
            put("installed/share/doc/node/example","fixture")
            put("original/share/doc/node/example","fixture")
            val extra = put("original/share/doc/node/new-file","my notes")
            put("candidate/share/doc/node/new-file","upstream")
            var loads = 0
            suspend fun template(from: String) = automaticNodeTemplate(from,"26.15.1",candidate) {
                assertEquals("24.24.0",it.version)
                loads++
                installed
            }
            assertEquals(candidate,template("26.15.1"))
            assertEquals(0,loads)
            assertTrue(runCatching { template("99.99.99") }.isFailure)
            assertEquals(0,loads)
            val pristine = template("24.24.0")
            assertEquals(installed,pristine)
            assertEquals(1,loads)
            assertTrue(runCatching { checkAutomaticNodeLayout(node,pristine) }.isFailure)
            assertEquals("my notes",extra.readText())
            check(extra.delete())
            checkAutomaticNodeLayout(node,pristine)
            try {
                automaticNodeTemplate("24.24.0","26.15.1",candidate) { throw CancellationException("offline") }
                fail("校验取消后不能改用新版本的清单")
            } catch (_: CancellationException) { }
            assertTrue(File(node,"share/doc/node/example").isFile)
        } finally { home.deleteRecursively() }
        Unit
    }

    @Test fun automaticRepairRejectsGlobalSettingsAndExtrasBeforeCommitting() {
        val home = Files.createTempDirectory("node-protect-").toFile()
        try {
            val node = File(home,"original").apply { mkdir() }
            val fresh = File(home,"candidate").apply { mkdir() }
            fun store(base: File, path: String) = File(base,path).apply {
                parentFile!!.mkdirs()
                writeText("fixture")
            }
            for (base in listOf(node,fresh)) {
                store(base,".component-version")
                store(base,"lib/node_modules/npm/cli.js")
                store(base,"bin/node")
                store(base,"share/doc/node/example")
            }
            store(fresh,"bin/npm")
            checkAutomaticNodeLayout(node, fresh)
            for (path in listOf("etc/npmrc", ".npmrc", "lib/extra", "bin/extra",
                "lib/node_modules/extra/register", "other/data")) {
                val existing = store(node,path)
                val failure = runCatching { checkAutomaticNodeLayout(node) }.exceptionOrNull()
                assertTrue(path, failure?.message.orEmpty().contains("备份"))
                assertTrue(existing.isFile)
                assertEquals("fixture",existing.readText())
                File(node,when (path) {
                    "lib/node_modules/extra/register" -> "lib/node_modules/extra"
                    "lib/extra", "bin/extra" -> path
                    else -> path.substringBefore('/')
                }).deleteRecursively()
                checkAutomaticNodeLayout(node, fresh)
            }
            val config = store(node,"share/doc/node/settings")
            assertTrue(runCatching { checkAutomaticNodeLayout(node,fresh) }.isFailure)
            assertEquals("fixture",config.readText())
            config.delete()
            val extra = store(home,"external")
            val target = File(node,"lib/node_modules/npm/cli.js")
            target.delete()
            Files.createSymbolicLink(target.toPath(),extra.toPath())
            assertTrue(runCatching { checkAutomaticNodeLayout(node,fresh) }.isFailure)
            assertEquals("fixture",extra.readText())
        } finally { home.deleteRecursively() }
    }

    @Test fun bareNodeAndStaleMetadataDoNotStartDshChecksOrPluginDownloads() {
        val engines = Files.createTempDirectory("engines-").toFile()
        try {
            assertNull(installedDshForMaintenance(engines, JSONObject()))
            val meta = JSONObject().put("ready", true).put("dsh", old)
            assertNull(installedDshForMaintenance(engines, meta))
            val root = File(engines, old).apply { check(mkdir()) }
            val binary = File(root, "node_modules/@deepseek-ai/dsh/lib/bin.js")
            check(binary.parentFile!!.mkdirs())
            binary.writeText("synthetic")
            assertNull(installedDshForMaintenance(engines, meta))
            File(root, ".installed").writeText("installed")
            assertEquals(old, installedDshForMaintenance(engines, meta))
            assertNull(installedDshForMaintenance(engines, JSONObject().put("dsh", old)))
            assertNull(installedDshForMaintenance(engines, JSONObject().put("ready", true).put("dsh", "../$old")))
            check(binary.delete())
            val link = Files.createSymbolicLink(binary.toPath(), File(root, ".installed").toPath())
            try { assertNull(installedDshForMaintenance(engines, meta)) } finally { Files.delete(link) }
        } finally { engines.deleteRecursively() }
    }

    private fun withInstalledDsh(block: suspend (File, JSONObject, File) -> Unit) = runBlocking {
        val engines = Files.createTempDirectory("engines-guard-").toFile()
        try {
            val root = File(engines, old)
            val binary = File(root, "node_modules/@deepseek-ai/dsh/lib/bin.js")
            check(binary.parentFile!!.mkdirs())
            binary.writeText("fixture")
            val lock = File(root, "package-lock.json").apply { writeText("{}") }
            File(root, ".installed").writeText(Downloader.hash(lock))
            block(engines, JSONObject().put("ready", true).put("dsh", old), lock)
            assertEquals("fixture", binary.readText())
        } finally { engines.deleteRecursively() }
    }

    @Test fun damagedDshLockDoesNotBlockRestoringAnUnusableUbuntuOrBecomeRunnable() =
        withInstalledDsh { engines, meta, lock ->
            meta.put("ubuntu", RuntimeManager.UBUNTU).put("node", RuntimeManager.NODE)
            val warnings = mutableListOf<String>()
            fun candidate() = protectedDshForUbuntuRepair(engines, meta) { warnings.add(it) }
            assertEquals(old, candidate())
            assertEquals(old, verifiedDshForUse(engines, meta))
            assertTrue(warnings.isEmpty())
            check(lock.delete())
            assertNull(candidate())
            assertNull(verifiedDshForUse(engines, meta))
            assertEquals(old, DshVersions.reinstallVersion(engines, meta))
            assertTrue(warnings.single().contains("重新安装"))
            lock.writeText("changed")
            assertNull(candidate())
            assertNull(verifiedDshForUse(engines, meta))
            assertEquals("changed", lock.readText())
            lock.writeText("{}")
            assertEquals(old, verifiedDshForUse(engines, meta))
            assertEquals(old, candidate())
            assertNull(verifiedDshForUse(engines, meta.put("ready", false)))
            assertNull(candidate())
            assertEquals(2, warnings.size)
        }

    @Test fun missingOrSameNodeNeverRunsTheOptionalAgentEvenWhenItsLockIsBroken() =
        withInstalledDsh { engines, meta, lock ->
            lock.delete()
            for (current in listOf(null, RuntimeManager.NODE)) {
                assertNull(protectedDshForChange(engines, meta, current, RuntimeManager.NODE, { fail(it) }) {
                    error("首次安装或同版修复不得执行 DSH")
                })
            }
            val failure = runCatching {
                protectedDshForChange(engines, meta, RuntimeManager.NODE, "26.13.0", { fail(it) }) {
                    error("不得执行无法核实依赖锁的入口")
                }
            }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("重新安装"))
        }

    @Test fun knownMissingModulesCanBeRepairedSeparatelyButHealthyOrAmbiguousProbesNeedProtection() =
        withInstalledDsh { engines, meta, _ ->
            val warnings = mutableListOf<String>()
            suspend fun guard(result: CommandResult, target: String? = "26.13.0") =
                protectedDshForChange(engines, meta, RuntimeManager.NODE, target, { warnings.add(it) }) {
                    assertEquals(old, it)
                    result
                }
            for (code in listOf("MODULE_NOT_FOUND", "ERR_MODULE_NOT_FOUND")) {
                val missing = CommandResult(1, "", "fixture details, code: '$code'")
                assertNull(guard(missing))
                assertNull(guard(missing, null))
                assertEquals(old, guard(missing.copy(exitCode = 137)))
            }
            assertEquals(4, warnings.size)
            assertTrue(warnings.all { it.contains("重新安装") && !it.contains("fixture details") })
            assertEquals(old, guard(CommandResult(0, old, "")))
            assertEquals(old, guard(CommandResult(1, "", "unknown")))
            assertEquals(old, guard(CommandResult(0, old, ""), null))
            val cancelled = CancellationException("用户取消")
            val error = runCatching {
                protectedDshForChange(engines, meta, RuntimeManager.NODE, null, { fail(it) }) { throw cancelled }
            }.exceptionOrNull()
            assertSame(cancelled, error)
        }

    @Test fun repairOnlyPinsAnOriginalOfficialVersionAndNeverFollowsRedirectedMarkers() {
        val home = Files.createTempDirectory("node-repair-").toFile()
        try {
            val node = File(home, "node")
            assertNull(nodeRepairArtifact(node))
            check(node.mkdir())
            assertNull(nodeRepairArtifact(node))
            val marker = File(node, ".component-version")
            marker.writeText("26.13.0")
            assertEquals("26.13.0", nodeRepairArtifact(node)?.version)
            marker.writeText("0.0.99")
            assertTrue(runCatching { nodeRepairArtifact(node) }.exceptionOrNull()?.message.orEmpty().contains("重新安装"))
            check(marker.delete())
            val alternate = File(home, "fixture").apply { writeText(RuntimeManager.NODE) }
            Files.createSymbolicLink(marker.toPath(), alternate.toPath())
            assertTrue(runCatching { nodeRepairArtifact(node) }.isFailure)
            assertEquals(RuntimeManager.NODE, alternate.readText())
        } finally { home.deleteRecursively() }
    }
}
