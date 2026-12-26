package com.tanuki.runtime

import java.util.Base64

/** 缺少共享前提时，换装载器或重复启动助手都无法解决问题。 */
internal class DshPrerequisiteFailure(message: String) : IllegalStateException(message)

/** 与会话在同一客体、同一普通用户下实测。安装候选的检查仍走独立维护事务。 */
internal class DshSessionCheck(private val version: String, range: String?) {
    init { require(version.matches(DshVersions.VERSION)) }

    val script = buildString {
        appendLine("""
            {
                const xdg = require('node:child_process').spawnSync('/usr/bin/xdg-user-dir',
                    ['DOCUMENTS'], {timeout: 30000, stdio: 'ignore'})
                if (xdg.error || xdg.signal || xdg.status !== 0) {
                    // 子进程超时、信号和装载器错误仍可走已允许的兼容回退。只给确定缺失的工具报组件故障。
                    try {
                        if (!require('node:fs').statSync('/usr/bin/xdg-user-dir').isFile()) process.exit(43)
                    } catch (failure) {
                        if (failure.code === 'ENOENT' || failure.code === 'ENOTDIR') process.exit(43)
                    }
                    process.exit(45)
                }
            }
        """.trimIndent())
        if (!range.isNullOrBlank() && range != "未声明") {
            // 包声明只作为数据传入。Direct 仅接受固定的 node -e 入口，不拼入未经编码的声明。
            val bytes = range.toByteArray()
            check(bytes.size <= 16_384) { "DSH 的 Node.js 版本声明过长，请检查安装" }
            val encoded = Base64.getEncoder().encodeToString(bytes)
            appendLine("""
                {
                    const range = Buffer.from('$encoded', 'base64').toString('utf8')
                    try {
                        const req = require('node:module').createRequire('/opt/node/lib/node_modules/npm/package.json')
                        const semver = req('semver')
                        if (!semver.satisfies(process.versions.node, range)) process.exit(42)
                    } catch { process.exit(44) }
                }
            """.trimIndent())
        }
    }

    fun checkResult(result: CommandResult) {
        if (!result.stderr.startsWith("TANUKI_IDENTITY ")) return
        when (result.exitCode) {
            42 -> throw DshPrerequisiteFailure("DSH $version 与当前 Node.js 版本不兼容，请在组件维护中检查版本")
            43 -> throw DshPrerequisiteFailure("工作区工具 xdg-user-dir 未能运行，请检查 Ubuntu 基础组件")
            44 -> throw DshPrerequisiteFailure("无法核对 DSH 的 Node.js 版本要求，请检查 npm 组件")
        }
    }
}

/** 结果只采信本次进程的完整输出。临时文件打开后立即移除目录项，中途停止不留待回收文件。 */
internal object BackgroundDiagnostic {
    const val COUNT = 60
    data class Proof(val at: Long, val pid: Int)

    fun program(processFiles: String) = """
        const fs = require('node:fs')
        $processFiles
        if (process.exitCode) process.exit(process.exitCode)
        const name = '/tmp/douya-background-' + require('node:crypto').randomUUID()
        const fd = fs.openSync(name, 'wx+', 0o600)
        fs.unlinkSync(name)
        let count = 0
        const timer = setInterval(() => {
            const bytes = Buffer.from([++count, Date.now(), process.pid].join(' '))
            if (fs.writeSync(fd, bytes, 0, bytes.length, 0) !== bytes.length) throw Error('write')
            console.log('BACKGROUND_TICK ' + count)
            if (count === $COUNT) {
                clearInterval(timer)
                const saved = Buffer.alloc(bytes.length)
                const size = fs.readSync(fd, saved, 0, saved.length, 0)
                fs.closeSync(fd)
                if (size !== bytes.length || !saved.equals(bytes)) throw Error('read')
                console.log('BACKGROUND_PROOF ' + saved.toString())
            }
        }, 1000)
    """.trimIndent()

    fun verify(result: CommandResult): Proof {
        check(result.exitCode == 0 && result.stderr.startsWith("TANUKI_IDENTITY ")) { "后台自检中断，请检查运行方式后重试" }
        val lines = result.stdout.trimEnd().lines()
        check(lines.size == COUNT + 1 && (1..COUNT).all { lines[it - 1] == "BACKGROUND_TICK $it" }) {
            "后台自检计时记录不完整"
        }
        val proof = Regex("BACKGROUND_PROOF $COUNT ([1-9][0-9]*) ([1-9][0-9]*)").matchEntire(lines.last())
        val at = proof?.groupValues?.get(1)?.toLongOrNull()
        val pid = proof?.groupValues?.get(2)?.toIntOrNull()
        check(at != null && pid != null) { "后台自检未能核对文件写入结果" }
        return Proof(at, pid)
    }
}
