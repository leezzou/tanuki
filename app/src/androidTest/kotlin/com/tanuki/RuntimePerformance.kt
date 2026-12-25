package com.tanuki

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** 初始化完成事件与最后一次释放设置锁可能相差数毫秒。只等待空闲启动尾声，不接管真实任务。 */
internal suspend fun lockIdleFixture(manager: RuntimeManager, ticket: Any? = null) {
    val deadline = SystemClock.elapsedRealtime() + 6_000
    while (manager.hasActiveOperation || !manager.mutation.tryLock(ticket)) {
        check(!manager.hasLiveChild && !manager.state.value.operationActive &&
            manager.fileTransfers.state.value.isEmpty() && manager.state.value.remote.usingPhone)
        check(SystemClock.elapsedRealtime() < deadline) { "环境正忙" }
        kotlinx.coroutines.delay(30)
    }
}

/** 只供测试包调用。就算误传隔离标志，也不允许正式包、真机或非 ARM64 模拟器启动。 */
internal fun benchmarkDevice(fixture: String?, pkg: String, debug: Boolean,
                             type: String, hardware: String, abi: String?) =
    fixture == "isolated" && pkg == "com.tanuki.modern.rewrite.workspacecheck" &&
        debug && type == "userdebug" && hardware in setOf("ranchu","goldfish") && abi == "arm64-v8a"

/** 外部耗时从调用后端到进程回收。客体 CPU、峰值内存仅属于主 Node，不能当作整个环境的资源用量。 */
internal object BenchmarkSample {
    private val metrics = setOf("shell","shellHot","files","git","npm","guestMs","nodeUserUs","nodeSystemUs","nodePeakKiB")

    fun parse(text: String): Map<String, Number?> {
        require(text.length in 1..1024)
        val data = JSONObject(text)
        require(data.keys().asSequence().toSet() == metrics)
        return metrics.associateWith { key ->
            if (key == "nodePeakKiB" && data.isNull(key)) return@associateWith null
            val value = data.get(key)
            require(value is Number && value.toDouble() >= 0 && value.toDouble() < 1e12)
            if (key.startsWith("node")) {
                require(value is Int || value is Long)
                require(key != "nodePeakKiB" || value.toLong() > 0)
            }
            value
        }
    }

    // 不合并不同设备、不同传输和不完整的三轮。某轮未能读取 RSS 时整组保留未测。
    fun median(rows: List<Map<String, Number?>>): Map<String, Number?> {
        require(rows.size == 3 && rows.all { it.keys == metrics + setOf("totalMs","startMs") })
        return rows.first().keys.associateWith { name ->
            val numbers = rows.mapNotNull { it[name] }
            if (numbers.size == 3) numbers.sortedBy { it.toDouble() }[1] else null
        }
    }
}

/** 仅调试包的隔离模拟器夹具，无应用入口。直接按注册的后端执行，不更改用户选择、测量缓存或映射。 */
internal class RuntimePerformance(private val context: Context, private val manager: RuntimeManager) {
    private val owner = manager.backends
    private val access = owner.rootAccess
    private val permission get() = access.kernel.takeIf { access.allowed }
    private val engines get() = (EngineLaunchMode.entries.map { it.name } +
        listOf(RootLaunch.COMPAT, RootLaunch.CONTAINER) + owner.backends.map { it.id }).distinct().map(owner::find)

