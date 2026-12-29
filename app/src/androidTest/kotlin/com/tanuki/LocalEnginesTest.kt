package com.tanuki

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/** 仅在已准备好 Ubuntu、Node、合成手机工具和无账号 DSH 的独立测试安装中运行。直接调用指定后端，禁止回退。 */
class LocalEnginesTest {
    @Test fun tawcrootProbe() = probe(EngineLaunchMode.TAWCROOT)
    @Test fun directProbe() = probe(EngineLaunchMode.DIRECT)
    @Test fun prootProbe() = probe(EngineLaunchMode.PROOT)
    @Test fun tawcrootWeb() = web(EngineLaunchMode.TAWCROOT)
    @Test fun tawcrootPty() = terminal(EngineLaunchMode.TAWCROOT)
    @Test fun directPty() = terminal(EngineLaunchMode.DIRECT)
    @Test fun directWeb() = web(EngineLaunchMode.DIRECT)

    @Test fun agentSetupPipe(): Unit = runBlocking {
        requireFixture()
        val request = AgentSetupRequest.load(context, AgentProgram.CODEX, false)
        val leases = LocalAgentLeases(kotlinx.coroutines.sync.Mutex(), this) {}
        withTimeout(20_000) {
            leases.open({}, spawn = { runtime.launcher.spawnAgent(request.program.argv, request) }).use { pipe ->
                val result = com.tanuki.chat.readSetup(pipe.input) { fail() }
                assertTrue(result in listOf("INSTALLED", "MISSING", "AVAILABLE"))
            }
            while (leases.count > 0) delay(50)
        }
    }

    /** 该程序使用官方账号，额外检查实际 ARM64 可执行文件。只执行版本查询，不读取登录态或启动对话。 */
    @Test fun installedAntigravityVersion(): Unit = runBlocking {
        requireFixture()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaAgents") == "prepared")
        val mode = EngineLaunchMode.valueOf(args.getString("bridgeMode") ?: "PROOT")
        val program = """
            const fs = require('node:fs')
            const path = require('node:path')
            const root = path.join(fs.realpathSync(process.env.HOME), '.local/share/douya-cli/ANTIGRAVITY')
            const version = fs.readlinkSync(path.join(root, 'current'))
            if (!/^\d+\.\d+\.\d+$/.test(version)) process.exit(2)
            const modules = path.join(root, version, 'node_modules')
            const command = fs.realpathSync(path.join(modules, '.bin', 'agy'))
            if (!command.startsWith(modules + '/')) process.exit(3)
            const home = fs.mkdtempSync('/tmp/douya-version-')
            try {
              const env = {HOME: home, PATH: process.env.PATH, LANG: 'C.UTF-8', TMPDIR: home}
              const result = require('node:child_process').spawnSync(command, ['--version'], {
                env, cwd: home, encoding: 'utf8', timeout: 18000, maxBuffer: 65536
              })
              if (result.status !== 0) process.exitCode = 4
              else if (!(result.stdout + result.stderr).includes(version)) process.exitCode = 5
              else console.log('AGY_VERSION_OK')
            } finally { fs.rmSync(home, {recursive: true, force: true}) }
        """.trimIndent()
        val child = runtime.launcher.start(runtime.paths.root, listOf("/opt/node/bin/node", "-e", program),
            phoneFiles = true, launchMode = mode)
        val result = withTimeout(30_000) { runtime.launcher.collect(child) }
        assertEquals(mode, child.launchMode)
        assertEquals(0, result.exitCode)
        assertEquals("AGY_VERSION_OK", result.stdout.trim())
    }

    /** 单独准备官方 CLI后，验证 APK 入口、受管 PATH 和真实握手，不登录、不新建模型任务。 */
    @Test fun installedAgentHandshake(): Unit = runBlocking {
        requireFixture()
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaAgents") == "prepared")
        val leases = LocalAgentLeases(kotlinx.coroutines.sync.Mutex(), this) {}
        val mode = InstrumentationRegistry.getArguments().getString("bridgeMode")?.let(EngineLaunchMode::valueOf)
        val names = InstrumentationRegistry.getArguments().getString("programs")?.split(",")
        val programs = names?.map { AgentProgram.valueOf(it) } ?: AgentProgram.entries.filterNot { it == AgentProgram.CUSTOM }
        for (program in programs) {
            withTimeout(60_000) {
                val request = AgentSetupRequest.load(context, program, false)
                leases.open({}, spawn = { runtime.launcher.spawnAgent(program.argv, request) }).use { pipe ->
                    assertEquals(program.name, "INSTALLED", com.tanuki.chat.readSetup(pipe.input) { fail() })
                }
                var selected = EngineLaunchMode.PROOT
                leases.open({}, spawn = {
                    val bridge = AgentSetupRequest.launch(context, program)
                    runtime.launcher.spawnSelectedAgent(program.argv, bridge, mode ?: EngineLaunchMode.PROOT) { selected = it }
                }).use { pipe ->
                    if (mode != null) assertEquals(mode, selected)
                    val timeout = launch(Dispatchers.IO) { delay(40_000); pipe.close() }
                    try {
                        val hello = """{"type":"init"}"""
                        pipe.output.write((hello + "\n").toByteArray())
                        pipe.output.flush()
                        val reply = pipe.input.bufferedReader().readLine() ?: error("未收到 ${program.title} 初始化结果")
                        assertEquals(program.name, "ready", org.json.JSONObject(reply).getString("type"))
                    } finally { timeout.cancel() }
                }
                while (leases.count > 0) delay(50)
            }
        }
    }

