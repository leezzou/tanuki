package com.tanuki.runtime

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 构造真实的命令与环境，不执行原生程序。 */
class LaunchPlanTest {
    private val pkg = "com.tanuki.modern.rewrite.workspacecheck"
    private val base = File("/data/user/0/$pkg/files")
    private val lib = "/apk/lib"
    private val root = File(base, "runtime/ubuntu")
    private val workspace = File(base, "workspaces")
    private val binds = listOf("-b", "/dev", "-b", "/proc", "-b", "/sys",
        "-b", "$base/runtime/node:/opt/node", "-b", "$base/userdata/home:/home/tanuki",
        "-b", "$base/runtime/cli-data:/dsh-data", "-b", "$workspace:/workspaces")
    private val env = listOf("HOME=/home/tanuki", "DSH_HOME=/dsh-data", "PATH=/opt/node/bin:/bin")
    private val argv = listOf("/opt/node/bin/node", "-e", "fixture", "--", "CODEX")
    private val layout = GuestLayout(lib, base, root, workspace, binds, env, argv)
    private val vars = mapOf(
        "PROOT_LOADER" to "$lib/libproot-loader.so",
        "PROOT_TMP_DIR" to "$base/proot-tmp",
        "PROOT_L2S_DIR" to "$base/link-store",
    )

    @Test fun compatiblePlanIncludesLoaderEnvironmentForAllEntrypoints() {
        for (args in listOf(argv, listOf("/usr/bin/python3", "-I", "-u", "-c", "fixture"),
            listOf("/bin/sh", "-c", "fixture"), listOf("/usr/bin/apt-get", "update"))) {
            val plan = EngineLaunchPlan.proot(layout.copy(argv = args))
            assertEquals(vars, plan.environment)
            assertEquals(listOf("/usr/bin/env", "-i") + env + args, plan.command.takeLast(2 + env.size + args.size))
        }
    }

    @Test fun directUsesTheSameCompatibilityPlanOnlyForItsChildren() {
        val direct = DirectEngine.plan(lib, base, root, workspace, binds, env, argv, emptyList())
        val config = JSONObject(direct.environment.getValue("TANUKI_DIRECT"))
        val child = config.getJSONObject("prootEnv")
        val expected = EngineLaunchPlan.proot(layout)
        assertEquals(expected.environment, child.keys().asSequence().associateWith { child.getString(it) })
        assertTrue(vars.keys.none { it in direct.environment })
        assertEquals("/opt/node/bin:/bin", direct.environment["PATH"])
    }

    private val ordinary = BackendRegistration("another-loader", RuntimeSupervisor.APP)
    private val tracking = mapOf("DOUYA_GUEST_BOOT" to "42", "DOUYA_GUEST_LEASE" to "$base/.runtime.lock")
    private val defaults = mapOf("PATH" to "/system/bin")

