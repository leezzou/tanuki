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
    val candidate: AppUpdateAsset? = null, val received: Long = 0, val total: Long = 0, val startedAt: Long = 0) {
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
                val restored = withContext(Dispatchers.IO) {
                    try {
                        val target = File(directory,"update.apk")
                        if (!target.isFile) null else target.also { verify(it,asset) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                if (restored != null && state.value.phase == AppUpdatePhase.IDLE && app.apkUpdateChecks.state.value.candidate == asset) {
                    readyFile = restored
                    mutable.value = AppUpdateState(AppUpdatePhase.READY, "安装包已校验", asset, asset.bytes, asset.bytes)
                }
            }
        }
    }

    fun download() {
        val candidate = app.apkUpdateChecks.state.value.candidate ?: return
        operation(AppUpdateState(AppUpdatePhase.DOWNLOADING, "正在下载豆芽更新", candidate, total = candidate.bytes)) {
            ApkInstallAccess.revoke(app)
            AppUpdatePolicy.requireCompatible(candidate, installedIdentity(app), Build.VERSION.SDK_INT)
            check(directory.mkdirs() || directory.isDirectory) { "不能创建更新缓存目录" }
            // 下载器按来源、强 ETag 和实际摘要决定续传或替换。这里不能提前清空断点。
            val target = File(directory, "update.apk")
            readyFile = null
            var lastNotice = 0L
            try {
                Downloader.applicationUpdates(progress = { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotice >= 100 || done == total) {
                        mutable.value = mutable.value.copy(received = done, total = total)
                        lastNotice = now
                    }
                }).fetch(candidate.url, target, candidate.sha256, candidate.bytes)
                mutable.value = mutable.value.copy(phase = AppUpdatePhase.VERIFYING, message = "正在检查更新文件")
                verify(target, candidate)
                readyFile = target
                mutable.value = AppUpdateState(AppUpdatePhase.READY, "更新已准备好，请点击“安装更新”并在系统中确认", candidate,
                    candidate.bytes, candidate.bytes)
            } catch (e: CancellationException) { throw e }
            catch (error: Throwable) { target.delete(); throw error }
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
            mutable.value = initial.copy(phase = AppUpdatePhase.FAILED, message = "更新未能开始，请保持应用在前台后重试")
            return
        }
        job = scope.launch {
            try { cleanup.join(); withContext(Dispatchers.IO) { withTimeout(1_800_000L) { work() } } }
            catch (_: TimeoutCancellationException) { mutable.value = initial.copy(phase = AppUpdatePhase.FAILED, message = "网络或校验超时，可重试；现有应用与环境未改动") }
            catch (cancelled: CancellationException) {
                mutable.value = if (initial.phase == AppUpdatePhase.VERIFYING && readyFile != null) {
                    initial.copy(phase = AppUpdatePhase.READY, message = "安装已取消，更新包已保留")
                } else initial.copy(phase = AppUpdatePhase.CANCELLED, message = "下载已取消，可稍后继续")
                throw cancelled
            }
            catch (error: Exception) { mutable.value = initial.copy(phase = AppUpdatePhase.FAILED, message = error.message?.take(160) ?: "检查或下载失败，请重试") }
        }
    }

    private suspend fun verify(file: File, candidate: AppUpdateAsset) {
        currentCoroutineContext().ensureActive()
        check(!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isFile && file.canonicalFile.parentFile == directory.canonicalFile && file.length() == candidate.bytes) { "更新文件丢失或长度不符，请重新下载" }
        check(Downloader.hash(file) == candidate.sha256) { "更新文件 SHA-256 不符，请重新下载" }
        currentCoroutineContext().ensureActive()
        val archive = app.packageManager.getPackageArchiveInfo(file.absolutePath, signatureFlags()) ?: error("无法解析更新 APK")
        AppUpdatePolicy.requireArchive(candidate, installedIdentity(app), identity(archive), Build.VERSION.SDK_INT)
    }
}
