package com.tanuki.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update

// 固定白名单的 Linux 开发工具；仅补缺失项，不安装服务端/桌面或后台守护进程。
// 调用方持有 manager.mutation；Node/pnpm 探测由外部既有管线负责，此处不涉及。
internal class RuntimeRequirements(private val manager: RuntimeManager) {
    private val ids = packages

    companion object {
        /** 全量重检与安装共用检查清单。只执行固定客体命令，不能拼入页面参数。 */
        internal fun checks(tools: Boolean): String {
            val libChecks = """
                [ -r /usr/lib/aarch64-linux-gnu/libatomic.so.1 ] || echo libatomic1
                [ -r /usr/lib/aarch64-linux-gnu/libstdc++.so.6 ] || echo libstdc++6
            """.trimIndent()
            val toolChecks = """
                /usr/bin/git --version >/dev/null 2>&1 || echo git
                /usr/bin/curl -q --version >/dev/null 2>&1 || echo curl
                /usr/bin/python3 -I -B -c 'import ssl; import sys' >/dev/null 2>&1 || echo python3
                /usr/bin/python3 -I -B -c 'import venv, ensurepip; ensurepip.version()' >/dev/null 2>&1 || echo python3-venv
                /usr/bin/python3 -I -B -m pip --version >/dev/null 2>&1 || echo python3-pip
                /usr/bin/gcc --version >/dev/null 2>&1 && /usr/bin/g++ --version >/dev/null 2>&1 &&
                  [ -e /usr/include/stdio.h ] || echo build-essential
                /usr/bin/ssh -V >/dev/null 2>&1 || echo openssh-client
                /usr/bin/openssl version >/dev/null 2>&1 || echo openssl
                /usr/bin/rg --version >/dev/null 2>&1 || echo ripgrep
                /usr/bin/jq --version >/dev/null 2>&1 || echo jq
                /usr/bin/zip -v >/dev/null 2>&1 || echo zip
                /usr/bin/unzip -v >/dev/null 2>&1 || echo unzip
                /usr/bin/rsync --version >/dev/null 2>&1 || echo rsync
                /usr/bin/file --version >/dev/null 2>&1 || echo file
                /usr/bin/less --version >/dev/null 2>&1 || echo less
                /usr/bin/patch --version >/dev/null 2>&1 || echo patch
                /usr/bin/make --version >/dev/null 2>&1 || echo make
                /usr/bin/pkg-config --version >/dev/null 2>&1 || echo pkg-config
                /usr/bin/xz --version >/dev/null 2>&1 || echo xz-utils
                [ -x /usr/bin/xdg-user-dir ] || echo xdg-user-dirs
                [ -s /etc/ssl/certs/ca-certificates.crt ] || echo ca-certificates
            """.trimIndent()
            return (if (tools) toolChecks + "\n" else "") + libChecks
        }

        const val PROFILE = 3
        internal val packages = listOf("ca-certificates", "curl", "git", "python3", "python3-venv", "python3-pip", "build-essential", "xz-utils",
            "xdg-user-dirs", "libatomic1", "libstdc++6", "openssh-client", "openssl", "ripgrep", "jq", "zip", "unzip",
            "rsync", "file", "less", "patch", "make", "pkg-config")
    }

    suspend fun inspect(tools: Boolean = true): List<String> = withContext(Dispatchers.IO) {
        val script = checks(tools)
        if (tools) manager.requiredTools.update { it.copy(checked=false) }
        val result = manager.launcher.run(manager.paths.root, listOf("/bin/sh", "-c", script), 60000)
        check(result.exitCode == 0) { "必要组件自检失败：" + Redact.text(result.stderr.ifBlank { "exit=${result.exitCode}" }).takeLast(1200) }
        val missing = result.stdout.lines().map { it.trim() }.filter { it in ids }.distinct()
        if (tools) manager.publishRequiredTools(missing)
        missing
    }

    private suspend fun apt(step: AptStep, args: List<String>, timeout: Long): CommandResult {
        manager.phase(step.label, EnvironmentState.INSTALLING)
        val progress = AptProgress(step) { phase, value ->
            manager.state.update { it.copy(stage = phase.label, phasePercent = value) }
        }
        return try {
            manager.launcher.run(manager.paths.root,
                listOf("/usr/bin/apt-get", "-o", "APT::Status-Fd=2") + args, timeout, onLine = progress::line)
        } finally {
            progress.finish()
        }
    }

    suspend fun ensure(tools: Boolean = true) {
        manager.phase(AptStep.CHECK.label, EnvironmentState.VERIFYING)
        var missing = inspect(tools)
        if (missing.isEmpty()) { manager.event("必要组件检测通过"); return }
        manager.event("缺少必要组件：" + missing.joinToString("、"))
        manager.configureMinimalUbuntu()
        manager.phase(AptStep.CONFIGURE.label, EnvironmentState.INSTALLING)
        val configure = manager.launcher.run(manager.paths.root, listOf("/usr/bin/dpkg", "--configure", "-a"), 600000)
        if (configure.exitCode != 0) {
            val repair = apt(AptStep.REPAIR, listOf("install", "--fix-broken", "-y"), 600000)
            check(repair.exitCode == 0) { "依赖配置修复失败：" + Redact.text(repair.stderr).takeLast(1200) }
            manager.phase(AptStep.CONFIGURE.label, EnvironmentState.INSTALLING)
            val retried = manager.launcher.run(manager.paths.root, listOf("/usr/bin/dpkg", "--configure", "-a"), 600000)
            check(retried.exitCode == 0) { "dpkg 配置修复失败：" + Redact.text(retried.stderr).takeLast(1200) }
        }
        check(apt(AptStep.INDEX, listOf("update"), 900000).exitCode == 0) { "apt update 失败，已保留原环境" }
        val pkgs = missing.joinToString(" ")
        val install = apt(AptStep.PREPARE,
            listOf("install", "-y", "--no-install-recommends", "--reinstall", "--") + missing, 900000)
        check(install.exitCode == 0) { "必要组件安装失败 exit=${install.exitCode}：" + Redact.text(install.stderr + "\n" + install.stdout.takeLast(1500)).takeLast(2500) }
        manager.phase(AptStep.RECHECK.label, EnvironmentState.VERIFYING)
        missing = inspect(tools)
        check(missing.isEmpty()) { "补齐后仍缺少：" + missing.joinToString("、") }
        manager.event("补齐完成：$pkgs")
    }
}
