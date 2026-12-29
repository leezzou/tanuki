package com.tanuki.chat

import android.system.Os
import com.tanuki.runtime.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Gemini 只信任本次空目录。正式 openProgram 固定挂载整个项目根，改用已注册的免 Root 兼容装载器，
 * 只替换本次命令的项目目录。整段独占环境变更锁，安装、启动、退出仍经正式准入、子进程租约和桥。
 */
internal suspend fun RuntimeManager.geminiWorkPipe(
    run: suspend (AgentPipe, () -> Unit) -> Unit
): Unit = mutation.withLock {
    val program = AgentProgram.GEMINI
    val setup = AgentSetupRequest.launch(context,program)
    val backend = backends.compatible
    val folder = File(context.cacheDir,"gemini-work-" + UUID.randomUUID())
    val failed = AtomicBoolean()
    val leases = LocalAgentLeases(Mutex(),scope) { failed.set(true) }
    val generation = backends.workspaceGeneration.value
    check(setup.chatBridge && !setup.needsNpm && !backend.getCapabilities().privileged)
    check(folder.canonicalFile == folder && folder.mkdir())
    fun identity() = Os.lstat(folder.absolutePath).let { it.st_dev to it.st_ino }
    val initial = identity()
    fun checkEmpty() {
        check(folder.canonicalFile == folder && initial == identity() && folder.list()?.isEmpty() == true)
        check(state.value.remote.usingPhone && permitsExtensionProbe() && !hasLiveChild)
        check(!backends.current.getCapabilities().privileged && generation == backends.workspaceGeneration.value)
    }
    val isolated = object : RuntimeBackend by backend {
        override fun spawn(command: GuestCommand): Child {
            checkEmpty()
            check(command.kind == CommandKind.BRIDGE && command.projects == paths.workspaces)
            return backend.spawn(command.copy(projects = folder))
        }
    }
    try {
        agentAccess.open(null,program,null) {
            leases.open(admit = {
                checkEmpty()
                backends.requireIdle()
                workspaceStorage.requireCanStart()
                check(backend.maintenance.canRunNode())
            }, spawn = { launcher.spawnAgent(program.argv,setup,isolated) })
        }.use { run(it,::checkEmpty) }
    } finally {
        withContext(NonCancellable) {
            withTimeout(30_000) { leases.counts.first { it == 0 } }
            backends.requireIdle()
            // 从不递归清理。若 CLI 意外写入内容，保留目录并让验收失败。
            check(folder.canonicalFile == folder && initial == identity() && folder.delete())
            check(!failed.get())
        }
    }
}
