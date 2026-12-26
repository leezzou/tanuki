package com.tanuki.runtime

import android.content.Context
import android.system.Os
import android.util.AtomicFile
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * DSH 启动期路径缓存的受控配置。
 *
 * 宿主只把经过校验的两个值写入 guest 环境；shim 仍只从 process.env 读取，
 * 不扩大现有环境清理边界。默认开启、30 秒超时；0 表示只靠地址行卸载。
 */
data class DshStartupConfig(
    val enabled: Boolean = true,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    /** 仅在实际注入 --require 时传入 guest；bound=false 时不改变 guest 环境。 */
    fun environment(bound: Boolean = true): List<String> = if (!bound) emptyList() else listOf(
        "TANUKI_DSH_PATH_CACHE=${if (enabled) "1" else "0"}",
        "TANUKI_DSH_PATH_CACHE_TIMEOUT_MS=$timeoutMs",
    )

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val MAX_TIMEOUT_MS = 180_000L
        private val DISABLED_VALUES = setOf("0", "false", "off", "no")

        fun fromEnvironment(getenv: (String) -> String? = { System.getenv(it) }): DshStartupConfig = runCatching {
            val raw = getenv("TANUKI_DSH_PATH_CACHE")?.trim()?.lowercase()
            val enabled = raw == null || raw !in DISABLED_VALUES
            val timeout = getenv("TANUKI_DSH_PATH_CACHE_TIMEOUT_MS")?.trim()?.toLongOrNull()
                ?.takeIf { it in 0..MAX_TIMEOUT_MS } ?: DEFAULT_TIMEOUT_MS
            DshStartupConfig(enabled, timeout)
        }.getOrDefault(DshStartupConfig())
    }
}

/**
 * DSH 启动期只读路径缓存的宿主侧准备。
 *
 * shim 只从 APK 资源复制到应用私有目录，再以只读绑定挂入客体；不改官方 npm 包。
 * 任何准备失败都返回 null，调用方按原生方式启动，不阻塞 DSH。
 */
object DshStartup {
    const val GUEST_DIR = "/opt/tanuki-startup"
    const val SCRIPT_NAME = "path-cache.cjs"
    const val OVERLAY = "douya.patch.yml"
    internal val components = listOf(SCRIPT_NAME, "session-publish.cjs", "session-publish.node",
        OVERLAY, "douya-mcp.mjs", "douya-account.mjs", "douya-plan.mjs", "model-gateway.cjs")

    // 保持安全模式独立；不改已安装的官方包和用户 profile。
    internal fun overlay(arguments: List<String>, normal: Boolean): List<String> {
        if (!normal || arguments.getOrNull(2) != "web" ||
            arguments.drop(3) != listOf("--no-open", "--host", "127.0.0.1", "--port", "0")) return arguments
        return arguments.take(3) + listOf("--patch", "$GUEST_DIR/$OVERLAY") + arguments.drop(3)
    }

    fun directory(paths: Paths) = File(paths.base, "dsh-startup-tools")

    @Synchronized
    fun prepare(context: Context, paths: Paths): File? = runCatching {
        val tools = directory(paths)
        check(!Files.isSymbolicLink(tools.toPath())) { "DSH 启动支持目录被重定向" }
        Files.createDirectories(tools.toPath())
        check(Files.isDirectory(tools.toPath(), LinkOption.NOFOLLOW_LINKS)) { "DSH 启动支持路径不是目录" }
        Os.chmod(tools.absolutePath, 448)
        for (name in components) {
            val script = File(tools, name)
            val path = script.toPath()
            check(Files.notExists(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "DSH 启动组件被重定向" }
            val folder = when (name) {
                "model-gateway.cjs" -> "cli"
                "douya-mcp.mjs" -> "tools"
                else -> "dsh-startup"
            }
            val bytes = context.assets.open("$folder/$name").use { it.readBytes() }
            check(bytes.isNotEmpty()) { "DSH 启动组件为空" }
            if (!script.isFile || script.length() != bytes.size.toLong() || !script.readBytes().contentEquals(bytes)) {
                atomicWrite(script, bytes)
            }
        }
        val address = com.tanuki.chat.ChannelHost.address.toByteArray()
        val endpoint = File(tools,"channel-address")
        if (!endpoint.isFile || Files.isSymbolicLink(endpoint.toPath()) || endpoint.length() != address.size.toLong()
            || !endpoint.readBytes().contentEquals(address)) atomicWrite(endpoint,address)
        File(tools, SCRIPT_NAME)
    }.onFailure {
        android.util.Log.w("TANUKI_RUNTIME", "DSH startup path cache unavailable: ${it.message}")
    }.getOrNull()

    private fun atomicWrite(file: File, bytes: ByteArray) {
        check(listOf(file, File(file.path + ".bak"), File(file.path + ".new")).none { Files.isSymbolicLink(it.toPath()) }) {
            "DSH 启动缓存暂存路径被重定向"
        }
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            // 与浏览器工具一致：只允许应用自身读取，客体经 PRoot root 映射访问。
            Os.fchmod(output.fd, 384)
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
    }
}

/** 只在启动所选会话时附加缓存和文件工具，安装器、终端和其他助手均使用普通客体参数。 */
internal class DshSessionTools(
    private val script: File, private val config: DshStartupConfig
) : GuestSessionTools {
    override fun resolve(root: File, arguments: List<String>, enablePhoneTools: Boolean): GuestSessionTools.Launch? {
        val directory = script.parentFile ?: return null
        if (script.name != DshStartup.SCRIPT_NAME || arguments.firstOrNull() != "/opt/node/bin/node" ||
            !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(script.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val mount = File(root, DshStartup.GUEST_DIR.removePrefix("/")).toPath()
        check(!Files.isSymbolicLink(mount.parent) && !Files.isSymbolicLink(mount)) { "启动支持挂载点被重定向" }
        Files.createDirectories(mount)
        val overlay = File(directory, DshStartup.OVERLAY).toPath()
        val prepared = DshStartup.overlay(arguments, enablePhoneTools &&
            Files.isRegularFile(overlay, LinkOption.NOFOLLOW_LINKS))
        return GuestSessionTools.Launch(
            listOf("-b", "${directory.absolutePath}:${DshStartup.GUEST_DIR}"),
            config.environment() + "TANUKI_DSH_SESSION_LOG=1",
            listOf(arguments.first(), "--require", "${DshStartup.GUEST_DIR}/${DshStartup.SCRIPT_NAME}") + prepared.drop(1)
        )
    }
}
