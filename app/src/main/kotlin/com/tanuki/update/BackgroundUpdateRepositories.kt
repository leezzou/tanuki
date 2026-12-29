package com.tanuki.update

import android.content.Context
import android.os.Build
import kotlinx.coroutines.async
import com.tanuki.BuildConfig
import com.tanuki.runtime.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** 有界、只允许 HTTPS 固定主机的更新元数据读取；不经过 WebView 或 Cookie。 */
internal object UpdateCheckHttp {
    fun fetch(
        initial: String,
        allowedHosts: Set<String>,
        maxBytes: Int,
        followRedirects: Boolean,
        userAgent: String,
        deadline: Long? = null,
        onAddress: (String) -> Unit = {}
    ): String {
        var url = URL(initial)
        val attempts = if (followRedirects) 6 else 1
        repeat(attempts) { redirect ->
            val uri = url.toURI()
            require(
                uri.scheme == "https" && uri.host in allowedHosts && uri.port in setOf(-1, 443) &&
                    uri.rawUserInfo == null && uri.rawFragment == null
            ) { "更新元数据地址不可信" }
            onAddress(url.toString())
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                // 应用清单的新鲜度由仓库的两分钟快照控制，主动刷新不能再命中本机 HTTP 缓存。
                if (deadline != null) {
                    connection.useCaches = false
                    connection.setRequestProperty("Cache-Control", "no-cache")
                }
                connection.connectTimeout = if (deadline == null) BackgroundUpdateChecks.CONNECT_TIMEOUT_MS else remaining(deadline)
                connection.readTimeout = if (deadline == null) BackgroundUpdateChecks.READ_TIMEOUT_MS else remaining(deadline)
                connection.setRequestProperty("Accept", if (deadline == null) "application/json" else "application/atom+xml, application/json")
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("User-Agent", userAgent)
                val code = connection.responseCode
                if (followRedirects && code in setOf(301, 302, 303, 307, 308)) {
                    require(redirect < attempts - 1) { "更新元数据重定向过多" }
                    val location = connection.getHeaderField("Location") ?: error("更新元数据缺少跳转地址")
                    url = URL(url, location)
                    return@repeat
                }
                if (code != 200) throw UpdateHttpError(code)
                val length = connection.contentLengthLong
                require(length <= 0L || length <= maxBytes) { "更新元数据超过大小限制" }
                return connection.inputStream.use { it.readLimited(maxBytes,deadline) }.toString(Charsets.UTF_8)
            } finally {
                connection.disconnect()
            }
        }
        error("更新元数据重定向过多")
    }

    private fun remaining(deadline: Long): Int {
        val remaining = (deadline - System.nanoTime()) / 1_000_000L
        if (remaining <= 0) throw java.net.SocketTimeoutException()
        return remaining.coerceAtMost(4_000L).toInt()
    }

    private fun InputStream.readLimited(limit: Int, deadline: Long?): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(65536)
        while (true) {
            if (deadline != null) remaining(deadline)
            val read = read(buffer)
            if (read < 0) break
            require(out.size() + read <= limit) { "更新元数据超过大小限制" }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/** 手动、前台和定时检查共用请求和快照，只有用户点击下载才交给安装管理器。 */
class ApkUpdateCheckRepository(private val context: Context, private val paths: Paths) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val refresh = ApkRefresh(scope)
    private val mutable = MutableStateFlow(ApkUpdateCheckState())
    val state: StateFlow<ApkUpdateCheckState> = mutable.asStateFlow()
    private val restored = scope.async {
        runCatching {
            val previous = BackgroundUpdateChecks.decodeApk(paths.read(FILE_NAME))
            mutable.value = ApkReleaseLookup.restore(previous,installedIdentity(context),Build.VERSION.SDK_INT)
        }
    }

    fun startCheck(force: Boolean = false) {
        // 还原完成后，同一次点击先发布检查状态。请求和磁盘操作仍由独立的 I/O 作用域完成。
        scope.launch(start = CoroutineStart.UNDISPATCHED) { checkNow(force) }
    }

    suspend fun checkNow(force: Boolean = false): ApkUpdateCheckState {
        restored.await()
        val snapshot = mutable.value
        // 缓存命中不创建共享任务，以免吞掉同时到达的手动刷新。
        if (!snapshot.checking && !ApkReleaseLookup.due(snapshot, System.currentTimeMillis(), force)) return snapshot
        return refresh.run(onStart = {
            mutable.update { it.copy(status = UpdateCheckStatus.CHECKING) }
        }) {
            gate.withLock {
                val previous = mutable.value
                // 通知去重写入可能刚好完成。保留它的版本记录，同时维持本次检查提示。
                if (!previous.checking) mutable.value = previous.copy(status = UpdateCheckStatus.CHECKING)
                val result = try {
                    val identity = installedIdentity(context)
                    val deadline = System.nanoTime() + 9_000_000_000L
                    val preview = context.packageName.endsWith(".workspacecheck") || BuildConfig.DEBUG
                    val candidate = ApkReleaseLookup.lookup(identity,Build.VERSION.SDK_INT,preview) { url ->
                        var tag: String? = null
                        val body = UpdateCheckHttp.fetch(
                            initial = url,
                            allowedHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"),
                            maxBytes = BackgroundUpdateChecks.MAX_APK_METADATA_BYTES,
                            followRedirects = true,
                            userAgent = "Douya-Update/${BuildConfig.VERSION_NAME}",
                            deadline = deadline,
                            onAddress = { address -> AppReleaseManifest.manifestTag(address)?.let { tag = it } }
                        )
                        ReleaseDocument(body,tag)
                    }
                    ApkReleaseLookup.success(identity,candidate,System.currentTimeMillis(),previous)
                } catch (cancelled: CancellationException) {
                    mutable.value = previous.copy(status = snapshot.status)
                    throw cancelled
                } catch (_: NoAppRelease) {
                    ApkUpdateCheckState(
                        status = UpdateCheckStatus.SUCCEEDED, installedVersion = BuildConfig.VERSION_NAME,
                        installedCode = BuildConfig.VERSION_CODE.toLong(), noRelease = true,
                        lastCheckedAt = System.currentTimeMillis()
                    )
                } catch (error: Exception) {
                    BackgroundUpdateChecks.apkFailure(previous, BuildConfig.VERSION_NAME,
                        BuildConfig.VERSION_CODE.toLong(), System.currentTimeMillis(), ApkReleaseLookup.failureMessage(error))
                }
                mutable.value = result
                persist(result)
                result
            }
        }
    }

    /** 同一版本只允许后台通知一次；持久化后进程重启也不会重复提示。 */
    suspend fun claimNotification(version: String): Boolean = gate.withLock {
        val current = mutable.value
        if (!BackgroundUpdateChecks.shouldNotifyApk(current) || current.latestVersion != version) {
            return@withLock false
        }
        val updated = BackgroundUpdateChecks.markApkNotified(current, version)
        mutable.value = updated
        persist(updated)
        true
    }

    private fun persist(state: ApkUpdateCheckState) {
        runCatching { paths.atomic(FILE_NAME, BackgroundUpdateChecks.encodeApk(state)) }
    }

    companion object {
        const val FILE_NAME = "apk-update-check.json"
    }
}