    /** 隔离测试环境无账号。仅验证受管官方 CLI 能请求设备码登录，绝不打开或保存地址。 */
    @Test fun codexRequestsLocalBrowser(): Unit = runBlocking {
        requireFixture()
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaAgents") == "prepared")
        val leases = LocalAgentLeases(kotlinx.coroutines.sync.Mutex(), this) {}
        val request = AgentSetupRequest.codexLogin(context)
        assertTrue(runCatching { request.remoteCommand() }.isFailure)
        var requested = false
        withTimeout(45_000) {
            leases.open({}, spawn = { runtime.launcher.spawnAgent(request.program.argv, request) }).use { pipe ->
                val timeout = launch(Dispatchers.IO) { delay(35_000); pipe.close() }
                try {
                    val stop = IllegalStateException("已拦截系统浏览器")
                    try {
                        com.tanuki.chat.readCodexLogin(pipe.input) {
                            requested = true
                            throw stop
                        }
                    } catch (e: IllegalStateException) {
                        if (e !== stop) throw e
                    }
                } finally { timeout.cancel() }
            }
            while (leases.count > 0) delay(50)
        }
        assertTrue(requested)
    }

    @Test fun directSynchronousShell(): Unit = runBlocking {
        requireFixture()
        val script = """
            const cp = require('node:child_process')
            if (cp.execSync('pwd', { encoding: 'utf8' }).trim() !== '/workspaces') process.exit(7)
            if (cp.execFileSync('/bin/pwd', { encoding: 'utf8' }).trim() !== '/workspaces') process.exit(8)
        """.trimIndent()
        val child = runtime.launcher.start(runtime.paths.root, listOf("/opt/node/bin/node", "-e", script),
            phoneFiles = true, launchMode = EngineLaunchMode.DIRECT)
        assertEquals(0, withTimeout(20_000) { runtime.launcher.collect(child) }.exitCode)
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtime get() = (context.applicationContext as TanukiApp).runtime

    private suspend fun requireFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        assertEquals(28, context.applicationInfo.targetSdkVersion)
        // 直接调用装载器的测试同样需要等待冷启动的恢复事务释放环境锁。
        check(withTimeout(60_000) { runtime.awaitInitialized() })
    }

    private fun probe(mode: EngineLaunchMode): Unit = runBlocking {
        requireFixture()
        assertTrue(mode.title, runtime.launcher.probeEngine(mode))
    }

    /** 真实 node-pty 在两个后端都要保留终端输入、客体工作目录与窗口大小。 */
    private fun terminal(mode: EngineLaunchMode): Unit = runBlocking {
        requireFixture()
        val version = InstrumentationRegistry.getArguments().getString("engineVersion") ?: RuntimeManager.DSH
        val entry = RuntimeFailurePolicy().startArguments(version, false, false).first()
        val program = """
            const load = require('node:module').createRequire('$entry')
            const pty = load('node-pty')
            const command = 'read word; printf "result-%s\\n" "${'$'}word"; pwd; stty size'
            const term = pty.spawn('/bin/sh', ['-c', command], {
                cols: 78, rows: 19, cwd: '/workspaces', env: process.env
            })
            let output = ''
            const kill = setTimeout(() => { term.kill(); process.exit(9) }, 8000)
            term.onData(chunk => output += chunk)
            term.onExit(({exitCode}) => {
              clearTimeout(kill)
              if (exitCode !== 0 || !output.includes('result-douya') ||
                  !output.includes('/workspaces') || !output.includes('19 78')) process.exit(8)
              console.log('PTY_OK')
            })
            term.write('douya\r')
        """.trimIndent()
        val child = runtime.launcher.start(runtime.paths.root, listOf("/opt/node/bin/node", "-e", program),
            phoneFiles = true, launchMode = mode)
        val result = withTimeout(20_000) { runtime.launcher.collect(child) }
        assertEquals(0, result.exitCode)
        assertEquals("PTY_OK", result.stdout.trim())
    }

    private fun web(mode: EngineLaunchMode): Unit = runBlocking {
        requireFixture()
        val version = InstrumentationRegistry.getArguments().getString("engineVersion") ?: RuntimeManager.DSH
        val args = RuntimeFailurePolicy().startArguments(version, false, false)
        val child = runtime.launcher.start(runtime.paths.root, listOf("/opt/node/bin/node") + args,
            phoneFiles = true, sessionTools = DshSessionTools(
                checkNotNull(DshStartup.prepare(context, runtime.paths)), DshStartupConfig()
            ), launchMode = mode)
        val endpoint = CompletableDeferred<String>()
        val collect = async(Dispatchers.IO) {
            val result = runtime.launcher.collect(child) { line ->
                if ("dsh web:" in line) Regex("""http://127\.0\.0\.1:\d+/""").find(line)?.let {
                    endpoint.complete(it.value)
                }
            }
            endpoint.completeExceptionally(IllegalStateException("DSH 启动提前退出，代码 ${result.exitCode}"))
        }
        try {
            assertEquals(mode, child.launchMode)
            val url = withTimeout(90_000) { endpoint.await() }
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.instanceFollowRedirects = false
            try { assertTrue(connection.responseCode in 200..399 || connection.responseCode == 401) }
            finally { connection.disconnect() }
            assertTrue(child.process.isAlive)
        } finally {
            child.stop()
            collect.await()
            assertFalse(child.process.isAlive)
        }
    }
}
