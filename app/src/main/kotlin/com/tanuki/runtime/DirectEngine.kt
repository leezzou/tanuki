package com.tanuki.runtime

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Direct 让本机 DSH 或官方 CLI 对话桥的 Node 主进程直启。子命令仍使用同一组客体绑定。 */
internal object DirectEngine {
    private const val LIBS = "direct-arm64"
    private const val LOADER = "ld-linux-aarch64.so.1"
    private val components = listOf(LOADER, "libc.so.6", "libdl.so.2", "libm.so.6", "libpthread.so.0",
        "libresolv.so.2", "librt.so.1", "libutil.so.1")
    private const val PRELOAD = "direct.cjs"
    private val entry = Regex("/opt/engines/[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?/node_modules/@deepseek-ai/dsh/lib/bin\\.js")
    private val physical = setOf("HOME", "DSH_HOME", "TMPDIR", "NODE_COMPILE_CACHE")

    private fun install(context: Context, base: File, asset: String, executable: Boolean = false) {
        val path = File(base, asset).toPath()
        check(Files.notExists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS))
        val bytes = context.assets.open(asset).use { it.readBytes() }
        check(bytes.isNotEmpty())
        // 每次自检均比对 APK 原字节，不能凭文件名、大小或之前写入的版本号信任可执行文件。
        if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == bytes.size.toLong() &&
            (!executable || Files.isExecutable(path)) && Files.readAllBytes(path).contentEquals(bytes)) return
        val temp = Files.createTempFile(path.parent, "direct-", ".tmp")
        try {
            Files.write(temp, bytes)
            android.system.Os.chmod(temp.toString(), if (executable) 320 else 256)
            Files.move(temp, path, ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temp) }
    }

    fun prepare(context: Context, paths: Paths, node: File): List<String> {
        val program = File(node, "bin/node")
        check(program.canonicalFile == File(paths.base.canonicalFile, program.relativeTo(paths.base).path) &&
            program.isFile && program.canExecute()) { "Direct 的 Node.js 不可执行" }
        // 使用 Android 构建的独立 glibc，避免让主进程和 PRoot 子进程混用各自的加载器。
        val directory = File(paths.base, LIBS)
        check(directory.mkdir() || Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        for (name in components) install(context, paths.base, "$LIBS/$name", name == LOADER)
        install(context, paths.base, PRELOAD)
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.getLinkProperties(manager.activeNetwork)?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress }.distinct()
    }

    fun plan(lib: String, base: File, root: File, workspace: File, binds: List<String>,
             env: List<String>, args: List<String>, dns: List<String>): EngineLaunchPlan {
        require(args.firstOrNull() == "/opt/node/bin/node")
        val mounts = linkedMapOf<String, String>()
        require(binds.size % 2 == 0)
        for ((flag, pair) in binds.chunked(2)) {
            require(flag == "-b")
            val host = pair.substringBefore(':')
            val guest = pair.substringAfter(':', host)
            for (path in listOf(host, guest)) {
                require(path.startsWith('/') && path.none { it == ':' || it.isISOControl() } &&
                    path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." })
            }
            require((host == guest && host in setOf("/dev", "/sys", "/proc")) || host.startsWith("${base.path}/"))
            require(mounts.put(guest, host) == null)
        }
        require(mounts["/workspaces"] == workspace.path)
        val ordered = mounts.keys.sortedByDescending { it.length }
        fun translated(path: String): String {
            val mount = ordered.first { path == it || path.startsWith("$it/") }
            return mounts.getValue(mount) + path.removePrefix(mount)
        }

        val guest = env.associate { it.substringBefore('=') to it.substringAfter('=') } +
            mapOf("SHELL" to "/bin/bash", "USER" to "tanuki", "LOGNAME" to "tanuki")
        // 在 Node 引导前传真实路径。预加载脚本负责把应用看到的 cwd、配置和工作区还原成客体名。
        val proot = listOf("$lib/libproot.so", "--link2symlink", "-0", "-r", root.path) + binds
        val config = JSONObject()
            .put("root", root.path).put("proot", JSONArray(proot))
            .put("prootEnv", JSONObject().put("PROOT_LOADER", "$lib/libproot-loader.so")
                .put("PROOT_TMP_DIR", File(base, "proot-tmp").path).put("PROOT_L2S_DIR", File(base, "link-store").path))
            .put("dns", JSONArray(dns)).put("guestEnv", JSONObject(guest))
            .put("mounts", JSONArray(ordered.map { JSONObject().put("host", mounts.getValue(it)).put("guest", it) }))
        val hostEnv = guest.mapValues { (key, value) -> if (key in physical) translated(value) else value } +
            ("TANUKI_DIRECT" to config.toString())

        val direct = File(base, LIBS)
        val libraries = direct.path + ":" + listOf("usr/lib/aarch64-linux-gnu", "lib/aarch64-linux-gnu", "usr/lib", "lib")
            .joinToString(":") { File(root, it).path }
        val command = mutableListOf("$lib/libsupervisor.so", File(direct, LOADER).path,
            "--inhibit-cache", "--library-path", libraries, translated(args.first()), "--require", File(base, PRELOAD).path)
        var rest = args.drop(1)
        if (rest.firstOrNull() == "--require") {
            require(rest[1] == "${DshStartup.GUEST_DIR}/${DshStartup.SCRIPT_NAME}")
            command += listOf("--require", translated(rest[1]))
            rest = rest.drop(2)
        }
        if (rest.firstOrNull() == "-e") {
            require(rest.size == 2 || (rest.size == 4 && rest[2] == "--" &&
                AgentProgram.entries.any { it.name == rest[3] }))
            command += rest
        } else {
            require(rest.isNotEmpty() && entry.matches(rest.first()))
            val standard = listOf(args.first(), rest.first(), "web", "--no-open", "--host", "127.0.0.1", "--port", "0")
            require(rest == standard.drop(1) || (DshStartup.GUEST_DIR in mounts &&
                rest == DshStartup.overlay(standard, true).drop(1)))
            command += translated(rest.first())
            command += rest.drop(1)
        }
        return EngineLaunchPlan(command, workspace, hostEnv)
    }
}
