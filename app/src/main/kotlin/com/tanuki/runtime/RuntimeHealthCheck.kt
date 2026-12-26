package com.tanuki.runtime

import java.util.Base64

/** 与普通安装使用同一份工具检查。缺少任何项都会额外输出包名，不允许据此签收。 */
internal fun guestToolProbe(): String {
    val script = RuntimeRequirements.checks(tools = true) + "\necho DOUYA_TOOLS_OK"
    val payload = Base64.getEncoder().encodeToString(script.toByteArray())
    // 不继承交互式 HOME、工作区、npm 配置与凭据。npm 不允许用户和全局配置指向同一个文件。
    return """
        {
            const run = require('node:child_process').spawnSync
            const options = {
                cwd: '/', encoding: 'utf8', maxBuffer: 8192, timeout: 35000,
                env: {
                    PATH: '/opt/node/bin:/usr/bin:/bin', HOME: '/dev/null', LANG: 'C.UTF-8',
                    NODE_DISABLE_COMPILE_CACHE: '1', npm_config_userconfig: '/dev/null',
                    npm_config_globalconfig: '/dev/douya-probe-npmrc', npm_config_cache: '/dev/null',
                    npm_config_logs_max: '0', npm_config_offline: 'true', npm_config_update_notifier: 'false',
                    npm_config_ignore_scripts: 'true'
                }
            }
            const script = Buffer.from('$payload', 'base64').toString('utf8')
            const tools = run('/bin/sh', ['-c', script], options)
            if (tools.error || tools.status !== 0 || tools.stdout !== 'DOUYA_TOOLS_OK\n') process.exit(10)
            const npm = run('/opt/node/bin/npm', ['--version'], {...options, timeout: 10000})
            if (npm.error || npm.status !== 0 || !/^[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?$/.test(npm.stdout.trim())) process.exit(11)
        }
    """.trimIndent()
}

/**
 * 空闲环境只执行本机只读检查。不运行用户脚本、启动助手、访问公网或安装依赖。
 * 客体检查当前 Node、基础工具路径和隔离的 Python 子进程。桥接代码只解析语法，不执行。
 */
@JvmOverloads
internal fun guestHealthProgram(processFiles: String, bridgeSyntax: String, includeTools: Boolean = false): String {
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
        ${if (includeTools) guestToolProbe() else ""}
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
