package com.tanuki.update

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.tanuki.TanukiApp
import com.tanuki.download.Downloader
import com.tanuki.runtime.RuntimeService
import com.tanuki.runtime.ServiceState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

/** 此状态只描述 Tanuki APK，不与 Ubuntu/Node/DSH 的更新状态混用。 */
enum class AppUpdatePhase { IDLE, CHECKING, AVAILABLE, CURRENT, NO_RELEASE, DOWNLOADING, VERIFYING, READY, FAILED, CANCELLED }
data class AppUpdateState(val phase: AppUpdatePhase = AppUpdatePhase.IDLE,
    val message: String = "",
    val candidate: AppUpdateAsset? = null, val received: Long = 0, val total: Long = 0, val startedAt: Long = 0,
    val bytesPerSecond: Long = 0, val lastByteAt: Long = 0) {
    // 卡片与前台通知共用。大包只剩几个字节时，Float 舍入也不能提前显示 100%。
    internal val byteFraction: Float get() = when {
        total <= 0 || received <= 0 -> 0f
        received >= total -> 1f
        else -> (received.toDouble() / total).toFloat().coerceAtMost(0.99999994f)
    }
    val busy: Boolean get() = phase in setOf(AppUpdatePhase.CHECKING, AppUpdatePhase.DOWNLOADING, AppUpdatePhase.VERIFYING)
}

