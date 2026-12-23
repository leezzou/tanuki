package com.tanuki.runtime

import java.io.File

internal class EngineProbeCleanupFailure(cause: Exception) : Exception("无法停止兼容性检查进程", cause)

enum class EngineLaunchMode(val title: String) {
    PROOT("PRoot"), TAWCROOT("tawcroot"), DIRECT("Direct");

    companion object {
        fun restore(value: String?) = entries.firstOrNull { it.name == value } ?: PROOT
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

/** 三种加载方式共用同一组由宿主生成的参数，不传入 shell，不重写用户文件。 */
internal data class EngineLaunchPlan(
    val command: List<String>,
    val directory: File,
    val environment: Map<String, String> = emptyMap()
) {
    companion object {
        private val readOnly = setOf("/opt/tanuki", "/opt/tanuki-phone", "/opt/tanuki-startup", "/opt/node", "/opt/pnpm", "/opt/engines", "/opt/download-cache")

        private fun tawcMounts(binds: List<String>): List<String> = buildList {
            require(binds.size % 2 == 0 && binds.size <= 64)
            for (i in binds.indices step 2) {
                require(binds[i] == "-b")
                val spec = binds[i + 1]
                val source = spec.substringBefore(':')
                val guest = spec.substringAfter(':', source)
                require(listOf(source, guest).all { path ->
                    path.startsWith("/") && !path.contains(':') && path.length < 1024 &&
                        path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
                })
                // tawcroot 用自己的 IPC 代理处理共享内存名，不能叠加 PRoot 的 /dev/shm 目录。
                if (guest == "/dev/shm") continue
                add("-b")
                add("$source:$guest" + if (guest in readOnly) ":ro" else "")
            }
        }

        fun create(mode: EngineLaunchMode, lib: String, base: File, root: File, workspace: File,
                   binds: List<String>, env: List<String>, args: List<String>): EngineLaunchPlan {
            val session = "$lib/libsupervisor.so"
            val guest = listOf("/usr/bin/env", "-i") + env + args
            return when (mode) {
                EngineLaunchMode.PROOT -> EngineLaunchPlan(
                    listOf(session, "$lib/libproot.so", "--link2symlink", "-0", "-r", root.absolutePath) +
                        binds + listOf("-w", "/workspaces") + guest, base)
                // supervisor 已调用 setsid，tawcroot 不再重复创建会话。工作目录通过绑定反向映射。
                EngineLaunchMode.TAWCROOT -> EngineLaunchPlan(
                    listOf(session, "$lib/libtawcroot.so", "-r", root.absolutePath) +
                        tawcMounts(binds) + "--" + guest, workspace)
                EngineLaunchMode.DIRECT -> {
                    require(args.firstOrNull() == "/opt/node/bin/node")
                    val libraries = listOf("lib/aarch64-linux-gnu", "usr/lib/aarch64-linux-gnu").joinToString(":") { File(root, it).absolutePath }
                    EngineLaunchPlan(listOf(session, File(root, "lib/ld-linux-aarch64.so.1").absolutePath,
                        "--inhibit-cache", "--library-path", libraries) + args, workspace,
                        env.associate { it.substringBefore('=') to it.substringAfter('=') })
                }
            }
        }
    }
}