    @Test fun arbitraryRegisteredNamesCanPassAHostPlanButNeverInheritOrReplaceSupervisorData() {
        val guest = mutableMapOf("FIXTURE" to "planned")
        val args = mutableListOf("$lib/libsupervisor.so", "$lib/libnext.so", "one argument")
        val plan = EngineLaunchPlan(args, workspace, guest)
        val pb = plan.processBuilder(lib, ordinary, root) { 42 }
        guest["FIXTURE"] = "changed"
        args[1] = "$lib/${RootLaunch.TOOL}"
        assertEquals(workspace, pb.directory())
        assertEquals(listOf("$lib/libsupervisor.so", "$lib/libnext.so", "one argument"), pb.command())
        assertEquals(defaults + tracking + ("FIXTURE" to "planned"), pb.environment())
        val original = EngineLaunchPlan(pb.command(), workspace)
        for (key in tracking.keys + "LD_PRELOAD" + "LD_LIBRARY_PATH") {
            assertThrows(IllegalArgumentException::class.java) {
                original.copy(environment = mapOf(key to "unexpected")).processBuilder(lib, ordinary, root) { 42 }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { plan.processBuilder(lib, ordinary, root) { 42 } }
        assertThrows(IllegalArgumentException::class.java) {
            original.copy(command = listOf("/other/supervisor", "$lib/libnext.so")).processBuilder(lib, ordinary, root) { 42 }
        }
    }

    @Test fun ordinaryHostEnvironmentsAreIndependentOfGuestCommandsAndLoaderNames() {
        val plans = listOf(EngineLaunchPlan.proot(layout), EngineLaunchPlan.tawcroot(layout),
            DirectEngine.plan(lib, base, root, workspace, binds, env, argv, emptyList()))
        for (plan in plans) {
            val pb = plan.processBuilder(lib, ordinary, root) { 42 }
            assertEquals(plan.command, pb.command())
            assertEquals(plan.directory, pb.directory())
            assertEquals(defaults + plan.environment + tracking, pb.environment())
        }
        val compatible = plans.first()
        assertEquals(vars + tracking + defaults, compatible.processBuilder(lib, ordinary, root) { 42 }.environment())
        assertEquals(tracking + defaults, plans[1].processBuilder(lib, ordinary, root) { 42 }.environment())
        val native = plans.last().processBuilder(lib, ordinary, root) { 42 }.environment()
        assertEquals("/opt/node/bin:/bin", native["PATH"])
        assertEquals("$base/userdata/home", native["HOME"])
        assertFalse(native.keys.any { it.startsWith("PROOT_") })
    }

    @Test fun kernelAndUserspacePlansKeepDistinctSystemMountsAndTheSameProject() {
        val project = listOf("-b", "$workspace/example:/mnt/project")
        val storage = listOf("-b", "$base/shared-memory:/dev/shm") + binds.drop(6)
        val request = GuestLaunch(layout.copy(binds = project), File(base, "guest-tmp"), File(base, "link-store"), storage)
        val kernelLayout = request.privateMounts()
        val appLayout = request.userSpaceMounts()
        assertEquals(project + listOf("-b", "$base/guest-tmp:/tmp") + storage, kernelLayout.binds)
        assertEquals(project + binds.take(6) + listOf("-b", "$base/guest-tmp:/tmp",
            "-b", "$base/link-store:$base/link-store") + storage, appLayout.binds)
        assertTrue(EngineLaunchPlan.tawcroot(appLayout).command.contains("$base/tawc-dev:/dev"))
        for (entry in NativeRootMode.entries) {
            val registered = entry.registration
            val kernel = RootKernel(16383)
            val plan = RootLaunch.plan(kernelLayout, pkg, registered, kernel)
            assertEquals("example", plan.command[5])
            // 原生组件按固定白名单挂载，删除虚拟挂载请求不应改变任何特权参数。
            assertEquals(RootLaunch.plan(appLayout, pkg, registered, kernel), plan)
            val builder = plan.processBuilder(lib, registered, root) { error("特权入口不能使用普通进程锁") }
            assertEquals(defaults, builder.environment())
            assertEquals(plan.command, builder.command())
        }
    }

    @Test fun nativeEntryRequiresTheRegisteredProtocolAndNeverConsumesHostOverrides() {
        val registered = NativeRootMode.DROIDSPACES.registration
        val plan = RootLaunch.plan(layout, pkg, registered, RootKernel(16383))
        fun reject(candidate: EngineLaunchPlan, backend: BackendRegistration = registered) {
            assertThrows(IllegalArgumentException::class.java) {
                candidate.processBuilder(lib, backend, root) { error("拒绝前不能写入普通监护参数") }
            }
        }
        reject(plan, ordinary)
        reject(plan, NativeRootMode.CHROOT.registration)
        reject(plan, BackendRegistration("future", RuntimeSupervisor.privileged(3)))
        reject(plan.copy(environment = mapOf("PATH" to "/not-system")))
        reject(plan.copy(directory = workspace))
        reject(plan.copy(command = plan.command.toMutableList().apply { set(1, "/other/${RootLaunch.TOOL}") }))
        reject(plan.copy(command = plan.command.toMutableList().apply { set(2, "other.package") }))
        reject(EngineLaunchPlan.proot(layout))
    }
}