class ApplicationUpdateManager(private val app: TanukiApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(AppUpdateState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    @Volatile private var readyFile: File? = null
    val hasActiveOperation: Boolean get() = job?.isActive == true || state.value.busy
    private val directory get() = AppUpdateFiles.directory(app.cacheDir)

    private val cleanup = scope.launch(Dispatchers.IO) {
        try { AppUpdateFiles.pruneInstalled(app.cacheDir,File(app.applicationInfo.sourceDir)) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* 不可确认时保留安装包，更新检查仍然可用。 */ }
    }

    fun check() = app.apkUpdateChecks.startCheck(force = true)

    // 发现版本只由仓库负责。进程重建时先完整复验现有文件，不重新下载或自动打开安装器。
    init {
        scope.launch {
            cleanup.join()
            // 下载期间发现新版本，待写入结束后再切换。不能遗漏忙碌期间的最后一次变化。
            combine(
                app.apkUpdateChecks.state.map { it.candidate }.distinctUntilChanged(),
                state.map { it.busy }.distinctUntilChanged()
            ) { asset, busy -> asset to busy }.collect { (asset, busy) ->
                if (busy || state.value.busy || state.value.candidate == asset ||
                    app.apkUpdateChecks.state.value.candidate != asset) return@collect
                readyFile = null
                mutable.value = AppUpdateState()
                if (asset == null) return@collect
                val (restored, retained) = withContext(Dispatchers.IO) {
                    try {
                        val target = File(directory, "update.apk")
                        val valid = try {
                            if (!target.isFile) null else target.also { verify(it, asset) }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        valid to if (valid == null) ApkTransfer.retained(asset, target) else 0L
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null to 0L }
                }
                if (state.value.phase != AppUpdatePhase.IDLE || app.apkUpdateChecks.state.value.candidate != asset) return@collect
                if (restored != null) {
                    readyFile = restored
                    mutable.value = AppUpdateState(AppUpdatePhase.READY, "安装包已校验", asset, asset.bytes, asset.bytes)
                } else if (retained > 0) {
                    mutable.value = AppUpdateState(AppUpdatePhase.CANCELLED, "下载已暂停", asset, retained, asset.bytes)
                }
            }
        }
    }

    fun download() {
        val candidate = app.apkUpdateChecks.state.value.candidate ?: return
        val previous = state.value.takeIf { it.candidate == candidate }?.received ?: 0L
        operation(AppUpdateState(AppUpdatePhase.DOWNLOADING, "正在下载豆芽更新", candidate, previous, candidate.bytes)) {
            ApkInstallAccess.revoke(app)
            AppUpdatePolicy.requireCompatible(candidate, installedIdentity(app), Build.VERSION.SDK_INT)
            check(directory.mkdirs() || directory.isDirectory) { "不能创建更新缓存目录" }
            val target = File(directory, "update.apk")
            readyFile = null
            val retained = if (previous == candidate.bytes) previous else ApkTransfer.retained(candidate, target)
            mutable.value = mutable.value.copy(received = retained)
            val meter = ApkTransferMeter()
            var lastNotice = 0L
            var lastCount = -1L
            // 不清空已有完整包或分片。只有同一清单且服务器确认强标识后才会续写。
            ApkTransfer.fetch(candidate, target) { done, total ->
                val now = SystemClock.elapsedRealtime()
                val rate = meter.sample(done, now)
                if (lastCount < 0 || done <= lastCount || now - lastNotice >= 200 || done == total) {
                    mutable.value = mutable.value.copy(received = done, total = total, lastByteAt = now, bytesPerSecond = rate)
                    lastNotice = now
                }
                lastCount = done
            }
            mutable.value = mutable.value.copy(phase = AppUpdatePhase.VERIFYING, message = "正在检查更新文件",
                received = candidate.bytes, bytesPerSecond = 0)
            try {
                verify(target, candidate)
            } catch (e: CancellationException) { throw e }
            catch (error: Exception) {
                // 仅处理刚验证失败的普通文件，网络连接失败不能删除原来的完整安装包。
                if (target.isFile && !java.nio.file.Files.isSymbolicLink(target.toPath()) &&
                    target.canonicalFile.parentFile == directory) target.delete()
                throw error
            }
            currentCoroutineContext().ensureActive()
            readyFile = target
            mutable.value = AppUpdateState(AppUpdatePhase.READY, "请在系统中确认安装", candidate,
                candidate.bytes, candidate.bytes)
        }
    }

    /** 校验完成不等于允许中断真实任务；下载可以后台进行，安装必须等环境空闲。 */
    fun installAllowed(): Boolean {
        val runtime = app.runtime
        return !runtime.hasActiveOperation && !runtime.hasLiveChild && !app.updates.hasActiveOperation &&
            runtime.fileTransfers.state.value.isEmpty() && runtime.state.value.service in
            setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)
    }

    fun prepareInstall(onReady: (Intent) -> Boolean) {
        if (state.value.phase != AppUpdatePhase.READY || !installAllowed()) {
            mutable.value = state.value.copy(message = "请先结束本机任务，安装包已保留")
            return
        }
        val candidate = state.value.candidate?.takeIf { it == app.apkUpdateChecks.state.value.candidate } ?: return
        val file = readyFile ?: return
        operation(AppUpdateState(AppUpdatePhase.VERIFYING, "安装前再次校验更新文件", candidate)) {
            verify(file, candidate)
            check(candidate == app.apkUpdateChecks.state.value.candidate) { "已发现其他版本，请重新检查更新" }
            check(installAllowed()) { "运行环境正在使用，请等任务结束后重试" }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
            val installer = ApkInstallAccess.prepare(app, uri)
            var dispatched = false
            try {
                withContext(Dispatchers.Main.immediate) {
                    mutable.value = AppUpdateState(AppUpdatePhase.READY, "请在系统中确认安装，取消不会清除运行环境", candidate,
                        candidate.bytes, candidate.bytes)
                    if (candidate == app.apkUpdateChecks.state.value.candidate && installAllowed()) {
                        // 校验期间可能离开前台，未实际交付系统时立即释放临时读取权。
                        dispatched = onReady(installer)
                    }
                }
            } finally {
                if (!dispatched) ApkInstallAccess.revokeAsync(app)
            }
        }
    }

    fun installerFailed() {
        ApkInstallAccess.revokeAsync(app)
        mutable.value = state.value.copy(message = "无法打开安装器，请在系统设置中允许豆芽安装未知应用后重试")
    }
    fun cancel() { if (hasActiveOperation) job?.cancel() }

    private fun operation(initial: AppUpdateState, work: suspend () -> Unit) {
        if (hasActiveOperation) return
        mutable.value = initial.copy(startedAt = SystemClock.elapsedRealtime())
        try {
            val intent = Intent(app, RuntimeService::class.java).setAction("APP_UPDATE")
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
        } catch (_: Exception) {
            mutable.value = initial.copy(phase = AppUpdatePhase.FAILED, message = ApkTransferIssue.FOREGROUND.text)
            return
        }
        job = scope.launch {
            try { cleanup.join(); withContext(Dispatchers.IO) { withTimeout(1_800_000L) { work() } } }
            catch (_: TimeoutCancellationException) {
                interrupted(initial, AppUpdatePhase.FAILED, ApkTransferIssue.TIMEOUT)
            } catch (cancelled: CancellationException) {
                interrupted(initial, AppUpdatePhase.CANCELLED)
                throw cancelled
            } catch (error: Exception) {
                interrupted(initial, AppUpdatePhase.FAILED, ApkTransferIssue.from(error))
            }
        }
    }

    /** 等写入者退出后再从磁盘取数，不把界面节流前的旧字节数当成可续传进度。 */
    private suspend fun interrupted(initial: AppUpdateState, phase: AppUpdatePhase, issue: ApkTransferIssue? = null) {
        val asset = initial.candidate ?: return
        val latest = state.value
        if (initial.phase == AppUpdatePhase.VERIFYING && readyFile != null &&
            (phase == AppUpdatePhase.CANCELLED || issue == ApkTransferIssue.BUSY)) {
            mutable.value = AppUpdateState(AppUpdatePhase.READY, "安装包已保留", asset, asset.bytes, asset.bytes)
            return
        }
        // 先切入不可取消的同一调度器，再跨线程读取。返回主线程时仍要发布暂停状态。
        withContext(NonCancellable) {
            val retained = withContext(Dispatchers.IO) {
                runCatching {
                    val file = File(directory, "update.apk")
                    // 停在下载后的二次校验时，文件已经通过下载器的完整摘要检查。继续仍会复验。
                    if (phase == AppUpdatePhase.CANCELLED && latest.phase == AppUpdatePhase.VERIFYING &&
                        file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath()) && file.length() == asset.bytes) asset.bytes
                    else ApkTransfer.retained(asset, file)
                }.getOrDefault(0L)
            }
            mutable.value = initial.copy(phase = phase, received = retained, total = asset.bytes,
                startedAt = latest.startedAt, message = issue?.text ?: "下载已暂停")
        }
    }

    private suspend fun verify(file: File, candidate: AppUpdateAsset) {
        currentCoroutineContext().ensureActive()
        check(!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isFile && file.canonicalFile.parentFile == directory.canonicalFile && file.length() == candidate.bytes) { "更新文件丢失或长度不符，请重新下载" }
        check(Downloader.applicationHash(file) == candidate.sha256) { "更新文件 SHA-256 不符，请重新下载" }
        currentCoroutineContext().ensureActive()
        val archive = app.packageManager.getPackageArchiveInfo(file.absolutePath, signatureFlags()) ?: error("无法解析更新 APK")
        AppUpdatePolicy.requireArchive(candidate, installedIdentity(app), identity(archive), Build.VERSION.SDK_INT)
    }
}
