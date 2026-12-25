package com.tanuki

import com.tanuki.runtime.*
import com.tanuki.storage.DataSnapshots
import com.tanuki.update.UpdateManager
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject

/** 单独创建的 Linux 目录。真实 npm、隔离候选、空账号启动、快照、同版修复与正常启动验收。 */
internal suspend fun exerciseDshRecovery(runtime: RuntimeManager, stage: (String) -> Unit) {
    val update = UpdateManager(runtime)
    val paths = runtime.paths
    suspend fun waitIdle() {
        update.awaitIdle()
        withTimeout(30_000L) { while (runtime.hasActiveOperation) delay(100) }
    }
    suspend fun installOrRepair() = coroutineScope {
        val monitor = launch {
            while (isActive) {
                val s = runtime.state.value
                stage("${s.versionActivity ?: s.update}-${s.service}-${s.download?.received ?: s.bytes}")
                delay(20_000)
            }
        }
        try { waitIdle() } finally { monitor.cancelAndJoin() }
    }
    try {
        update.check()
        waitIdle()
        val release = update.releases.value.first { it.version == runtime.state.value.candidate }
        stage("install-${release.version}")
        update.install(release)
        installOrRepair()
        check(runtime.state.value.update == UpdateState.SUCCESS && runtime.state.value.webHealthy) {
            "首装验收失败 ${runtime.state.value.update} ${runtime.state.value.service}"
        }
        runtime.stop()
        check(runtime.state.value.service == ServiceState.STOPPED && !runtime.hasLiveChild)
        val file = File(paths.home, ".snapshot-test").apply { writeText("初始") }
        val project = File(paths.workspaces, "fixture").apply { writeText("保留") }
        runtime.backends.changes.withDataFiles { DataSnapshots.create(paths) }
        file.writeText("更新")
        stage("snapshot")
        update.restore()
        waitIdle()
        check(runtime.state.value.update == UpdateState.RESTORED_PENDING_CHECK && file.readText() == "初始")
        val record = checkNotNull(paths.read("restore-transaction"))
        val installed = checkNotNull(paths.read("installed.json"))
        check(JSONObject(record).getString("phase") == "switched")
        val bin = File(paths.engines, "${release.version}/node_modules/@deepseek-ai/dsh/lib/bin.js")
        check(bin.isFile && bin.canonicalFile == bin && bin.delete())
        runtime.components.refresh()
        check(!runtime.components.state.value.dshInstalled)
        stage("recheck")
        update.check()
        waitIdle()
        check(runtime.state.value.update == UpdateState.RESTORED_PENDING_CHECK)
        check(!runtime.state.value.permitsLocalClient(runtime.components.state.value, false))
        val same = update.releases.value.single { it.version == release.version }
        stage("repair")
        update.repairProgram(same)
        installOrRepair()
        check(bin.isFile && runtime.components.state.value.dshInstalled)
        check(paths.read("installed.json") == installed && paths.read("restore-transaction") == record)
        check(runtime.state.value.update == UpdateState.RESTORED_PENDING_CHECK && !runtime.hasLiveChild)
        stage("verify")
        runtime.start()
        withTimeout(220_000L) {
            while (runtime.state.value.update != UpdateState.SUCCESS) {
                check(runtime.state.value.service !in setOf(ServiceState.FAILED, ServiceState.INTERRUPTED))
                delay(150)
            }
        }
        check(runtime.state.value.webHealthy && DataSnapshots.restorePhase(paths) == "verified")
        check(file.readText() == "初始" && project.readText() == "保留")
        check(paths.read("update-transaction") == null && runtime.components.state.value.dshInstalled)
        stage("verified-${release.version}")
    } finally {
        withContext(NonCancellable) {
            update.cancel()
            withTimeout(200_000L) { update.awaitIdle() }
        }
    }
}
