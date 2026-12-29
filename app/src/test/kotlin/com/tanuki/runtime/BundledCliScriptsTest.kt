package com.tanuki.runtime

import java.io.File
import java.util.Base64
import java.util.Random
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

/** 仅读取公开的 APK 源资产，验证包装前后内容和各后端的参数边界。 */
class BundledCliScriptsTest {
    private val root = File("src/main/assets")
    private fun asset(path: String) = File(root, path).readBytes()
    private val scripts = BundledCliScripts(::asset)

    private fun unpack(command: String): String {
        assertTrue(command.toByteArray().size < 125_000)
        assertTrue(command.all { it.code in 32..126 })
        val data = command.substringAfter("Buffer.from('").substringBefore("'")
        val raw = GZIPInputStream(Base64.getDecoder().decode(data).inputStream()).use { it.readBytes() }
        assertTrue("maxOutputLength:" + raw.size in command)
        return raw.decodeToString()
    }

    @Test fun exactlyTheBundledCodeIsDecodedAndOnlyLocalAgentsIncludePhoneTools() {
        val bridge = asset("cli/bridge.cjs").decodeToString()
        val setup = asset("cli/setup.cjs").decodeToString()
        val gateway = asset("cli/model-gateway.cjs").decodeToString()
        val local = "const douyaToolSource='" + Base64.getEncoder().encodeToString(asset("tools/douya-mcp.mjs")) +
            "';\n" + asset("cli/local-tools.cjs").decodeToString()
        assertEquals(bridge, scripts.bridge)
        assertEquals(setup, scripts.setup)
        assertEquals(gateway + "\n\n" + bridge, unpack(scripts.basic.value))
        assertEquals(gateway + "\n" + local + "\n" + bridge, unpack(scripts.tools.value))
        assertEquals(setup, unpack(scripts.install.value))
        assertEquals(setup + "\n" + asset("cli/codex-login.cjs").decodeToString(), unpack(scripts.login.value))
        assertEquals(unpack(scripts.tools.value), unpack(scripts.probe))
        assertTrue(scripts.probe.contains("new Function"))
        assertFalse(scripts.probe.contains(")(require,module)"))
        assertTrue(scripts.tools.value.contains(")(require,module)"))
        assertFalse(scripts.tools.value.contains("process.env"))
    }

    @Test fun sshCredentialsStayOnTheHostAndNeverUseThePhoneToolBundle() {
        val channel = asset("cli/ssh-channel.cjs").decodeToString()
        val gateway = asset("cli/model-gateway.cjs").decodeToString()
        assertEquals("$channel\n" + scripts.setup, unpack(scripts.sshInventory.value))
        assertEquals("$gateway\n$channel\n" + scripts.bridge, unpack(scripts.sshBridge.value))
        assertFalse(unpack(scripts.basic.value).contains(channel))
        assertFalse(unpack(scripts.tools.value).contains(channel))
        assertFalse(unpack(scripts.install.value).contains(channel))
    }

    @Test fun oversizedSourceIsAllowedOnlyWhenTheFinalArgumentFitsAndNeverTruncated() {
        val large = "/*中文*/".repeat(30_000)
        val scripts = BundledCliScripts { large.toByteArray() }
        assertTrue(large.toByteArray().size > 125_000)
        assertEquals(large, unpack(scripts.install.value))
        val noise = ByteArray(180_000).also(Random(7)::nextBytes)
        val rejected = BundledCliScripts { Base64.getEncoder().encode(noise) }
        for (entry in listOf(rejected.basic, rejected.tools, rejected.install, rejected.login,
                rejected.sshBridge, rejected.sshInventory)) {
            assertThrows(IllegalStateException::class.java) { entry.value }
        }
        assertThrows(IllegalStateException::class.java) { rejected.probe }
    }

    @Test fun packedAssetsAreCachedByRoleAndRemoteReadsStayIndependent() {
        val paths = mutableListOf<String>()
        val scripts = BundledCliScripts { paths.add(it); asset(it) }
        scripts.bridge
        scripts.setup
        assertEquals(listOf("cli/bridge.cjs", "cli/setup.cjs"), paths)
        val packed = scripts.tools.value
        repeat(10) { assertSame(packed, scripts.tools.value) }
        scripts.basic.value
        scripts.login.value
        scripts.install.value
        scripts.probe
        assertEquals(paths.distinct(), paths)
        assertEquals(6, paths.size)
    }

    @Test fun loadersKeepOneBoundedArgumentAndTheOriginalAgentSelector() {
        val pkg = "com.tanuki.modern.rewrite.workspacecheck"
        val base = File("/data/user/0/" + pkg + "/files")
        val env = listOf("HOME=/home/tanuki", "DSH_HOME=/dsh-data", "PATH=/opt/node/bin:/bin")
        val binds = listOf("-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "$base/runtime/cli-data:/dsh-data", "-b", "$base/workspaces:/workspaces",
            "-b", "$base/runtime/node:/opt/node", "-b", "$base/userdata/home:/home/tanuki")
        val node = "/opt/node/bin/node"
        val proc = RuntimeCapabilities(true, RuntimeSupervisor.privileged(1), false, "", "", privateProc = true).processFileProbe()
        for (args in listOf(listOf(node, "-e", scripts.tools.value, "--", "CODEX"),
                listOf(node, "-e", guestHealthProgram(proc, scripts.probe)))) {
            val layout = GuestLayout("/data/app/example/lib/arm64", base, File(base,"runtime/ubuntu"),
                File(base,"workspaces"), binds, env, args)
            val plans = listOf(EngineLaunchPlan.proot(layout), EngineLaunchPlan.tawcroot(layout),
                DirectEngine.plan(layout.library, base, layout.root, layout.workspace, binds, env, args, emptyList())) +
                NativeRootMode.entries.map { RootLaunch.plan(layout, pkg, it.registration, RootKernel(16383)) }
            for (plan in plans) {
                assertEquals(args.drop(1), plan.command.takeLast(args.size - 1))
                assertTrue(plan.command.all { it.toByteArray().size < 125_000 })
                assertTrue(plan.command.sumOf { it.toByteArray().size + 1 } < 1024 * 1024)
            }
        }
    }
}
