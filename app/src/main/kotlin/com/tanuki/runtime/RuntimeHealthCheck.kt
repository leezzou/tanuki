package com.tanuki.runtime

/**
 * 空闲环境只执行本机只读检查。不运行用户脚本、启动助手、访问公网或安装依赖。
 * 客体检查当前 Node、基础工具路径和隔离的 Python 子进程。桥接代码只解析语法，不执行。
 */
internal fun guestHealthProgram(processFiles: String, bridgeSyntax: String): String {
    val program = """
        const fs = require('node:fs')
        if (process.platform !== 'linux' || process.arch !== 'arm64' ||
            process.cwd() !== '/workspaces' || process.env.TANUKI_PHONE_FILES) process.exit(2)
        for (const path of ['/workspaces', '/home/tanuki', '/opt/engines'])
            fs.accessSync(path, fs.constants.R_OK | fs.constants.X_OK)
        for (const path of ['/opt/node/bin/npm', '/usr/bin/git', '/usr/bin/python3', '/usr/bin/gcc', '/usr/bin/curl'])
            fs.accessSync(path, fs.constants.X_OK)
        $processFiles
        const child = require('node:child_process').spawnSync('/usr/bin/python3',
            ['-I', '-B', '-S', '-c', 'import os; print(os.uname().machine)'],
            { timeout: 5000, maxBuffer: 4096, encoding: 'utf8' })
        if (child.status !== 0 || child.stdout?.toString().trim() !== 'aarch64') process.exit(3)
        $bridgeSyntax
        process.stdout.write('TANUKI_ENGINE_OK')
    """.trimIndent()
    check(program.toByteArray().size < 125_000) { "本机桥超过单参数长度限制" }
    return program
}

/** 运行实例只检查本机HTTP；环境检查只用于停止状态，不混入安装/迁移命令。 */
internal suspend fun executeRuntimeHealthCheck(
    running: Boolean,
    checkRunning: suspend () -> Unit,
    checkStopped: suspend () -> Unit,
) {
    if (running) checkRunning() else checkStopped()
}

/** 探测可在锁外等待网络，但结果发布必须与停止/替换实例共用同步边界。 */
internal suspend fun probeRunningService(
    owner: Any,
    expectedGeneration: Long,
    generation: () -> Long,
    currentInstance: () -> Boolean,
    probe: suspend () -> Boolean,
    publish: (Boolean) -> Unit,
) {
    if (!synchronized(owner) { generation() == expectedGeneration && currentInstance() }) return
    val healthy = probe()
    synchronized(owner) {
        if (generation() == expectedGeneration && currentInstance()) publish(healthy)
    }
}
