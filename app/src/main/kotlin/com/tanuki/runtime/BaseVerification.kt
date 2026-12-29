package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

internal enum class BaseStatus { PENDING, CHECKING, VERIFIED, FAILED }

internal class BaseReview(
    val lease: Closeable, val commit: (() -> Unit) -> Unit = { it() }, val inspect: suspend () -> Boolean,
)

/** 组件可启动与首次准备完成分开。只在 IO 线程恢复和签收，界面只观察结果。 */
internal class BaseVerification(
    private val identity: () -> String?,
    private val read: () -> String?,
    private val write: (String) -> Unit,
) {
    private val mutable = MutableStateFlow(BaseStatus.PENDING)
    val status = mutable.asStateFlow()

    fun restore(toolsPassed: Boolean) {
        val matches = toolsPassed && runCatching {
            val saved = read()
            !saved.isNullOrBlank() && saved == identity()
        }.getOrDefault(false)
        mutable.value = if (matches) BaseStatus.VERIFIED else BaseStatus.PENDING
    }

    fun invalidate() { mutable.value = BaseStatus.PENDING }

    fun beginMaintenance() {
        invalidate()
        if (!read().isNullOrEmpty()) write("")
    }

    /** 准入与切换共用环境锁。开始复核后由后端租约保护目录，CLI 和终端仍可用同一后端。 */
    suspend fun inspectExisting(
        mutation: Mutex, retry: Boolean = false, wait: Boolean = true, force: Boolean = false,
        admit: () -> BaseReview?,
    ) {
        // 只有主动检测需要核对已有回执。失败重试和新进程的普通读取沿用有效回执。
        fun needed() = when (status.value) {
            BaseStatus.PENDING -> true
            BaseStatus.FAILED -> retry || force
            BaseStatus.VERIFIED -> force
            BaseStatus.CHECKING -> false
        }
        if (!needed()) return
        // 主动操作不排队到其他维护任务之后。拿到原后端的租约前不清除旧回执。
        if (wait && !force) mutation.lock() else if (!mutation.tryLock()) return
        var locked = true
        try {
            if (!needed()) return
            val review = admit() ?: return
            review.lease.use {
                verify(onChecking = {
                    mutation.unlock()
                    locked = false
                }, commit = review.commit, inspect = review.inspect)
            }
        } finally {
            if (locked) mutation.unlock()
        }
    }

    /** 开机复核不能抢占前台维护。授权仍有效且组件未变时才签收，工具损坏会清除旧回执。 */
    suspend fun verifyForBoot(
        inspect: suspend () -> Boolean, commit: (Boolean, () -> Unit) -> Boolean,
    ): Boolean {
        if (status.value == BaseStatus.CHECKING) return false
        val before = identity() ?: return false
        val passed = inspect()
        currentCoroutineContext().ensureActive()
        val accepted = commit(passed) {
            check(mutable.value != BaseStatus.CHECKING && identity() == before) { "组件已变化，请重新检查" }
            if (!passed) {
                mutable.value = BaseStatus.FAILED
                if (!read().isNullOrEmpty()) write("")
            } else {
                if (read() != before) write(before)
                check(read() == before) { "开机启动结果未能保存" }
                mutable.value = BaseStatus.VERIFIED
            }
        }
        return accepted && passed
    }

    suspend fun verify(
        onChecking: () -> Unit = {}, commit: (() -> Unit) -> Unit = { it() }, inspect: suspend () -> Boolean,
    ) {
        check(mutable.value != BaseStatus.CHECKING) { "正在检查基础环境" }
        mutable.value = BaseStatus.CHECKING
        try {
            onChecking()
            // 重查中断后不可重新使用上一次同版本、同目录的回执。
            if (!read().isNullOrEmpty()) write("")
            val before = checkNotNull(identity()) { "无法确认基础组件，请检查运行环境" }
            check(inspect()) { "本机基础环境检查未通过" }
            currentCoroutineContext().ensureActive()
            check(mutable.value == BaseStatus.CHECKING && before == identity()) { "基础组件已变化，请重新检查" }
            commit {
                write(before)
                check(read() == before) { "本机检查结果未能保存" }
                mutable.value = BaseStatus.VERIFIED
            }
        } catch (cancelled: CancellationException) {
            invalidate()
            throw cancelled
        } catch (failure: Throwable) {
            mutable.value = BaseStatus.FAILED
            throw failure
        }
    }
}

/** 不依赖 APK 版本。变更准备协议时递增首行，工具清单版本与打包的完整桥另行绑定。 */
internal fun baseFingerprint(
    ubuntu: File, node: File, marker: String, version: String, bridge: String, profile: Int,
): String? {
    if (marker.isBlank() || version.isBlank() || bridge.isBlank()) return null
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: String) {
        digest.update(value.toByteArray())
        digest.update(0)
    }
    add("base-v1")
    add(profile.toString())
    add(marker)
    add(version)
    add(bridge)
    // 只记录固定组件的文件身份。普通项目、账号和下载缓存不会影响准备状态。
    fun record(directory: File, name: String): Boolean {
        add(name)
        val file = File(directory, name).toPath()
        if (Files.notExists(file, NOFOLLOW_LINKS)) {
            add("missing")
            return false
        }
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        add("${attrs.fileKey()}:${attrs.size()}:${attrs.lastModifiedTime()}")
        return attrs.isRegularFile
    }
    for (root in listOf(ubuntu, node)) {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return null
    }
    for (path in listOf("usr", "usr/bin", "usr/include", "usr/lib", "usr/lib/aarch64-linux-gnu",
        "var", "var/lib", "var/lib/dpkg", "etc", "etc/ssl", "etc/ssl/certs")) {
        if (Files.isSymbolicLink(File(ubuntu, path).toPath())) return null
    }
    if (!record(ubuntu, ".base-verified") || !record(node, "bin/node") ||
        !record(node, "lib/node_modules/npm/bin/npm-cli.js")) return null
    record(node, "bin/npm")
    record(ubuntu, "var/lib/dpkg/status")
    record(ubuntu, "usr/include/stdio.h")
    record(ubuntu, "usr/lib/aarch64-linux-gnu/libatomic.so.1")
    record(ubuntu, "usr/lib/aarch64-linux-gnu/libstdc++.so.6")
    record(ubuntu, "etc/ssl/certs/ca-certificates.crt")
    for (tool in listOf("git", "curl", "python3", "gcc", "g++", "ssh", "openssl", "rg", "jq",
        "zip", "unzip", "rsync", "file", "less", "patch", "make", "pkg-config", "xz", "xdg-user-dir")) {
        record(ubuntu, "usr/bin/$tool")
    }
    return Base64.getEncoder().encodeToString(digest.digest())
}

internal fun checkedPreparation(
    snapshot: Snapshot, components: ComponentInventory, tools: RequiredToolsStatus,
    status: BaseStatus,
): LocalPreparationAction {
    val action = localPreparationAction(snapshot, components, tools)
    if (action == LocalPreparationAction.TOOLS && components.dshInstalled && snapshot.service == ServiceState.RUNNING) {
        return if (snapshot.webHealthy) LocalPreparationAction.OPEN_CHAT else LocalPreparationAction.HEALTH
    }
    return when (action) {
        LocalPreparationAction.CHOOSE_AGENT, LocalPreparationAction.START, LocalPreparationAction.TOOLS ->
            when (status) {
                BaseStatus.CHECKING -> LocalPreparationAction.BUSY
                BaseStatus.VERIFIED -> action
                else -> LocalPreparationAction.TOOLS
            }
        else -> action
    }
}
