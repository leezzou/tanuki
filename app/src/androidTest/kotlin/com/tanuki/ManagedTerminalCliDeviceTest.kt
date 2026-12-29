package com.tanuki

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.tools.LocalTerminals
import com.tanuki.tools.TerminalFeed
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import org.junit.Assume.assumeTrue
import org.junit.Test

private val versionChecks = setOf(AgentProgram.CODEX, AgentProgram.CLAUDE)

private fun privateDirectory(file: File) {
    check(Files.isDirectory(file.toPath(), NOFOLLOW_LINKS) && file.canonicalFile == file)
    check(Os.lstat(file.path).st_mode and 0x1ff == OsConstants.S_IRWXU)
}

/** 只核对本机受管安装器的公开版本和入口。发现同名用户命令时拒绝执行。 */
private class ExpectedEntry(val program: AgentProgram, val version: String) {
    val name = program.argv.single()

    fun checkedPath(home: File): String {
        check(AgentUpgrade.valid(version))
        val root = ".local/share/douya-cli/${program.name}"
        val base = File(home, root)
        check(base.canonicalFile == base && Os.readlink(File(base, "current").path) == version)
        val modules = File(base, "$version/node_modules")
        val bin = File(modules, ".bin")
        check(bin.canonicalFile == bin)
        val cli = File(bin, name)
        val target = Os.readlink(cli.path)
        val relative = when (program) {
            AgentProgram.CODEX -> "@openai/codex/vendor/aarch64-unknown-linux-musl/bin/codex"
            AgentProgram.CLAUDE -> if (target == "../@anthropic-ai/claude-code-linux-arm64-musl/claude")
                "@anthropic-ai/claude-code-linux-arm64-musl/claude" else "@anthropic-ai/claude-code-linux-arm64/claude"
            AgentProgram.GEMINI -> "@google/gemini-cli/bundle/gemini.js"
            AgentProgram.OPENCODE -> if (target == "../opencode-linux-arm64-musl/bin/opencode")
                "opencode-linux-arm64-musl/bin/opencode" else "opencode-linux-arm64/bin/opencode"
            AgentProgram.QWEN -> "@qwen-code/qwen-code/cli-entry.js"
            AgentProgram.GOOSE -> "goose"
            AgentProgram.PI -> "pi/pi"
            AgentProgram.ANTIGRAVITY -> "antigravity"
            AgentProgram.CUSTOM -> error("自定义 CLI 不属于受管入口")
        }
        val file = File(modules, relative)
        check(target == "../$relative" && cli.canonicalFile == file && file.isFile && file.canExecute())
        check(Os.lstat(file.path).st_nlink == 1L)
        return "/home/tanuki/$root/$version/node_modules/$relative"
    }
}

/** 多助手测试盘专用。全程持有宿主空闲锁，按后端开独立 PTY，不切换偏好、不启动 DSH。 */
class ManagedTerminalCliDeviceTest {
    @Test fun installedCommandsOnRegularBackends(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("douyaTerminalCli") == "installed")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(benchmarkDevice("isolated", context.packageName,
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull()))
        val runtime = (context.applicationContext as TanukiApp).runtime
        check(runtime.awaitInitialized())
        val owner = runtime.backends
        lockIdleFixture(runtime)
        try {
            check(runtime.components.baseReady() && runtime.state.value.remote.usingPhone && !runtime.hasLiveChild)
            check(runtime.state.value.service == ServiceState.STOPPED && !runtime.state.value.operationActive)
            check(runtime.terminals.list().isEmpty() && runtime.fileTransfers.state.value.isEmpty())
            check(!owner.rootAccess.allowed && !owner.stopped && owner.project == null)
            owner.requireIdle()
            val previous = EngineLaunchPreferences.snapshot(context)
            val root = File(runtime.paths.home, ".local/share/douya-cli")
            check(root.canonicalFile == root)
            val versions = AgentProgram.entries.filterNot { it == AgentProgram.CUSTOM }.mapNotNull { agent ->
                val dir = File(root, agent.name)
                val current = File(dir, "current")
                check(dir.canonicalFile == dir)
                if (Files.notExists(current.toPath(), NOFOLLOW_LINKS)) null else agent to Os.readlink(current.path)
            }.toMap()
            check(versions.keys.containsAll(versionChecks)) { "需要已通过官方安装器安装 Codex 和 Claude Code 的测试盘" }
            for (mode in EngineLaunchMode.entries) {
                val backend = owner.find(mode.name)
                check(!backend.getCapabilities().privileged && backend.restriction() == null)
                val leases = LocalAgentLeases(Mutex(), runtime.scope) {}
                val terminals = LocalTerminals(runtime.scope) {
                    leases.open({}, spawn = { runtime.launcher.terminal(backend) })
                }
                try {
                    checkManagedTerminal(runtime, versions, terminals, leases.counts)
                    check(EngineLaunchPreferences.snapshot(context) == previous)
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                        putString("managedTerminal", "${mode.name} commands=${versions.size} versions=2 cleaned")
                    })
                } finally {
                    terminals.closeAll()
                    withContext(NonCancellable) {
                        withTimeout(45_000L) { leases.counts.first { it == 0 } }
                        owner.requireIdle()
                    }
                }
            }
        } finally { runtime.mutation.unlock() }
    }
}

private suspend fun TerminalFeed.untilMarker(marker: String): String {
    val buffer = StringBuilder()
    while (buffer.indexOf(marker) < 0) {
        val event = receive()
        check(event["type"] == "output") { "终端校验提前结束" }
        buffer.append(event["data"] as String)
        check(buffer.length <= 16 * 1024)
    }
    return buffer.toString()
}

