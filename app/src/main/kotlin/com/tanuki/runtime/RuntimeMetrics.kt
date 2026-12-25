package com.tanuki.runtime

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class GuestStat(val pid: Int, val parent: Int, val born: Long, val ticks: Long, val resident: Long)

/** 进程名可能包含空格和右括号。只解析数字，不读取命令行、环境变量和用户文件内容。 */
internal fun parseGuestStat(pid: Int, stat: String): GuestStat? {
    if (!stat.startsWith("$pid (")) return null
    val parts = stat.substringAfterLast(") ").split(' ')
    if (parts.size < 22 || parts.first() == "Z") return null
    return GuestStat(pid, parts[1].toIntOrNull() ?: return null, parts[19].toLongOrNull() ?: return null,
        (parts[11].toLongOrNull() ?: return null) + (parts[12].toLongOrNull() ?: return null),
        parts[21].toLongOrNull() ?: return null)
}

/** 通过父子关系覆盖终端 setsid 后另建的前台进程组。已复用的 PID 不纳入。 */
internal fun descendantStats(owners: Map<Int, Long>, stats: List<GuestStat>): List<GuestStat> {
    val result = stats.filter { owners[it.pid] == it.born }.associateByTo(mutableMapOf()) { it.pid }
    do {
        val before = result.size
        for (sample in stats) {
            val parent = result[sample.parent] ?: continue
            if (sample.born >= parent.born) result[sample.pid] = sample
        }
    } while (result.size != before)
    return result.values.toList()
}

internal class GuestCpu {
    private var previous = emptyMap<Pair<Int, Long>, Long>()
    private var at = 0L
    @Synchronized fun percentage(processes: List<GuestStat>, now: Long, hz: Long): Double? {
        val current = processes.associate { (it.pid to it.born) to it.ticks }
        val elapsed = now - at
        val common = current.keys.intersect(previous.keys)
        val delta = common.sumOf { (current.getValue(it) - previous.getValue(it)).coerceAtLeast(0L) }
        if (elapsed <= 0) return null
        at = now
        previous = current
        return when {
            processes.isEmpty() -> 0.0
            common.isEmpty() || hz <= 0 -> null
            else -> 100_000.0 * delta / hz / elapsed
        }
    }
}

internal fun memoryAvailable(context: Context): Long {
    val memory = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
    return memory.availMem
}

internal class GuestMetrics(private val manager: RuntimeManager) {
    private val cpu = GuestCpu()
    @Volatile private var storage: Long? = null
    fun invalidate() { storage = null }

    suspend fun sample(live: List<Child>, refreshStorage: Boolean) = withContext(Dispatchers.IO) {
        val paths = manager.paths
        val context = manager.context
        val owners = live.mapNotNull { it.metricIdentity() }.toMap()
        val processes = if (owners.isEmpty()) emptyList() else descendantStats(owners,
            File("/proc").list().orEmpty().mapNotNull { n ->
                val id = n.toIntOrNull() ?: return@mapNotNull null
                runCatching { parseGuestStat(id, File("/proc/$id/stat").readText()) }.getOrNull()
            })
        if (refreshStorage) storage = runCatching {
            val alias = File(paths.root, paths.linkStore.absolutePath.removePrefix("/"))
            diskUsage(paths.runtime, alias) + diskUsage(paths.engines) + diskUsage(paths.linkStore)
        }.getOrNull()
        val online = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrNull()
        val visible = live.isEmpty() || processes.isNotEmpty()
        RuntimeMetrics(processes.size,
            cpu.percentage(processes, SystemClock.elapsedRealtime(), Os.sysconf(OsConstants._SC_CLK_TCK)).takeIf { visible },
            (processes.sumOf { it.resident } * Os.sysconf(OsConstants._SC_PAGESIZE)).takeIf { visible },
            storage, online, paths.base.usableSpace, memoryAvailable(context))
    }
}

internal data class DeviceFeatures(
    val android: String, val abi: String, val arm64: Boolean, val free: Long, val memory: Long,
    val selinux: String, val namespaces: Map<String, Boolean>, val cgroups: String,
    val overlay: Boolean?, val rootState: String, val kernel: String
) {
    companion object {
        fun inspect(context: Context, root: String): DeviceFeatures {
            val cgroups = when {
                File("/sys/fs/cgroup/cgroup.controllers").exists() -> "v2"
                File("/proc/self/cgroup").canRead() -> "可见"
                else -> "未确认"
            }
            val enforcing = runCatching { File("/sys/fs/selinux/enforce").readText().trim() }.getOrNull()
            val se = when (enforcing) {
                "1" -> "Enforcing"
                "0" -> "Permissive"
                else -> "无权读取"
            }
            val ns = listOf("mnt", "pid", "ipc", "uts", "net", "user", "cgroup").associateWith {
                Files.isSymbolicLink(File("/proc/self/ns/$it").toPath())
            }
            val overlay = runCatching {
                File("/proc/filesystems").readLines().any { it.trim().substringAfterLast('\t') == "overlay" }
            }.getOrNull()
            return DeviceFeatures("Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}",
                Build.SUPPORTED_ABIS.firstOrNull().orEmpty(), "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS,
                context.filesDir.usableSpace, memoryAvailable(context), se, ns, cgroups, overlay, root,
                System.getProperty("os.version").orEmpty())
        }
    }
}
