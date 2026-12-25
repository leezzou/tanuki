package com.tanuki.runtime

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** su 的可见性只用于呈现用户主动操作的入口。启动、读取设置、开机广播均不调用授权。 */
internal object RootPermission {
    private val paths = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su")

    private fun helper(context: Context) = File(context.applicationInfo.nativeLibraryDir, RootLaunch.TOOL)
    fun canAsk(context: Context): Boolean = helper(context).canExecute() && paths.any { File(it).canExecute() }

    suspend fun request(context: Context): RootKernel? = withContext(Dispatchers.IO) {
        if (!canAsk(context)) return@withContext null
        val builder = ProcessBuilder(helper(context).absolutePath, context.packageName, "probe")
            .directory(context.filesDir).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("PATH", "/system/bin")
        }
        val child = try { builder.start() } catch (_: java.io.IOException) { return@withContext null }
        try {
            child.outputStream.close()
            val until = android.os.SystemClock.elapsedRealtime() + 40_000L
            while (!child.waitFor(120, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                if (android.os.SystemClock.elapsedRealtime() >= until) return@withContext null
            }
            if (child.exitValue() != 0) return@withContext null
            val result = ByteArray(128)
            val n = child.inputStream.read(result)
            if (n in 1 until result.size) RootKernel.decode(String(result, 0, n, Charsets.US_ASCII)) else null
        } catch (_: java.io.IOException) {
            null
        } finally {
            if (child.isAlive) {
                child.destroy()
                if (!child.waitFor(400, TimeUnit.MILLISECONDS)) child.destroyForcibly()
            }
            child.inputStream.close()
            child.errorStream.close()
        }
    }
}

internal abstract class PrivilegedBackend(
    owner: RuntimeCoordinator, id: String, title: String
) : LinuxBackend(owner, id, title) {
    final override fun restriction(): String? {
        val access = owner.rootAccess
        val kernel = access.kernel
        return when {
            !access.allowed || kernel == null -> "需要本次授权"
            id == RootLaunch.CONTAINER && !kernel.container -> "缺少容器所需的命名空间或根目录切换能力"
            !kernel.chroot -> "内核未通过隔离挂载与降权检查"
            else -> null
        }
    }

    final override fun getCapabilities() = RuntimeCapabilities(
        true, true, false, title, owner.compatible.title, privateProc = owner.rootAccess.kernel?.privateProc == true
    )

    // apt、安装器与登录适配器保留独立的无特权装载器。会话、终端、功能探测在所选客体运行。
    final override fun loader(command: GuestCommand): LinuxBackend = when (command.kind) {
        CommandKind.MAINTENANCE, CommandKind.CLIENT -> owner.compatible
        else -> this
    }

    final override fun plan(layout: GuestLayout): EngineLaunchPlan {
        // 保留本次探测的能力快照。操作期间的授权撤销不能使私有进程目录悄然降级。
        val kernel = checkNotNull(owner.rootAccess.kernel) { "需要本次授权" }
        check(restriction() == null)
        // PRoot 的硬链接存储可能已创建该占位符。只允许使用客体根内的物理目录。
        val dir = File(layout.root, "data").toPath()
        check(!Files.isSymbolicLink(dir)) { "挂载入口被重定向" }
        Files.createDirectories(dir)
        check(Files.isDirectory(dir, NOFOLLOW_LINKS))
        // 完整容器要求独立 PID。兼容模式只使用已通过实测的增强路径，启动失败不降低隔离重试。
        check(owner.rootAccess.allowed && owner.rootAccess.kernel === kernel) { "Root 授权已变化" }
        return RootLaunch.plan(layout, manager.context.packageName, id == RootLaunch.CONTAINER,
            offline = false, privatePid = kernel.privateProc)
    }
}

internal class DroidSpacesBackend(owner: RuntimeCoordinator) :
    PrivilegedBackend(owner, RootLaunch.CONTAINER, "DroidSpaces")

internal class ChrootBackend(owner: RuntimeCoordinator) :
    PrivilegedBackend(owner, RootLaunch.COMPAT, "chroot")
