package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class GuestDiagnosticsTest {
    private val identity = "TANUKI_IDENTITY pid=222 ppid=111 uid=17 euid=17 gid=17 pgid=222\n"

    @Test fun activeRootTerminalCanShareSessionChecksButNotInstallation() {
        for (slot in listOf(1, 2)) {
            val backend = BackendRegistration("fixture", RuntimeSupervisor.privileged(slot))
            val regular = BackendRegistration("PROOT", RuntimeSupervisor.APP)
            val leases = FilesystemLeases()
            fun acquire(kind: CommandKind) = leases.acquire("phone",
                backend.leaseOwner(if (kind.inPrivilegedGuest) backend else regular), work = kind.mapsProject)
            for (first in listOf(CommandKind.TERMINAL, CommandKind.BRIDGE, CommandKind.SESSION)) {
                acquire(first).use {
                    for (kind in listOf(CommandKind.SESSION, CommandKind.DIAGNOSTIC, CommandKind.TERMINAL)) {
                        acquire(kind).use { assertEquals(2, leases.count("phone")) }
                    }
                    assertThrows(IllegalStateException::class.java) { acquire(CommandKind.MAINTENANCE).close() }
                    assertThrows(IllegalStateException::class.java) { acquire(CommandKind.CLIENT).close() }
                }
                assertEquals(0, leases.count("phone"))
            }
        }
        assertFalse(CommandKind.DIAGNOSTIC.mapsProject)
    }

    @Test fun checkRunsActualWorkspaceToolAndQuotesTheVersionRangeAsData() {
        val text = ">=24'; throw Error('fixture'); //"
        val startup = DshSessionCheck("0.3.0", text)
        assertTrue(startup.script.contains("/usr/bin/xdg-user-dir"))
        assertTrue(startup.script.contains("semver.satisfies"))
        assertFalse(startup.script.contains(text))
        val unknown = DshSessionCheck("0.3.0", null).script
        assertTrue(unknown.contains("/usr/bin/xdg-user-dir"))
        assertFalse(unknown.contains("semver.satisfies"))
        assertThrows(IllegalArgumentException::class.java) { DshSessionCheck("invalid", text) }
        assertThrows(IllegalStateException::class.java) { DshSessionCheck("0.3.0", "x".repeat(16_385)) }
        for (code in listOf(42, 43, 44)) {
            val error = assertThrows(DshPrerequisiteFailure::class.java) {
                startup.checkResult(CommandResult(code, "", identity + "private detail"))
            }
            assertFalse(error.message.orEmpty().contains("private detail"))
            assertFalse(error.message.orEmpty().contains(text))
        }
        startup.checkResult(CommandResult(0, "TANUKI_ENGINE_OK", identity))
        // 监护程序没有确认客体时，保留授权或启动失败语义，不把装载器的退出码当作版本冲突。
        startup.checkResult(CommandResult(42, "", "loader failed"))
    }

    @Test fun onlyMissingWorkspaceToolsBlockAutomaticFallback() {
        val startup = DshSessionCheck("0.3.0", null)
        // 在独立 Node 进程内模拟客体探针，不能调用构建机的 xdg-user-dir 或依赖主机的安装情况。
        fun checkProbe(outcome: String, missing: Boolean = false): Int {
            val fixture = """
                const fs = require('node:fs')
                const stat = fs.statSync
                fs.statSync = (name, ...args) => {
                    if (name !== '/usr/bin/xdg-user-dir') return stat(name, ...args)
                    if ($missing) throw Object.assign(new Error('missing'), {code: 'ENOENT'})
                    return {isFile: () => true}
                }
                require('node:child_process').spawnSync = () => ($outcome)
            """.trimIndent()
            val process = ProcessBuilder("node", "-e", fixture + "\n" + startup.script)
                .apply { environment().keys.retainAll(setOf("PATH", "SystemRoot")) }.start()
            try {
                check(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
                check(process.errorStream.read() == -1)
                return process.exitValue()
            } finally { process.destroyForcibly() }
        }
        val automatic = SelectedLaunch("DIRECT", privileged = false, manual = false, generation = 1)
        val unavailable = "{status:null,error:{code:'ENOENT'}}"
        assertEquals(0, checkProbe("{status:0}"))
        for (result in listOf(unavailable, "{status:null,error:{code:'ETIMEDOUT'}}",
                "{status:null,signal:'SIGKILL'}", "{status:null}", "{status:126}")) {
            val code = checkProbe(result)
            assertNotEquals(0, code)
            startup.checkResult(CommandResult(code, "", identity))
            for (selection in listOf(automatic, automatic.copy(manual = true),
                    automatic.copy(privileged = true), automatic.copy(inUse = true))) {
                assertEquals(selection == automatic,
                    permitEngineRetry(selection.mayFallback, published = false, current = true, cancelled = false))
            }
        }
        val code = checkProbe(unavailable, missing = true)
        assertThrows(DshPrerequisiteFailure::class.java) { startup.checkResult(CommandResult(code, "", identity)) }
    }

    @Test fun backgroundProofNeedsEveryTickAndAnIdentifiedSuccessfulExit() {
        val ticks = (1..60).joinToString("\n") { "BACKGROUND_TICK $it" }
        val done = "$ticks\nBACKGROUND_PROOF 60 1234567890000 312\n"
        val result = CommandResult(0, done, identity)
        val verified = BackgroundDiagnostic.verify(result)
        assertEquals(312, verified.pid)
        assertEquals(1234567890000L, verified.at)
        for (invalid in listOf(
            result.copy(exitCode = 1), result.copy(stderr = ""),
            result.copy(stdout = ticks), result.copy(stdout = done.replace("TICK 48", "TICK 47")),
            result.copy(stdout = done.replace("PROOF 60", "PROOF 59")),
            result.copy(stdout = done.replace(" 312\n", " 991283651299\n")),
            result.copy(stdout = done.replace(" 312\n", " 0\n"))
        )) assertThrows(IllegalStateException::class.java) { BackgroundDiagnostic.verify(invalid) }
    }
}