/**
 * DSH 引擎的后台检查入口。
 *
 * 只读取 npmmirror（失败回退官方 npm）元数据并写入 state/dsh-update-check.json；
 * 不下载、不安装、不修改 engines 或 RuntimeManager 的候选版本。
 */
class DshUpdateCheckRepository(private val paths: Paths) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val mutable = MutableStateFlow(
        BackgroundUpdateChecks.rebaseDshSnapshot(
            saved = BackgroundUpdateChecks.decodeDsh(paths.read(FILE_NAME)),
            installedVersion = installedVersion()
        )
    )
    val state: StateFlow<DshUpdateCheckState> = mutable.asStateFlow()
    private var job: Job? = null

    fun startCheck(force: Boolean = false) {
        if (job?.isActive == true) return
        job = scope.launch { checkNow(force) }
    }

    /** 实际安装版本变化时只重算本地可用性；不联网、不复用手动候选、不刷新 lastCheckedAt。 */
    suspend fun syncInstalledVersion(installedVersion: String = installedVersion()) {
        gate.withLock {
            val updated = BackgroundUpdateChecks.rebaseDshSnapshot(mutable.value, installedVersion)
            if (updated == mutable.value) return@withLock
            mutable.value = updated
            persist(updated)
        }
    }

    suspend fun checkNow(force: Boolean = false): DshUpdateCheckState = gate.withLock {
        val now = System.currentTimeMillis()
        val previous = mutable.value
        val installedVersion = installedVersion()
        if (installedVersion.isEmpty()) {
            val inactive = BackgroundUpdateChecks.rebaseDshSnapshot(previous, installedVersion)
            if (inactive != previous) {
                mutable.value = inactive
                persist(inactive)
            }
            return@withLock inactive
        }
        if (!BackgroundUpdateChecks.shouldQuery(now, previous.lastCheckedAt, force)) return@withLock previous
        mutable.value = previous.copy(status = UpdateCheckStatus.CHECKING)
        val result = try {
            withContext(Dispatchers.IO) {
                BackgroundUpdateChecks.evaluateDsh(installedVersion, System.currentTimeMillis(), previous) { registry ->
                    UpdateCheckHttp.fetch(
                        initial = registry.url,
                        allowedHosts = setOf(URI(registry.url).host),
                        maxBytes = BackgroundUpdateChecks.MAX_DSH_METADATA_BYTES,
                        followRedirects = false,
                        userAgent = "Tanuki-DSH-Update-Check/${BuildConfig.VERSION_NAME}"
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            mutable.value = previous
            throw cancelled
        } catch (error: Throwable) {
            previous.copy(
                status = UpdateCheckStatus.FAILED,
                installedVersion = installedVersion,
                available = BackgroundUpdateChecks.isUpdateAvailable(installedVersion, previous.latestVersion),
                lastCheckedAt = System.currentTimeMillis(),
                lastErrorAt = System.currentTimeMillis(),
                lastError = (error.message ?: "DSH 版本检查失败").take(160)
            )
        }
        mutable.value = result
        persist(result)
        result
    }

    /** 手动刷新官方版本列表后同步后台快照；不发起额外请求，旧开始时间不覆盖新后台结果。 */
    suspend fun recordManualLatest(latest: String, startedAt: Long) {
        gate.withLock {
            val updated = BackgroundUpdateChecks.applyManualDsh(
                latest = latest,
                startedAt = startedAt,
                previous = mutable.value,
                installedVersion = installedVersion()
            )
            mutable.value = updated
            persist(updated)
        }
    }

    suspend fun claimNotification(version: String): Boolean = gate.withLock {
        val current = mutable.value
        if (!BackgroundUpdateChecks.shouldNotifyDsh(current) || current.latestVersion != version) {
            return@withLock false
        }
        val updated = BackgroundUpdateChecks.markDshNotified(current, version)
        mutable.value = updated
        persist(updated)
        true
    }

    private fun installedVersion(): String =
        paths.metadata().optString("dsh").takeIf(BackgroundUpdateChecks::isValidVersion).orEmpty()

    private fun persist(state: DshUpdateCheckState) {
        runCatching { paths.atomic(FILE_NAME, BackgroundUpdateChecks.encodeDsh(state)) }
    }

    companion object {
        const val FILE_NAME = "dsh-update-check.json"
    }
}
