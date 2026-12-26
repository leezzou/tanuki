package com.tanuki.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class InventoryRoutingTest {
    @Test fun onlyReadOnlyChecksCanShareTheSelectedGuest() {
        for (action in listOf("INVENTORY", "UPDATES", "CHECK")) {
            val kind = agentCommandKind(action, localOnly = false)
            assertEquals(if (action == "UPDATES") CommandKind.ONLINE_INVENTORY else CommandKind.INVENTORY, kind)
            assertTrue(kind.isInventory)
            assertTrue(kind.inPrivilegedGuest)
            assertFalse(kind.mapsProject)
            assertEquals(CommandKind.CLIENT, agentCommandKind(action, localOnly = true))
        }
        for (action in listOf("UPDATE", "INSTALL", "PTY", "UNKNOWN", "INVENTORY ")) {
            for (local in listOf(true, false)) {
                assertEquals(CommandKind.CLIENT, agentCommandKind(action, local))
                assertFalse(agentCommandKind(action, local).isInventory)
            }
        }
        assertEquals(CommandKind.CLIENT, agentCommandKind("", localOnly = true))
        assertEquals(CommandKind.BRIDGE, agentCommandKind("", localOnly = false))
        assertFalse(CommandKind.CLIENT.inPrivilegedGuest)
        assertFalse(CommandKind.MAINTENANCE.inPrivilegedGuest)
        assertTrue(CommandKind.TERMINAL.mapsProject && CommandKind.BRIDGE.mapsProject)
    }

    @Test fun liveTerminalAndAgentShareInventoryButExcludeMaintenance() {
        val compatible = BackendRegistration("PROOT", RuntimeSupervisor.APP)
        for (backend in listOf(RootLaunch.CONTAINER, RootLaunch.COMPAT)) {
            val selected = BackendRegistration(backend, RuntimeSupervisor.privileged(7))
            fun owner(kind: CommandKind) =
                selected.leaseOwner(if (kind.inPrivilegedGuest) selected else compatible)
            val leases = FilesystemLeases()
            val root = "synthetic"
            leases.acquire(root, owner(CommandKind.TERMINAL)).use {
                leases.acquire(root, owner(CommandKind.BRIDGE)).use {
                    for (action in listOf("INVENTORY", "UPDATES", "CHECK")) {
                        leases.acquire(root, owner(agentCommandKind(action, false))).use {
                            assertEquals(3, leases.count(root))
                            for (write in listOf("INSTALL", "UPDATE", "PTY", "CHECK")) {
                                assertThrows(IllegalStateException::class.java) {
                                    val localOnly = write == "CHECK" || write == "PTY"
                                    leases.acquire(root, owner(agentCommandKind(write, localOnly))).close()
                                }
                            }
                            assertThrows(IllegalStateException::class.java) { leases.reserveTransition(root).close() }
                        }
                    }
                    assertEquals(2, leases.count(root))
                }
            }
            leases.acquire(root, owner(CommandKind.CLIENT)).use {
                assertThrows(IllegalStateException::class.java) {
                    leases.acquire(root, owner(CommandKind.INVENTORY)).close()
                }
            }
            assertEquals(0, leases.count(root))
        }
    }

    @Test fun rootPlansUseGuestNodeAndDoNotEnableDshOrWorkspaceTools() {
        val pkg = "com.tanuki.modern.rewrite.workspacecheck"
        val base = File("/data/user/0/$pkg/files")
        val binds = listOf("-b", "$base/runtime/cli-data:/dsh-data", "-b", "$base/workspaces:/workspaces",
            "-b", "$base/runtime/node:/opt/node", "-b", "$base/userdata/home:/home/tanuki")
        val scripts = BundledCliScripts { File("src/main/assets", it).readBytes() }
        val env = listOf("HOME=/home/tanuki", "NODE_DISABLE_COMPILE_CACHE=1")
        for (args in listOf(listOf("INVENTORY"), listOf("UPDATES"), listOf("UPDATES", "ANTIGRAVITY"),
            listOf("CHECK", "CODEX"))) {
            val argv = listOf("/opt/node/bin/node", "-e", scripts.install.value, "--") + args
            val layout = GuestLayout("/data/app/example/lib/arm64", base, File(base, "runtime/ubuntu"),
                File(base, "workspaces"), binds, env, argv)
            for (mode in NativeRootMode.entries) {
                val plan = RootLaunch.plan(layout, pkg, mode.registration, RootKernel(16383)).command
                assertEquals(listOf(if (mode == NativeRootMode.CHROOT) "32" else "0", ""), plan.subList(4, 6))
                assertEquals(env + argv, plan.drop(7))
            }
        }
    }
}
