package com.tanuki

import com.tanuki.runtime.EngineLaunchMode
import com.tanuki.runtime.EngineLaunchPlan
import com.tanuki.runtime.LaunchEnvironment
import com.tanuki.runtime.permitEngineRetry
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

    @Test fun legacyKeepsWorkingDirectoryBindsAndEnv() {
        val plan = plan(EngineLaunchMode.PROOT)
        assertEquals(base, plan.directory)
        assertEquals(listOf("/native/libsupervisor.so", "/native/libproot.so", "--link2symlink", "-0", "-r", root.path) +
            bindings + listOf("-w", "/workspaces", "/usr/bin/env", "-i") + environment + args, plan.command)
    }

    @Test fun acceleratedKeepsPrivateWorkspaceAndControlledToolsWithoutReusingProotShm() {
        val plan = plan(EngineLaunchMode.TAWCROOT)
        assertEquals(workspace, plan.directory)
        assertEquals(listOf("/native/libsupervisor.so", "/native/libtawcroot.so", "-r", root.path, "-b", "/dev:/dev",
            "-b", "/proc:/proc", "-b", "/private/workspace:/workspaces", "-b", "/private/browser:/opt/tanuki:ro",
            "-b", "/private/phone:/opt/tanuki-phone:ro", "-b", "/private/node:/opt/node:ro",
            "--", "/usr/bin/env", "-i") + environment + args, plan.command)
        assertFalse(plan.command.any { it.contains("sdcard") })
        assertFalse(plan.command.contains("-s"))
    }

    @Test fun directPreservesGuestIdentityAndDoesNotInheritHostEnvironment() {
        val plan = plan(EngineLaunchMode.DIRECT)
        assertEquals(workspace, plan.directory)
        assertEquals("/private/ubuntu/lib/ld-linux-aarch64.so.1", plan.command[1])
        assertEquals(args, plan.command.takeLast(args.size))
        assertEquals(mapOf("HOME" to "/home/tanuki", "DSH_HOME" to "/dsh-data", "PATH" to "/opt/node/bin:/bin"), plan.environment)
    }

    @Test fun malformedBindingsFailClosed() {
        for (invalid in listOf(listOf("-r", "/"), listOf("-b"), listOf("-b", "bad"),
                listOf("-b", "/dev:/dev:rw"), listOf("-b", "/dev:/"), listOf("-b", "/tmp:/tmp/../dev"))) {
            assertThrows(IllegalArgumentException::class.java) { plan(EngineLaunchMode.TAWCROOT, invalid) }
        }
    }

    @Test fun accelerationRequiresPlatformSupportAndRespectForTarget() {
        val modern = LaunchEnvironment(34, 34)
        assertNotNull(modern.restriction(EngineLaunchMode.DIRECT))
        assertNull(modern.restriction(EngineLaunchMode.TAWCROOT))
        assertNull(modern.restriction(EngineLaunchMode.PROOT))
        assertNull(LaunchEnvironment(28, 34).restriction(EngineLaunchMode.DIRECT))
        assertNull(LaunchEnvironment(34, 28).restriction(EngineLaunchMode.DIRECT))
        assertNotNull(LaunchEnvironment(28, 28).restriction(EngineLaunchMode.TAWCROOT))
        assertEquals(EngineLaunchMode.PROOT, EngineLaunchMode.restore("unknown"))
        assertEquals(EngineLaunchMode.PROOT, EngineLaunchMode.restore(null))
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