    private fun report(backend: RuntimeBackend, status: String, reason: String? = null,
                       index: Int? = null, values: Map<String, Number?> = emptyMap()) {
        val row = JSONObject().put("version",2).put("transport","app").put("engine",backend.id)
            .put("status",status).put("privateProc",backend.getCapabilities().privateProc)
        if (reason != null) row.put("reason",reason)
        if (index != null) row.put(if (status == "median") "runs" else "run",index)
        values.forEach { (key,value) -> row.put(key,value ?: JSONObject.NULL) }
        // 只输出固定标识和数值，采集方无需读取其他应用或工作区日志。
        Log.i("DOUYA_BENCH",row.toString())
        InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {
            putString("stream","\nDOUYA_BENCH $row\n")
        })
    }

    private fun idle() {
        check(!manager.hasLiveChild && !manager.localStopBusy && !manager.hasPendingAutoRestart &&
            manager.fileTransfers.state.value.isEmpty() && manager.state.value.remote.usingPhone) {
            "请先关闭本机任务、安装、重启、远程连接和文件传输"
        }
        owner.requireIdle()
    }

    suspend fun run(startup: GuestCommand, workload: GuestCommand) = withContext(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        check(benchmarkDevice(args.getString("douyaFixture"),context.packageName,
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE,Build.HARDWARE,Build.SUPPORTED_64_BIT_ABIS.firstOrNull())) { "仅允许隔离的 ARM64 调试模拟器" }
        val request = args.getString("douyaBenchmarkRoot")
        require(request == null || request == "request-once")
        check(withTimeout(60_000) { manager.awaitInitialized() })
        val ticket = Any()
        lockIdleFixture(manager,ticket)
        try {
            idle()
            val skip = when {
                owner.stopped -> "stopped"
                owner.project != null -> "project_mapped"
                !manager.components.baseReady() -> "base_not_ready"
                !Files.isDirectory(manager.paths.workspaces.toPath(), NOFOLLOW_LINKS) -> "workspace_missing"
                else -> null
            }
            if (skip != null) {
                engines.forEach { report(it,"untested",skip) }
                assumeTrue("当前设备不满足测试条件，全部未测",false)
            }
            val preferred = EngineLaunchPreferences.preferredId(context)
            val manual = EngineLaunchPreferences.manual(context)
            var temporary: RootKernel? = null
            try {
                // 常规运行绝不请求 Root。只有测试人员显式指定才进行一次应用内探测，拒绝和撤销不重试。
                val unavailable = when {
                    permission != null -> null
                    request == null -> "root_not_requested"
                    access.status != RootSession.Status.UNASKED -> "root_not_granted"
                    !RootPermission.canAsk(context) -> "root_unavailable"
                    else -> {
                        val proof = RootPermission.request(context)
                        when {
                            proof == null -> "root_not_granted"
                            !proof.chroot -> "kernel_missing"
                            else -> {
                                idle()
                                check(access.status == RootSession.Status.UNASKED)
                                temporary = proof
                                access.complete(proof)
                                null
                            }
                        }
                    }
                }
                withTimeout(600_000) { compare(startup,workload,unavailable) }
            } finally {
                if (temporary != null && permission === temporary) access.disable()
                idle()
                check(!owner.stopped && owner.project == null &&
                    EngineLaunchPreferences.preferredId(context) == preferred &&
                    EngineLaunchPreferences.manual(context) == manual) { "测试期间运行环境设置已变化" }
            }
        } finally { manager.mutation.unlock(ticket) }
    }

    private suspend fun compare(startup: GuestCommand, workload: GuestCommand, unavailable: String?) {
        val allowed = permission
        fun restricted(backend: RuntimeBackend): String? {
            val privileged = backend.getCapabilities().privileged
            if (privileged && allowed == null) return unavailable ?: "root_not_granted"
            if (privileged && permission !== allowed) return "root_revoked"
            if (backend.restriction() != null) return if (privileged) "kernel_missing" else "system_limit"
            if (owner.options().none { it.id == backend.id && it.available }) return "unavailable"
            return null
        }

        val samples = mutableMapOf<RuntimeBackend, MutableList<Map<String,Number?>>>()
        for (backend in engines) {
            idle()
            val reason = restricted(backend) ?: run {
                // 启动检查只读，不写回推荐结果；检查通过也不等于冷机或清空了页缓存。
                val test = backend.probe()
                restricted(backend) ?: if (!test.available || test.elapsedMillis == null) "probe_failed" else null
            }
            if (reason != null) report(backend,"untested",reason)
            else samples[backend] = mutableListOf()
        }
        val order = samples.keys.toList()
        val failed = mutableSetOf<RuntimeBackend>()
        var errors = 0
        repeat(3) { round ->
            for (i in order.indices) {
                val backend = order[(i+round)%order.size]
                if (backend in failed) continue
                idle()
                val reason = restricted(backend)
                if (reason != null) {
                    failed += backend
                    report(backend,"untested",reason)
                    continue
                }
                val row = try {
                    measure(backend,startup,workload)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 未能确认回收时必须立即停止，不能交给下一后端写入。
                    idle()
                    failed += backend
                    val loss = restricted(backend)
                    if (loss == null) errors++
                    report(backend,"untested",loss ?: "workload_failed",round+1)
                    continue
                }
                val rows = samples.getValue(backend)
                rows += row
                report(backend,"sample",index = round+1,values = row)
                if (rows.size == 3) report(backend,"median",index = 3,values = BenchmarkSample.median(rows))
            }
        }
        check(errors == 0) { "基准负载未完成，请核对未测项" }
        assumeTrue("所有后端未测",samples.values.any { it.size == 3 })
    }

    private suspend fun measure(backend: RuntimeBackend, startup: GuestCommand, workload: GuestCommand): Map<String,Number?> {
        suspend fun execute(command: GuestCommand, timeout: Long): Pair<String,Double> {
            // 禁止改用维护入口或其他兼容装载器后将结果标给当前运行方式。
            check(command.kind == CommandKind.BRIDGE && backend is LinuxBackend && backend.loader(command) === backend)
            idle()
            val before = SystemClock.elapsedRealtimeNanos()
            val result = backend.execute(command,timeout)
            val micros = (SystemClock.elapsedRealtimeNanos() - before) / 1000L
            check(result.exitCode == 0)
            return result.stdout.trim() to micros / 1000.0
        }
        val (marker,startMs) = execute(startup,20_000)
        check(marker == "DOUYA_NODE_READY")
        val (data,totalMs) = execute(workload,90_000)
        idle()
        return BenchmarkSample.parse(data) + mapOf("startMs" to startMs,"totalMs" to totalMs)
    }
}
