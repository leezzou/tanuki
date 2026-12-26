package com.tanuki.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class RootRuntimeTest {
    @Test fun registeredSlotsMatchThePackagedNativeModeTable() {
        // 以随应用编译的头文件为准。协议新增或调换时必须同时审查宿主注册项。
        val header = File("src/main/cpp/douya-root/runtime_root.h").readText()
        val body = requireNotNull(Regex("""enum\s+mode\s*\{([^}]+)}""").find(header)).groupValues[1]
        val protocols = body.split(',').filter { it.isNotBlank() }.associate {
            val (name, number) = it.split('=').map(String::trim)
            name to number.toInt()
        }
        assertEquals(0, protocols["PROBE"])
        assertEquals(protocols - "PROBE", NativeRootMode.entries.associate {
            it.name to it.registration.supervisor.slot
        })
    }

    @Test fun modesTieNativeArgumentsToTheLeaseAndNeverTranslateUnknownProtocols() {
        val pkg = "com.tanuki.modern.rewrite.workspacecheck"
        val base = File("/data/user/0/$pkg/files")
        val layout = GuestLayout("/apk", base, File(base, "runtime/ubuntu"), File(base, "workspaces"),
            listOf("-b", "$base/runtime/cli-data:/dsh-data", "-b", "$base/workspaces:/workspaces"),
            emptyList(), listOf("/opt/node/bin/node", "--version"))
        val complete = RootKernel(16383)
        val pidOnly = RootKernel(16383 xor 512)
        val limited = RootKernel(8179)
        val droid = NativeRootMode.DROIDSPACES
        val chroot = NativeRootMode.CHROOT
        val builtins = listOf(droid, chroot)
        assertEquals(setOf(RootLaunch.CONTAINER, RootLaunch.COMPAT), NativeRootMode.entries.map { it.id }.toSet())
        validateRegistrations(builtins.map { it.registration })
        assertEquals(2, droid.registration.supervisor.slot)
        assertEquals(1, chroot.registration.supervisor.slot)
        assertTrue(droid.registration.priority > chroot.registration.priority)
        assertEquals(listOf("mnt", "pid", "ipc", "uts"), droid.namespaces(complete))
        assertEquals(listOf("mnt", "pid"), chroot.namespaces(pidOnly))
        assertEquals(listOf("mnt"), chroot.namespaces(limited))
        assertEquals(emptyList<String>(), droid.namespaces(pidOnly))
        assertEquals(emptyList<String>(), chroot.namespaces(null))
        assertTrue(chroot.description(limited).contains("受限"))
        assertFalse(chroot.description(pidOnly).contains("受限"))
        for (mode in builtins) {
            val known = mode.registration
            assertNull(mode.restriction(complete))
            assertNotNull(mode.restriction(null))
            assertNotNull(mode.restriction(RootKernel(1)))
            val request = RootLaunch.plan(layout, pkg, known, complete).command
            assertEquals(known.leaseOwner(known).supervisor.slot.toString(), request[3])
            for (unknown in listOf(
                known.copy(supervisor = RuntimeSupervisor.privileged(3)),
                known.copy(supervisor = RuntimeSupervisor.APP),
                known.copy(id = "FUTURE"),
                BackendRegistration("FUTURE", RuntimeSupervisor.privileged(3)),
                known.copy(supervisor = builtins.single { it != mode }.registration.supervisor),
            )) assertThrows(IllegalArgumentException::class.java) {
                RootLaunch.plan(layout, pkg, unknown, complete)
            }
            assertThrows(IllegalArgumentException::class.java) {
                RootLaunch.plan(layout, pkg, known, RootKernel(1))
            }
        }
        for (unsupported in listOf(limited, pidOnly)) {
            assertThrows(IllegalArgumentException::class.java) {
                RootLaunch.plan(layout, pkg, droid.registration, unsupported)
            }
        }
    }

    @Test fun compatibilityClientAndPrivilegedMountNeverShareWritersInEitherOrder() {
        val compat = BackendRegistration("PROOT", RuntimeSupervisor.APP)
        val direct = BackendRegistration("DIRECT", RuntimeSupervisor.APP)
        assertEquals(direct.id, direct.leaseOwner(compat).id)
        for (id in listOf(RootLaunch.COMPAT, RootLaunch.CONTAINER)) {
            val selected = BackendRegistration(id, RuntimeSupervisor.privileged(7))
            val mount = selected.leaseOwner(selected)
            val client = selected.leaseOwner(compat)
            assertEquals(id, mount.id)
            assertEquals(7,mount.supervisor.slot)
            assertEquals(0,client.supervisor.slot)
            assertNotEquals(client, mount)
            assertNotEquals(client.id, compat.id)
            assertTrue(runCatching { compat.leaseOwner(selected) }.isFailure)
            val guards = mutableListOf<RuntimeWriter?>()
            val leases = FilesystemLeases { _, owner -> guards.add(owner); java.io.Closeable { } }
            for ((first, other) in listOf(client to mount, mount to client)) {
                leases.acquire("qa", first).use {
                    leases.acquire("qa", first).use { assertEquals(2, leases.count("qa")) }
                    assertTrue(runCatching { leases.acquire("qa", other) }.isFailure)
                    assertEquals(1, leases.count("qa"))
                }
                leases.acquire("qa", other).close()
            }
            assertEquals(listOf(client, mount, mount, client), guards)
        }
    }

    @Test fun probesRequireTheHostAndFunctionalKernelSupport() {
        assertNull(RootKernel.decode("uid=0(root)"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 8191\nuntrusted"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 0"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 8192"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 8193"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 16385"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 65535"))
        assertNull(RootKernel.decode("DOUYA_ROOT_V1 8190"))
        val full = RootKernel.decode("DOUYA_ROOT_V1 16383\n")!!
        assertTrue(full.container)
        assertTrue(full.chroot)
        assertTrue(full.network)
        assertTrue(full.privateProc)
        val android = RootKernel.decode("DOUYA_ROOT_V1 8179")!!
        assertTrue(android.chroot)
        assertFalse(android.container)
        assertFalse(android.privateProc)
        // 有独立 PID 不等于可以挂载受限的私有 proc。位不一致时拒绝信任授权回包。
        assertFalse(RootKernel(8191).privateProc)
        assertFalse(RootKernel(8191).container)
        for (flag in listOf(2,4,128)) {
            assertNull(RootKernel.decode("DOUYA_ROOT_V1 ${16383 xor flag}"))
            assertFalse(RootKernel(16383 xor flag).privateProc)
        }
        for (flag in listOf(8,16,512)) {
            val partial = RootKernel.decode("DOUYA_ROOT_V1 ${16383 xor flag}")!!
            assertTrue(partial.chroot)
            assertTrue(partial.privateProc)
            assertFalse(partial.container)
        }
        assertFalse(RootKernel(16383 xor 512).container)
        for (flag in listOf(1,2,128,256,1024,4096)) {
            assertFalse(RootKernel(16383 xor flag).chroot)
            assertFalse(RootKernel(16383 xor flag).container)
        }
    }

    @Test fun onlyPrivilegedProbesCheckNamespaceAndDescriptorContracts() {
        val ordinary = RuntimeCapabilities(true, RuntimeSupervisor.APP, false, "local", "local")
        assertEquals("", ordinary.processFileProbe())
        val limited = ordinary.copy(supervisor = RuntimeSupervisor.privileged(1))
        assertTrue(limited.processFileProbe().contains("fs.existsSync('/proc/self')"))
        val isolated = limited.copy(privateProc = true).processFileProbe()
        assertTrue("process.ppid !== 1" in isolated)
        assertTrue("/proc/self/fd/" in isolated)
        assertTrue("first.ino !== second.ino" in isolated)
    }

    @Test fun explicitConsentIsNotRestoredOrRetriedByProbe() {
        val access=RootSession()
        assertNull(access.kernel)
        assertFalse(access.allowed)
        access.complete(null)
        assertFalse(access.allowed)
        assertEquals(RootSession.Status.DENIED,access.status)
        val full=RootKernel(16383)
        access.complete(full)
        assertTrue(access.allowed)
        access.lost()
        assertFalse(access.allowed)
        assertNull(access.kernel)
        assertEquals(RootSession.Status.REVOKED,access.status)
        access.complete(full)
        access.disable()
        assertFalse(access.allowed)
        assertNull(access.kernel)
        access.complete(RootKernel(1))
        assertFalse(access.allowed)
        assertEquals(RootSession.Status.INCOMPATIBLE,access.status)
        assertFalse(RootSession().allowed)
    }

    @Test fun selectionIsDeterministicAndRequiresAnActualTiming() {
        fun ok(id:String,ms:Long?): BackendProbe {
            val entry = NativeRootMode.entries.singleOrNull { it.id == id }?.registration
            val sample = BackendProbe(id, true, ms, privileged = false)
            return entry?.checked(sample) ?: sample
        }
        val items=listOf(ok("CHROOT",40L),ok("TAWCROOT",30L),ok("DROIDSPACES",300L))
        assertEquals("DROIDSPACES",recommendBackend(items,true))
        assertEquals("CHROOT",recommendBackend(items.take(2),true))
        assertEquals("TAWCROOT",recommendBackend(items,false))
        assertEquals("TAWCROOT",recommendBackend(listOf(ok("DROIDSPACES",null),items[1]),true))
        assertNull(recommendBackend(listOf(items[0]),false))
        assertEquals(74L,medianProbe(listOf(802L,70L,74L).map { ok("DIRECT",it) }).elapsedMillis)
        assertFalse(medianProbe(listOf(ok("PROOT",32L),BackendProbe("PROOT",false,null,privileged = false))).available)
    }

    @Test fun onlySupervisorAndTheFollowingRootStatusCanBeRead() {
        val supervisor = "TANUKI_IDENTITY pid=42"
        val root = "DOUYA_ROOT_V1 ready 124"
        fun lines(raw: String, enabled: Boolean) = mutableListOf<String>().also { seen ->
            AgentProcess.drain(raw.byteInputStream(), enabled, seen::add)
        }
        assertEquals(listOf(supervisor, root), lines("$supervisor\n$root\nDOUYA_ROOT_V1 denied\n", true))
        assertEquals(listOf(supervisor), lines("$supervisor\n$root\n", false))
        assertEquals(listOf(supervisor), lines("$supervisor\ninfo\n$root\n", true))
        assertTrue(lines("$root\n$supervisor\n", true).isEmpty())
        assertEquals(listOf(supervisor), lines("$supervisor\n" + "x".repeat(5000) + "\n$root\n", true))
    }

    @Test fun lockLivesThroughTheLastProcessAndClosesAfterFailure() {
        val dir = java.nio.file.Files.createTempDirectory("runtime-lock").toFile()
        val root = File(dir,"runtime/ubuntu").absolutePath
        val active = mutableListOf<String?>()
        val gate = FilesystemLeases { id, name ->
            val guard = RuntimeLock.acquire(id,name)
            active.add(name?.id)
            java.io.Closeable { guard.close(); active.remove(name?.id) }
        }
        try {
            val first = gate.acquire(root,RuntimeWriter(RootLaunch.COMPAT, RuntimeSupervisor.privileged(1)))
            val second = gate.acquire(root,RuntimeWriter(RootLaunch.COMPAT, RuntimeSupervisor.privileged(1)))
            first.close()
            assertEquals(listOf(RootLaunch.COMPAT),active)
            assertThrows(IllegalStateException::class.java) { gate.acquire(root,RuntimeWriter(RootLaunch.CONTAINER, RuntimeSupervisor.privileged(2))) }
            second.close()
            assertTrue(active.isEmpty())
            assertThrows(IllegalStateException::class.java) {
                gate.transition(root) { check(active.size == 1 && active[0] == null); error("模拟失败") }
            }
            assertTrue(active.isEmpty())
            gate.acquire(root,RuntimeWriter(RootLaunch.CONTAINER, RuntimeSupervisor.privileged(2))).use { assertEquals(listOf(RootLaunch.CONTAINER),active) }
            gate.acquire(root,RuntimeWriter("DIRECT")).use { assertEquals(listOf("DIRECT"),active) }
            val lock = File(dir,".runtime.lock")
            assertTrue(lock.delete())
            val marker = File(dir,"marker").apply { writeText("unchanged") }
            java.nio.file.Files.createSymbolicLink(lock.toPath(), marker.toPath())
            assertThrows(IllegalStateException::class.java) { gate.acquire(root,RuntimeWriter("PROOT")) }
            assertEquals("unchanged",marker.readText())
            java.nio.file.Files.delete(lock.toPath())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun onlyGeneratedMappingsAndCommandsPassThrough() {
        val base = File("/data/user/0/com.tanuki.modern.rewrite.workspacecheck/files")
        val root = File(base,"runtime/ubuntu")
        val args = listOf("/opt/node/bin/node","-e","console.log('do not expand')","; touch literal")
        val env = listOf("TERM=xterm-256color","PATH=/opt/node/bin:/bin")
        fun layout(vararg extra:String)=GuestLayout("/data/app/example/lib/arm64",base,root,
            File(base,"workspaces"),listOf("-b","/dev","-b","/proc","-b","/sys","-b","$base/runtime/cli-data:/dsh-data",
                "-b","$base/workspaces:/workspaces")+extra,env,args)
        fun plan(l:GuestLayout)=RootLaunch.plan(l,"com.tanuki.modern.rewrite.workspacecheck",
            NativeRootMode.DROIDSPACES.registration, RootKernel(16383))
        val result=plan(layout("-b","$base/workspaces/项目 A:/mnt/project"))
        assertEquals(listOf("/data/app/example/lib/arm64/libsupervisor.so","/data/app/example/lib/arm64/libdouya-runtime.so",
            "com.tanuki.modern.rewrite.workspacecheck","2","0","项目 A","2")+env+args,result.command)
        assertTrue(result.environment.isEmpty())
        val pkg="com.tanuki.modern.rewrite.workspacecheck"
        fun chroot(pid:Boolean,offline:Boolean=false) =
            RootLaunch.plan(layout(),pkg,NativeRootMode.CHROOT.registration,
                RootKernel(if (pid) 16383 else 8179),offline=offline).command
        assertEquals(listOf("1","0"),chroot(false).slice(3..4))
        assertEquals(listOf("1","32"),chroot(true).slice(3..4))
        assertEquals(listOf("1","48"),chroot(true,true).slice(3..4))
        assertThrows(IllegalArgumentException::class.java) {
            RootLaunch.plan(layout(),pkg,NativeRootMode.DROIDSPACES.registration,RootKernel(8179))
        }
        for (bad in listOf("/data/adb:/root","/proc:/workspaces","$base/workspaces/../state:/mnt/project",
            "$base/state:/opt/node","$base/shared_prefs:/mnt/project","$base/workspaces/.:/mnt/project",
            "$base/userdata/dsh:/dsh-data","$base/userdata/home:/mnt/project","/dev/binder","$base/browser-tools:/opt/tanuki"))
            assertThrows(IllegalArgumentException::class.java) { plan(layout("-b",bad)) }
        assertThrows(IllegalArgumentException::class.java) { plan(layout().copy(argv=listOf("/system/bin/su","-c","id"))) }
        assertThrows(IllegalArgumentException::class.java) { plan(layout().copy(root=File("/data"))) }
    }
}