/** 冷装时走真实选择入口。多后端测试使用同一终端协议和装载器，仅独立管理标签与进程租约。 */
internal suspend fun checkManagedTerminal(
    runtime: RuntimeManager, versions: Map<AgentProgram, String>,
    terminals: LocalTerminals = runtime.terminals, counts: StateFlow<Int> = runtime.localAgentCounts
) = withContext(Dispatchers.IO) {
    check(versions.keys.any { it in versionChecks } && counts.value == 0 && terminals.list().isEmpty())
    val entries = versions.map { (program, version) -> ExpectedEntry(program, version) }
    val paths = entries.associateWith { it.checkedPath(runtime.paths.home) }
    val temp = runtime.paths.guestTmp
    check(temp.isDirectory && temp.canonicalFile == temp)
    val scratch = File(temp, "cli-test-" + UUID.randomUUID())
    check(scratch.mkdir())
    fun identity() = Os.lstat(scratch.path).let { it.st_dev to it.st_ino }
    val original = identity()
    var folder: File? = null
    try {
        withTimeout(240_000L) {
            val tab = terminals.create(108, 28)
            try {
                val feed = tab.attach()
                check(feed.receive()["type"] == "snapshot")
                tab.write(feed, "stty -echo && test \"\$PWD\" = /workspaces && test \"\$HOME\" = /home/tanuki " +
                    "&& printf '\\036ready\\036' || exit 60\n")
                feed.untilMarker("\u001eready\u001e")
                // 版本自检只在本次创建的空目录运行，避免加载项目配置、账号、登录状态和历史。
                tab.write(feed, "cd /tmp/${scratch.name} || exit 61\n" +
                    "export HOME=\"\$PWD\" TMPDIR=\"\$PWD\" CODEX_HOME=\"\$PWD\" CLAUDE_CONFIG_DIR=\"\$PWD\" " +
                    "DISABLE_AUTOUPDATER=1 CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 NO_COLOR=1\n" +
                    "[[ \":\$PATH:\" != *'/node_modules/.bin:'* ]] || exit 62\n")
                for ((entry, path) in paths) {
                    val name = entry.name
                    tab.write(feed, "p=\$(command -v $name) && r=\$(/usr/bin/readlink -f -- \"\$p\") && " +
                        "printf '\\036path\\036%s\\036%s\\036end\\036' \"\$p\" \"\$r\" || exit 63\n")
                    val output = feed.untilMarker("\u001eend\u001e")
                    val fields = output.substringAfter("\u001epath\u001e").substringBefore("\u001eend\u001e").split('\u001e')
                    check(fields.size == 2 && fields[1] == fields[0]) { "$name 的终端入口被重定向" }
                    val directory = fields[0].removeSuffix("/$name")
                    check(directory.matches(Regex("/tmp/douya-pty-[0-9a-f]{32}")) && fields[0] == "$directory/$name")
                    val bin = File(temp, directory.substringAfterLast('/'))
                    privateDirectory(bin)
                    val launcher = File(bin, name)
                    check(Files.isRegularFile(launcher.toPath(), NOFOLLOW_LINKS))
                    val info = Os.lstat(launcher.path)
                    check(info.st_nlink == 1L && info.st_mode and 0x1ff == (OsConstants.S_IRUSR or OsConstants.S_IXUSR))
                    // 核对入口固定的规范目标。只取结果标记，不输出启动器内容或文件路径。
                    tab.write(feed, "/usr/bin/grep -Fq -- '$path' \"\$p\" && printf '\\036target\\036' || exit 65\n")
                    feed.untilMarker("\u001etarget\u001e")
                    check(folder == null || folder == bin)
                    folder = bin
                    val profile = File(scratch, ".local/share/douya-terminal/${entry.program.name}")
                    check(Files.notExists(profile.toPath(), NOFOLLOW_LINKS))
                    if (entry.program !in versionChecks) continue
                    // 先核对解析结果，再通过裸命令调用，绝不把同名的用户命令当作测试替身。
                    tab.write(feed, "$name --version 2>/dev/null && [[ \$HOME = \"\$PWD\" && \$CODEX_HOME = \"\$PWD\" " +
                        "&& \$CLAUDE_CONFIG_DIR = \"\$PWD\" ]] && printf '\\036version\\036' || exit 64\n")
                    val version = feed.untilMarker("\u001eversion\u001e")
                    privateDirectory(checkNotNull(profile.parentFile))
                    privateDirectory(profile)
                    check(Regex("(?<![\\d.])${Regex.escape(entry.version)}(?![\\d.])").containsMatchIn(version)) {
                        "$name 终端版本与已装清单不符"
                    }
                }
                check(checkNotNull(folder).list()?.toSet() == entries.map { it.name }.toSet())
                tab.write(feed, "exit 0\n")
                while (true) {
                    val event = feed.receive()
                    if (event["type"] == "output") continue
                    check(event["type"] == "state" && (event["info"] as Map<*, *>)["exitCode"] == 0)
                    break
                }
            } finally { terminals.close(tab.id) }
        }
    } finally {
        withContext(NonCancellable) {
            withTimeout(45_000L) { counts.first { it == 0 } }
            runtime.backends.requireIdle()
            check(Files.isDirectory(scratch.toPath(), NOFOLLOW_LINKS) && identity() == original)
            RuntimeManager.deleteTree(scratch)
            check(Files.notExists(scratch.toPath(), NOFOLLOW_LINKS))
        }
    }
    check(Files.notExists(checkNotNull(folder).toPath(), NOFOLLOW_LINKS)) { "终端退出后仍保留受管入口" }
}
