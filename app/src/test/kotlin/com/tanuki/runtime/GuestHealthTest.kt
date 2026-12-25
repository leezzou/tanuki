package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class GuestHealthTest {
    @Test fun healthProbeUsesOnlyTheSelectedGuestAndNeverInstallsTools() {
        val script = guestHealthProgram("/* 本机进程目录约束 */", "new Function('return 1');")
        for (token in listOf("/workspaces", "/opt/node/bin/npm", "/usr/bin/git", "/usr/bin/python3",
            "/usr/bin/gcc", "/usr/bin/curl", "本机进程目录约束", "new Function", "spawnSync", "timeout: 5000",
            "TANUKI_ENGINE_OK")) assertTrue(token, token in script)
        for (token in listOf("pnpm", "npm install", "https:", "http:", "DSH_HOME", "dsh-data",
            "writeFile", "mkdir", "mkdtemp", "rmSync", "chmod", "unlink", "apt-get", "execSync"))
            assertFalse(token, token in script)
    }

    @Test fun launchRefusesAnOversizedBridgeInsteadOfTruncatingIt() {
        assertThrows(IllegalStateException::class.java) {
            guestHealthProgram("", "文".repeat(50_000))
        }
    }
}
