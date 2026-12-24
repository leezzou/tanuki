package com.tanuki.runtime

import java.io.File
import kotlinx.coroutines.CancellationException

internal class EngineProbeCleanupFailure(cause: Exception) : Exception("无法停止兼容性检查进程", cause)

enum class EngineLaunchMode(val title: String) {
    PROOT("PRoot"), TAWCROOT("tawcroot"), DIRECT("Direct");

    companion object {
        val default = TAWCROOT
        fun restore(value: String?) = entries.firstOrNull { it.name == value } ?: default
    }
}

internal data class LaunchEnvironment(val api: Int, val target: Int) {
    fun restriction(mode: EngineLaunchMode): String? = when {
        mode == EngineLaunchMode.TAWCROOT && api < 29 -> "tawcroot 需要 Android 10 或以上"
        mode == EngineLaunchMode.DIRECT && api >= 29 && target >= 29 ->
            "当前 Android 不允许直接执行应用数据目录中的加载器"
        else -> null
    }
}

/** 只在本次请求仍有效、没有发布端点且用户没有停止时允许回退一次。 */
internal fun permitEngineRetry(mode: EngineLaunchMode, published: Boolean, current: Boolean, cancelled: Boolean) =
    mode != EngineLaunchMode.PROOT && !published && current && !cancelled

/** 自检失败可退回兼容模式，取消和无法确认进程退出的情况必须直接交给上层。 */
internal suspend fun verifiedAgentMode(
    preferred: EngineLaunchMode, restriction: String?, probe: suspend () -> Boolean
): EngineLaunchMode {
    if (preferred == EngineLaunchMode.PROOT || restriction != null) return EngineLaunchMode.PROOT
    return try {
        if (probe()) preferred else EngineLaunchMode.PROOT
    } catch (e: CancellationException) { throw e }
    catch (e: EngineProbeCleanupFailure) { throw e }
    catch (_: Exception) { EngineLaunchMode.PROOT }
}

/** 三种加载方式共用同一组由宿主生成的参数，不传入 shell，不重写用户文件。 */
internal data class EngineLaunchPlan(
    val command: List<String>,
    val directory: File,
    val environment: Map<String, String> = emptyMap()
) {
    companion object {
        private val readOnly = setOf("/opt/tanuki", "/opt/tanuki-phone", "/opt/tanuki-startup", "/opt/node", "/opt/pnpm", "/opt/engines", "/opt/download-cache")

        private fun tawcMounts(base: File, binds: List<String>): List<String> = buildList {
            require(binds.size % 2 == 0 && binds.size <= 64)
            val targets = mutableSetOf<String>()
            for (i in binds.indices step 2) {
                require(binds[i] == "-b")
                val spec = binds[i + 1]
                val host = spec.substringBefore(':')
                val guest = spec.substringAfter(':', host)
                require(targets.add(guest))
                // 仅系统入口可以来自应用目录之外，不能把共享存储重映射为工作区或设备。
                if (guest == "/dev" || guest == "/proc" || guest == "/sys") require(guest == host)
                else require(host.startsWith("${base.absolutePath}/"))
                val source = if (guest == "/dev") TawcDevices.directory(base).absolutePath else host
                // 启动解析器容量为 1024，子进程重新执行时保存的绑定表仅有 256 字节。
                require(listOf(source, guest).all { path ->
                    path.startsWith("/") && path.none { it == ':' || it.isISOControl() } && path.toByteArray().size < 256 &&
                        path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
                })
                add("-b")
                add("$source:$guest" + if (guest in readOnly) ":ro" else "")
            }
        }

        fun create(mode: EngineLaunchMode, lib: String, base: File, root: File, workspace: File,
                   binds: List<String>, env: List<String>, args: List<String>, dns: List<String> = emptyList()): EngineLaunchPlan {
            val session = "$lib/libsupervisor.so"
            val guest = listOf("/usr/bin/env", "-i") + env + args
            return when (mode) {
                EngineLaunchMode.PROOT -> EngineLaunchPlan(
                    listOf(session, "$lib/libproot.so", "--link2symlink", "-0", "-r", root.absolutePath) +
                        binds + listOf("-w", "/workspaces") + guest, base)
                // supervisor 已调用 setsid，tawcroot 不再重复创建会话。工作目录通过绑定反向映射。
                EngineLaunchMode.TAWCROOT -> EngineLaunchPlan(
                    listOf(session, "$lib/libtawcroot.so", "-r", root.absolutePath) +
                        tawcMounts(base, binds) + "--" + guest, workspace)
                EngineLaunchMode.DIRECT -> DirectEngine.plan(lib, base, root, workspace, binds, env, args, dns)
            }
        }
    }
}
