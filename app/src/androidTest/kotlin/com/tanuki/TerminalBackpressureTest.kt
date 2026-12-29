package com.tanuki

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.tools.LocalTerminal
import com.tanuki.tools.LocalTerminals
import com.tanuki.tools.TerminalFeed
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只在指定的空闲无 DSH 测试盘运行。停读真实显示队列，用独立标记确认客体已读到按键。 */
class TerminalBackpressureTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun tabAndResizeWhileOutputIsBlocked(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("terminalMode").orEmpty()
        assumeTrue(args.getString("douyaFixture") == "isolated" && mode.isNotEmpty())
        check(mode in setOf("TAWCROOT", "DIRECT", "PROOT"))
        check(benchmarkDevice("isolated", context.packageName,
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull()))
        val runtime = (context.applicationContext as TanukiApp).runtime
        check(runtime.awaitInitialized())
        lockIdleFixture(runtime)
        try {
            val owner = runtime.backends
            val previous = EngineLaunchPreferences.snapshot(context)
            check(!previous.uncertain && !owner.stopped && !owner.rootAccess.allowed && owner.project == null)
            requireFixture(runtime)
            val backend = owner.find(mode)
            val caps = backend.getCapabilities()
            check(!caps.privileged && backend.restriction() == null)
            check(caps.terminalEngine == if (mode == "DIRECT") owner.compatible.title else backend.title)
            // 与受管 CLI 测试共用相同的生产终端路径。夹具持有宿主互斥锁，独立计数，绝不改启动偏好。
            val leases = LocalAgentLeases(Mutex(), runtime.scope) {}
            val terminals = LocalTerminals(runtime.scope) {
                leases.open({}, spawn = { runtime.launcher.terminal(backend) })
            }
            val tmp = runtime.paths.guestTmp
            check(tmp.canonicalFile == tmp && Files.isDirectory(tmp.toPath(), NOFOLLOW_LINKS))
            val scratch = File(tmp, "pty-test-" + UUID.randomUUID())
            Os.mkdir(scratch.path, OsConstants.S_IRWXU)
            fun identity() = Os.lstat(scratch.path).let { it.st_dev to it.st_ino }
            val original = identity()
            val result = try {
                withTimeout(60_000) {
                    val tab = terminals.create(83, 29)
                    try {
                        check(leases.count == 1)
                        exercise(tab, scratch)
                    } finally { terminals.close(tab.id) }
                }
            } finally {
                withContext(NonCancellable) {
                    terminals.closeAll()
                    withTimeout(30_000) { leases.counts.first { it == 0 } }
                    check(scratch.canonicalFile == scratch && identity() == original)
                    for (name in listOf("count", "blocked", "received", "done", "drainDenied")) {
                        Files.deleteIfExists(File(scratch, name).toPath())
                    }
                    Files.delete(scratch.toPath())
                    check(Files.notExists(scratch.toPath(), NOFOLLOW_LINKS) && terminals.list().isEmpty())
                    check(previous == EngineLaunchPreferences.snapshot(context))
                    requireFixture(runtime)
                }
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("terminalBackpressure", "mode=$mode pty=" + caps.terminalEngine + " $result cleaned")
            })
        } finally { runtime.mutation.unlock() }
    }

    private fun requireFixture(runtime: RuntimeManager) {
        val state = runtime.state.value
        check(runtime.components.baseReady() && !runtime.components.state.value.dshInstalled)
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(Files.notExists(File(runtime.paths.state, "installed.json").toPath(), NOFOLLOW_LINKS))
        check(!runtime.hasLiveChild && !state.operationActive && state.service == ServiceState.STOPPED)
        check(state.remote.usingPhone && !state.remote.connected)
        check(runtime.terminals.list().isEmpty() && runtime.fileTransfers.state.value.isEmpty())
        runtime.backends.requireIdle()
    }

    private suspend fun exercise(tab: LocalTerminal, scratch: File): String {
        // 每个 4 KiB 块独立编号，逐包核对 ASCII 内容和位置，不在失败信息中打印终端原文。
        val expected = buildString(1024 * 1024) {
            repeat(256) { append(it.toString().padStart(4, '0').repeat(1024)) }
        }
        val feed = tab.attach()
        check(feed.receive()["type"] == "snapshot")
        // 命令只含固定脚本及测试生成的 UUID。替换交互 Shell，避免退出时多一份提示符或覆盖退出码。
        tab.write(feed, "cd /tmp/" + scratch.name + " && exec /usr/bin/python3 -IBS -c \"$client\" || exit 80\n")
        val initial = StringBuilder()
        while (!initial.endsWith("\u001earmed\u001e")) {
            val event = feed.receive()
            check(event["type"] == "output") { "测试程序未就绪" }
            initial.append(event["data"] as String)
            check(initial.length <= 16 * 1024)
        }
        // LocalTerminal 单次发送最多等 3 秒。此区间内不得读取、替换或取消 feed。
        var queued = 0
        val result = withTimeoutOrNull(2_300) {
            tab.write(feed, "g")
            awaitFlag(scratch, "blocked")
            queued = written(scratch)
            check(queued in 32_769 until expected.length) { "未建立有效背压，客体写出 $queued 字节" }
            val start = SystemClock.elapsedRealtimeNanos()
            tab.resize(feed, 103, 39)
            tab.write(feed, "\t")
            awaitFlag(scratch, "received")
            val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1000
            check(tab.info()["state"] == "running" && Files.notExists(File(scratch, "done").toPath(), NOFOLLOW_LINKS))
            "written=$queued observedUs=$micros"
        } ?: error(if (queued == 0) "停读期间未确认 PTY 堵塞" else "客体已写出 $queued 字节，停读期间未收到 Tab 或新尺寸")
        verifyOutput(feed, expected)
        check(tab.info()["exitCode"] == 37 && Files.isDirectory(File(scratch, "done").toPath(), NOFOLLOW_LINKS))
        val denied = Files.isDirectory(File(scratch, "drainDenied").toPath(), NOFOLLOW_LINKS)
        return "$result drainDenied=$denied bytes=" + expected.length + " exit=37"
    }

    private suspend fun awaitFlag(scratch: File, name: String) {
        val marker = File(scratch, name).toPath()
        while (!Files.isDirectory(marker, NOFOLLOW_LINKS)) delay(5)
    }

    private fun written(scratch: File): Int {
        val fd = Os.open(File(scratch, "count").path,
            OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            val data = ByteArray(4)
            val stat = Os.fstat(fd)
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink.toLong() == 1L && stat.st_size == 4L)
            check(Os.read(fd, data, 0, 4) == 4)
            return ByteBuffer.wrap(data).int
        } finally { Os.close(fd) }
    }

    private suspend fun verifyOutput(feed: TerminalFeed, expected: String) {
        var offset = 0
        while (true) {
            val event = feed.receive()
            if (event["type"] == "state") {
                check(event["writable"] == false && (event["info"] as Map<*, *>)["exitCode"] == 37)
                check(offset == expected.length && feed.receiveCatching().isClosed)
                return
            }
            check(event["type"] == "output")
            val part = event["data"] as String
            check(part.length in 1..16_384 && expected.regionMatches(offset, part, 0, part.length)) {
                val same = part.commonPrefixWith(expected.substring(offset, minOf(offset + part.length, expected.length))).length
                "输出前缀 " + (offset + same) + " 字节一致，后续数据不符合预期"
            }
            offset += part.length
        }
    }

    // 等从端实际不可写才允许宿主发 Tab。读键和取尺寸都在继续输出前完成，标记不经过显示队列。
    private val client = """
        import errno, os, select, sys, termios, tty
        payload = b''.join((b'%04d' % n)*1024 for n in range(256))
        tty.setraw(0)
        assert os.get_terminal_size(0) == (83, 29)
        os.write(1, b'\x1earmed\x1e')
        assert select.select([0], [], [], 15)[0] and os.read(0, 1) == b'g'
        rest = memoryview(payload)
        os.set_blocking(1, False)
        while rest:
            try:
                rest = rest[os.write(1, rest):]
            except BlockingIOError:
                if not select.select([], [1], [], .25)[1]:
                    break
        os.set_blocking(1, True)
        assert rest
        with open('count', 'xb') as f:
            f.write((len(payload) - len(rest)).to_bytes(4, 'big'))
        os.mkdir('blocked')
        assert select.select([0], [], [], 5)[0] and os.read(0, 1) == b'\t'
        assert os.get_terminal_size(0) == (103, 39)
        assert not select.select([], [1], [], .05)[1]
        os.mkdir('received')
        while rest:
            rest = rest[os.write(1, rest):]
        # 一些 Android 测试环境允许读写 PTY，但拒绝等待从端排空。宿主始终逐字节核对全部输出与退出状态。
        try:
            termios.tcdrain(1)
        except termios.error as error:
            if error.args[0] != errno.EACCES:
                raise
            os.mkdir('drainDenied')
        os.mkdir('done')
        sys.exit(37)
    """.trimIndent()
}
