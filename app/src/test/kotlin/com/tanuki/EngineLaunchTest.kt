package com.tanuki

import com.tanuki.runtime.EngineLaunchMode
import com.tanuki.runtime.EngineLaunchPlan
import com.tanuki.runtime.LaunchEnvironment
import com.tanuki.runtime.permitEngineRetry
import com.tanuki.runtime.verifiedAgentMode
import com.tanuki.runtime.requireUbuntuSpace
import com.tanuki.runtime.EngineProbeCleanupFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class EngineLaunchTest {
    private val base = File("/private")
    private val root = File(base, "ubuntu")
    private val workspace = File(base, "workspace")
    private val bindings = listOf("-b", "/dev", "-b", "/proc", "-b", "/private/shm:/dev/shm",
        "-b", "/private/workspace:/workspaces", "-b", "/private/browser:/opt/tanuki",
        "-b", "/private/phone:/opt/tanuki-phone", "-b", "/private/node:/opt/node")
    private val environment = listOf("HOME=/home/tanuki", "DSH_HOME=/dsh-data", "PATH=/opt/node/bin:/bin")
    private val node = "/opt/node/bin/node"
    private val args = listOf(node, "/opt/engines/1.2.3/dsh.js", "web")
    private fun plan(mode: EngineLaunchMode, binds: List<String> = bindings) = EngineLaunchPlan.create(
        mode, "/native", base, root, workspace, binds, environment, args)

    @Test fun verifiedUbuntuCanLaunchBelowFreshInstallThresholdButKeepsDiskReserve() {
        val mib = 1024L * 1024
        requireUbuntuSpace(1200 * mib, verified = true)
        assertThrows(IllegalStateException::class.java) { requireUbuntuSpace(64 * mib, verified = true) }
        assertThrows(IllegalStateException::class.java) { requireUbuntuSpace(-1, verified = true) }
        assertThrows(IllegalStateException::class.java) { requireUbuntuSpace(1536 * mib - 1, verified = false) }
        requireUbuntuSpace(1536 * mib, verified = false)
    }

    @Test fun legacyKeepsWorkingDirectoryBindsAndEnv() {
        val plan = plan(EngineLaunchMode.PROOT)
        assertEquals(base, plan.directory)
        assertEquals(listOf("/native/libsupervisor.so", "/native/libproot.so", "--link2symlink", "-0", "-r", root.path) +
            bindings + listOf("-w", "/workspaces", "/usr/bin/env", "-i") + environment + args, plan.command)
    }

    @Test fun acceleratedKeepsPrivateWorkspaceDeviceViewAndSharedMemoryAcrossBackends() {
        val plan = plan(EngineLaunchMode.TAWCROOT)
        assertEquals(workspace, plan.directory)
        assertEquals(listOf("/native/libsupervisor.so", "/native/libtawcroot.so", "-r", root.path, "-b", "/private/tawc-dev:/dev",
            "-b", "/proc:/proc", "-b", "/private/shm:/dev/shm", "-b", "/private/workspace:/workspaces", "-b", "/private/browser:/opt/tanuki:ro",
            "-b", "/private/phone:/opt/tanuki-phone:ro", "-b", "/private/node:/opt/node:ro",
            "--", "/usr/bin/env", "-i") + environment + args, plan.command)
        assertFalse(plan.command.any { it.contains("sdcard") })
        assertFalse(plan.command.contains("-s"))
    }

    @Test fun directPreservesGuestIdentityAndDoesNotInheritHostEnvironment() {
        val mounts = bindings + listOf("-b", "/private/home:/home/tanuki", "-b", "/private/dsh:/dsh-data",
            "-b", "/private/engines:/opt/engines", "-b", "/private/startup:/opt/tanuki-startup")
        val entry = "/opt/engines/0.3.0-rc.4/node_modules/@deepseek-ai/dsh/lib/bin.js"
        val args = listOf(node, "--require", "/opt/tanuki-startup/path-cache.cjs", entry,
            "web", "--no-open", "--host", "127.0.0.1", "--port", "0")
        fun direct(command: List<String>, binds: List<String> = mounts) = EngineLaunchPlan.create(
            EngineLaunchMode.DIRECT, "/native", base, root, workspace, binds, environment, command, listOf("192.0.2.1"))
        val plan = direct(args)
        assertEquals(workspace, plan.directory)
        assertEquals("/private/direct-arm64/ld-linux-aarch64.so.1", plan.command[1])
        assertTrue(plan.command[4].startsWith("/private/direct-arm64:"))
        assertEquals(listOf("/private/node/bin/node", "--require", "/private/direct.cjs", "--require",
            "/private/startup/path-cache.cjs", entry.replace("/opt/", "/private/")), plan.command.subList(5, 11))
        assertEquals("/private/home", plan.environment["HOME"])
        assertEquals("/private/dsh", plan.environment["DSH_HOME"])
        assertFalse(plan.environment.containsKey("LD_PRELOAD"))
        val config = org.json.JSONObject(plan.environment.getValue("TANUKI_DIRECT"))
        assertEquals("/dsh-data", config.getJSONObject("guestEnv").getString("DSH_HOME"))
        assertEquals("/native/libproot.so", config.getJSONArray("proot").getString(0))
        assertEquals("192.0.2.1", config.getJSONArray("dns").getString(0))
        assertEquals(listOf("-e", "probe"), direct(listOf(node, "-e", "probe")).command.takeLast(2))
        val bridge = listOf(node, "-e", "bridge", "--", "CODEX")
        assertEquals(bridge.drop(1), direct(bridge).command.takeLast(4))
        for (invalid in listOf(bridge + "extra", bridge.dropLast(1) + "malformed", bridge.dropLast(2) + listOf("--inspect", "PI"))) {
            assertThrows(IllegalArgumentException::class.java) { direct(invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { direct(args + "--inspect") }
        assertThrows(IllegalArgumentException::class.java) { direct(args, mounts + listOf("-b", "/sdcard")) }
        assertThrows(IllegalArgumentException::class.java) { direct(args, mounts + listOf("-b", "/private/../bad:/tmp")) }
        assertThrows(IllegalArgumentException::class.java) { direct(args, mounts + listOf("-b", "/private/bad:/opt/node")) }
    }

    @Test fun malformedBindingsFailClosed() {
        for (invalid in listOf(listOf("-r", "/"), listOf("-b"), listOf("-b", "bad"),
                listOf("-b", "/dev:/dev:rw"), listOf("-b", "/dev:/"), listOf("-b", "/tmp:/tmp/../dev"),
                listOf("-b", "/private/tmp:/dev"), listOf("-b", "/private/tmp\n:/tmp"), listOf("-b", "/dev", "-b", "/dev"),
                listOf("-b", "/sdcard"), listOf("-b", "/private2/shm:/dev/shm"), listOf("-b", "/proc:/tmp"),
                listOf("-b", "/private/" + "a".repeat(247) + ":/tmp"), listOf("-b", "/private/tmp:/" + "界".repeat(85)))) {
            assertThrows(IllegalArgumentException::class.java) { plan(EngineLaunchMode.TAWCROOT, invalid) }
        }
    }

    @Test fun bridgeOnlyFallsBackBeforeOpeningAndAfterCleanup() = runBlocking {
        val fallback = EngineLaunchMode.PROOT
        var checks = 0
        assertEquals(fallback, verifiedAgentMode(fallback, null) { checks++; true })
        for (mode in listOf(EngineLaunchMode.TAWCROOT, EngineLaunchMode.DIRECT)) {
            assertEquals(fallback, verifiedAgentMode(mode, "受限") { checks++; true })
            assertEquals(mode, verifiedAgentMode(mode, null) { true })
            assertEquals(fallback, verifiedAgentMode(mode, null) { false })
            assertEquals(fallback, verifiedAgentMode(mode, null) { error("无法启动") })
            for (error in listOf(CancellationException(), EngineProbeCleanupFailure(Exception()))) {
                assertSame(error, runCatching { verifiedAgentMode(mode, null) { throw error } }.exceptionOrNull())
            }
        }
        assertEquals(0, checks)
    }

    @Test fun accelerationRequiresPlatformSupportAndRespectForTarget() {
        val modern = LaunchEnvironment(34, 34)
        assertNotNull(modern.restriction(EngineLaunchMode.DIRECT))
        assertNull(modern.restriction(EngineLaunchMode.TAWCROOT))
        assertNull(modern.restriction(EngineLaunchMode.PROOT))
        assertNull(LaunchEnvironment(28, 34).restriction(EngineLaunchMode.DIRECT))
        assertNull(LaunchEnvironment(34, 28).restriction(EngineLaunchMode.DIRECT))
        assertNotNull(LaunchEnvironment(28, 28).restriction(EngineLaunchMode.TAWCROOT))
        assertEquals(EngineLaunchMode.TAWCROOT, EngineLaunchMode.restore("unknown"))
        assertEquals(EngineLaunchMode.TAWCROOT, EngineLaunchMode.restore(null))
        for (mode in EngineLaunchMode.entries) assertEquals(mode, EngineLaunchMode.restore(mode.name))
    }

    @Test fun onlyPreEndpointFailuresCanRestartAndNeverReplayCancelledWork() {
        fun retry(mode: EngineLaunchMode = EngineLaunchMode.TAWCROOT, published: Boolean = false,
                  current: Boolean = true, cancelled: Boolean = false) = permitEngineRetry(mode, published, current, cancelled)
        assertTrue(retry())
        assertTrue(retry(EngineLaunchMode.DIRECT))
        assertFalse(retry(EngineLaunchMode.PROOT))
        assertFalse(retry(published = true))
        assertFalse(retry(current = false))
        assertFalse(retry(cancelled = true))
    }
}
