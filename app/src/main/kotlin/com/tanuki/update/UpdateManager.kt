package com.tanuki.update

import com.tanuki.runtime.*
import com.tanuki.storage.DataSnapshots
import com.tanuki.storage.SnapshotFormat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class Release(val version: String, val integrity: String, val source: String, val node: String, val notes: String, val verified: Boolean)

/** 获得独占租约后才进入恢复。旧监护者或离线复核占用时保留原状态及全部文件。 */
internal suspend fun restorePrivateSnapshot(paths: Paths, changes: RuntimeChanges, state: MutableStateFlow<Snapshot>) {
    changes.withDataFiles {
        val before = state.value
        state.update { it.copy(update = UpdateState.RESTORING, failedOperation = null) }
        try {
            val version = DataSnapshots.restore(paths)
            changes.invalidateWorkspace()
            state.update {
                if (version == null) it.copy(update = before.update, stage = "本机私有数据已恢复", error = "", failure = null)
                else it.copy(dsh = version, update = UpdateState.RESTORED_PENDING_CHECK, error = "", failure = null)
            }
        } catch (error: Throwable) {
            // 未进入切换的错误不把已有 CLI、终端锁死。日志缺损或准备记录仍在时不猜测目录归属。
            val safe = DataSnapshots.canResumeAfterRejectedRestore(paths)
            if (!safe) changes.invalidateWorkspace()
            state.update { it.copy(
                update = if (safe || before.update == UpdateState.RESTORED_PENDING_CHECK) before.update
                    else UpdateState.RECOVERY_REQUIRED,
                failedOperation = before.failedOperation
            ) }
            throw error
        }
    }
}

class UpdateManager(
    private val manager: RuntimeManager,
    /** 手动检查成功时同步后台快照；携带开始时间，旧结果不得覆盖较新的后台结果。 */
    private val onCheckCompleted: suspend (String, Long) -> Unit = { _, _ -> }
) {
    val releases = MutableStateFlow<List<Release>>(emptyList())
    @Volatile private var job: Job? = null
    @Volatile private var foreground = false
    private var latestCheck: Job? = null
    private val querying = MutableStateFlow<Job?>(null)
    internal val checkingLatest = querying.map { it != null }
    val hasActiveOperation: Boolean get() = job?.isActive == true
    fun cancel() { job?.cancel() }
    private fun keepForeground():Boolean = try {
        manager.context.startForegroundService(android.content.Intent(manager.context,RuntimeService::class.java).setAction("KEEPALIVE"));true
    }catch(t:Throwable){manager.fail(t);manager.state.update { it.versionStep(UpdateState.FAILED) };false}
    suspend fun awaitIdle() { job?.join() }
    /** 前台查询不抢启动锁。已有会话继续使用原引擎，服务停止并释放环境后才会切换。 */
    @Synchronized fun onForeground() {
        foreground = true
        if (job?.isActive == true) return
        latestCheck?.cancel()
        latestCheck = manager.scope.launch {
            if (!manager.awaitInitialized()) return@launch
            val current = manager.state.value.dsh
            if (!current.matches(DshVersions.VERSION)) return@launch
            val checkedAt = System.currentTimeMillis()
            val query = coroutineContext.job
            ensureActive()
            querying.value = query
            val release = try {
                OfficialDsh.latest()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                manager.state.update { OfficialDsh.publish(it, current, null) }
                manager.event("官方 DSH 最新版检查失败，保留当前版本：" + Redact.text(error.message.orEmpty()).take(160))
                return@launch
            } finally {
                querying.compareAndSet(query, null)
            }
            ensureActive()
            try { onCheckCompleted(release.version, checkedAt) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { manager.event("DSH 更新检查记录未能保存") }
            ensureActive()
            manager.state.update { OfficialDsh.publish(it, current, release) }
            if (!OfficialDsh.newer(release, current)) return@launch
            manager.event("发现官方 DSH ${release.version}，将在本机服务停止且环境空闲时自动更新")
            while (isActive && foreground && manager.state.value.dsh == current) {
                if (idle() && !manager.hasActiveOperation && beginAutomaticUpdate(release, current, checkedAt)) break
                delay(2_000)
            }
        }
    }

    @Synchronized fun onBackground() {
        foreground = false
        latestCheck?.cancel()
    }

    internal fun idle() = !manager.backends.stopped &&
        manager.components.verification.status.value != BaseStatus.CHECKING &&
        OfficialDsh.idle(manager.state.value, manager.hasLiveChild,
            manager.hasPendingAutoRestart, manager.fileTransfers.state.value.isNotEmpty())

    /** 与手动安装、恢复共用任务和取消入口；后台只取消等待，不中断已开始的事务。 */
    @Synchronized private fun beginAutomaticUpdate(release: Release, current: String, checkedAt: Long): Boolean {
        if (!foreground || job?.isActive == true || !idle()) return false
        job = manager.scope.launch {
            if (!manager.mutation.tryLock()) return@launch
            try {
                if (!manager.versionGate.tryEnter()) return@launch
                try {
                    if (!foreground || !idle() || manager.state.value.dsh != current) return@launch
                    if (!OfficialDsh.canUseJournals(manager.paths.read("update-transaction"),
                            manager.paths.read("restore-transaction"))) return@launch
                    val install = try { manager.backends.dshInstallTarget() }
                    catch (_: DshInstallUnavailable) { return@launch }
                    if (!keepForeground()) return@launch
                    installLatestWhenIdle(release, current, checkedAt, install)
                } finally { manager.versionGate.exit() }
            } finally { manager.mutation.unlock() }
        }
        return true
    }

    private suspend fun installLatestWhenIdle(
        release: Release, current: String, checkedAt: Long, install: DshInstallTarget,
    ) {
        val batch = manager.batches.register(currentCoroutineContext().job)
        manager.state.update { it.copy(updateBatch = batch, update = UpdateState.STAGING, stage = "校验官方 DSH 最新版",
            failedOperation = null, error = "", failure = null, download = null, bytes = 0, total = -1) }
        try {
            // 长时间等待用户停止服务后重新取标签，不把旧检查结果当作最新发布。
            val target = if (System.currentTimeMillis() - checkedAt in 0..60_000L) release else OfficialDsh.latest()
            if (!OfficialDsh.newer(target, current)) {
                manager.state.update { it.copy(update = UpdateState.CURRENT, candidate = target.version, stage = "无需升级 DSH") }
                return
            }
            manager.backends.requireIdle()
            val paths = manager.paths
            val components = manager.components
            check(paths.metadata().optString("dsh") == current && DshVersions.isLockVerified(paths.engines, current)) {
                "当前 DSH 依赖锁异常，请先修复原版本"
            }
            components.refresh(false)
            install.requireReady()
            check(components.state.value.dshInstalled) { "当前 DSH 尚未安装" }
            manager.state.update { it.copy(candidate = target.version, stage = "准备官方 DSH ${target.version}") }
            install.prepare(target.node, activate = true)
            manager.installEngine(target.version, target.integrity) { candidate ->
                manager.state.update { it.copy(update = UpdateState.TESTING, stage = "检查 DSH ${target.version} 隔离启动") }
                test(target.version, candidate)
            }
            val previous = paths.metadata()
            check(previous.optBoolean("ready") && previous.optString("dsh") == current) { "当前版本已更改，未切换 DSH" }
            check(DshVersions.isLockVerified(paths.engines, target.version)) { "新版 DSH 依赖锁校验失败" }
            currentCoroutineContext().ensureActive()
            // 沿用手动切换的原子元数据与私有快照机制，保留旧程序，绝不为更新主动启动或停止服务。
            components.checkDshNodeCompatibility(target.version)
            manager.backends.changes.withDataFiles {
                DshSwitch.apply(previous, target.version,
                    snapshot = {
                        manager.state.update { it.copy(update = UpdateState.BACKUP, stage = "保存升级前的数据快照") }
                        val snapshot = DataSnapshots.create(paths)
                        // 写入失败时还会调用同一个 write 回滚，必须在进入写入流程前完成交接。
                        manager.batches.beginCommit(batch, currentCoroutineContext().job)
                        snapshot.name
                    },
                    write = {
                        manager.state.update { state -> state.copy(update = UpdateState.SWITCHING, stage = "切换 DSH 版本") }
                        paths.atomic("installed.json", it.toString())
                    })
            }
            manager.state.update { it.copy(update = UpdateState.SUCCESS, dsh = target.version,
                stage = "DSH 已更新到 ${target.version}，已保留旧程序和数据快照") }
            manager.event("DSH 已更新到 ${target.version}，下次启动生效")
        } catch (cancelled: CancellationException) {
            manager.state.update { it.copy(update = UpdateState.AVAILABLE, stage = "DSH 自动更新已取消") }
            throw cancelled
        } catch (error: Exception) {
            manager.fail(error, "dsh-update")
            manager.state.update { it.copy(update = UpdateState.FAILED, stage = "DSH 自动更新未完成，保留原版") }
            manager.event("DSH 自动更新未完成，保留原版")
        } finally {
            manager.components.refresh()
            manager.state.update { it.copy(download = null, phasePercent = null, bytes = 0, total = -1) }
        }
    }

    fun check() = checkVersions { registry() }

    private fun registry(): JSONObject {
        val connection = URL("https://registry.npmjs.org/@deepseek-ai%2Fdsh").openConnection() as HttpURLConnection
        connection.connectTimeout = 20000; connection.readTimeout = 20000; connection.instanceFollowRedirects = false
        return try {
            check(connection.responseCode == 200) { "官方版本检查 HTTP ${connection.responseCode}" }
            val bytes = connection.inputStream.use { it.readBytesLimited(8 * 1024 * 1024) }
            JSONObject(bytes.toString(Charsets.UTF_8))
        } finally { connection.disconnect() }
    }

    @Synchronized internal fun checkVersions(fetch: suspend () -> JSONObject) {
        if (job?.isActive == true) return
        job = manager.scope.launch {
            if (!manager.awaitInitialized()) return@launch
            // 与切换/卸载共用版本窄锁：检查期间不会改写 installed.json，也不会读到正在删除的 engines。
            // 锁顺序固定为先环境 mutation、后 versionGate；本检查只取 versionGate，不与启动/安装抢占。
            manager.versionGate.withLock {
                val startedAt = System.currentTimeMillis()
                val retryId = manager.beginOperationRetry(::check)
                val owner = currentCoroutineContext().job
                val batch = manager.batches.register(owner)
                manager.state.update { it.versionStep(UpdateState.CHECKING).copy(updateBatch = batch, stage = "获取官方 DSH 版本列表", error = "", failure = null, download = null, bytes = 0, total = -1, phasePercent = null) }
                try {
                    val (metadata, candidate, list) = try {
                        val metadata = fetch()
                        owner.ensureActive()
                        val candidate = metadata.getJSONObject("dist-tags").getString("latest")
                        val versions = metadata.getJSONObject("versions")
                        val ordered = versions.keys().asSequence().filter { it.matches(DshVersions.VERSION) }
                            .sortedWith { a,b -> VersionOrder.compare(b,a) }.toList()
                        val current = DshVersions.reinstallVersion(manager.paths.engines,manager.paths.metadata())
                        val list = DshVersions.listed(ordered, current, candidate).map { version ->
                            val item = versions.getJSONObject(version); val dist = item.getJSONObject("dist")
                            val source = dist.getString("tarball")
                            require(URL(source).protocol == "https" && URL(source).host == "registry.npmjs.org")
                            Release(version, dist.getString("integrity"), source, item.optJSONObject("engines")?.optString("node", "未声明") ?: "未声明",
                                "官方 npm 发行版；详细变更请查阅官方仓库。${if ('-' in version) "预发布版本。" else ""}", File(manager.paths.engines, "$version/.web-verified").exists())
                        }
                        Triple(metadata, candidate, list)
                    } finally {
                        // 同步读取不会随协程取消而中断。发布结果和报告失败前都要与同批取消决出先后。
                        manager.batches.beginCommit(batch, owner)
                    }
                    releases.value = list
                    try { onCheckCompleted(candidate, startedAt) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Throwable) { }
                    manager.paths.atomic("releases.json", metadata.toString())
                    manager.state.update { it.versionStep(if (candidate == it.dsh) UpdateState.CURRENT else UpdateState.AVAILABLE)
                        .copy(candidate = candidate, stage = "官方版本列表已更新") }
                    manager.event("官方 npm 版本检查完成：$candidate")
                    manager.completeOperationRetry(retryId)
                } catch (cancelled: CancellationException) {
                    manager.state.update { it.versionStep(UpdateState.UNCHECKED).copy(stage = "版本检查已取消，可重新获取") }
                    manager.recordOperationFailure(retryId, cancelled = true)
                    throw cancelled
                } catch (t: Throwable) {
                    manager.fail(t, "dsh-check")
                    manager.state.update { it.versionStep(UpdateState.CHECK_FAILED).copy(stage = "官方版本获取失败，可重试") }
                    manager.recordOperationFailure(retryId)
                }
            }
        }
    }
    private fun cachedRelease(version: String): Release {
        val metadata=JSONObject(manager.paths.read("releases.json") ?: error("请先检查官方版本列表"))
        val item=metadata.getJSONObject("versions").getJSONObject(version)
        val dist=item.getJSONObject("dist")
        val source=dist.getString("tarball")
        require(URL(source).protocol=="https" && URL(source).host=="registry.npmjs.org")
        return Release(version,dist.getString("integrity"),source,item.optJSONObject("engines")?.optString("node") ?: "未声明","官方 npm 发行版",false)
    }
    private fun requireFirstInstall() {
        val paths = manager.paths
        check(SnapshotFormat.stateText(paths.state, "installed.json") == null &&
            SnapshotFormat.directory(paths.data) && SnapshotFormat.directory(paths.dshData) &&
            paths.dshData.list()?.isEmpty() == true) { "现有会话缺少版本信息，已保留数据；请恢复匹配元数据" }
    }

    private fun pendingSwitch(): String {
        val paths = manager.paths
        check(DataSnapshots.restorePhase(paths) in setOf(null, "verified")) { "请先完成中断的数据恢复" }
        val journal = checkNotNull(SnapshotFormat.stateJson(paths.state, "update-transaction")) { "没有中断的更新事务" }
        check(journal.opt("phase") == "switching") { "此事务不在切换阶段，可重新选择版本" }
        val version = checkNotNull(SnapshotFormat.stateJson(paths.state, "installed.json")?.let(SnapshotFormat::version))
        check(version == journal.opt("candidate")) { "当前版本尚未切换，请恢复匹配快照或重试安装" }
        return version
    }

    /** 在环境锁内申请启动。只有接纳后才释放锁等待本次服务，不等待其他请求带来的进程。 */
    private fun startVerification(expectedGeneration: Long): Long =
        checkNotNull(manager.startForUpdate(expectedGeneration)) {
            when {
                manager.backends.stopped -> DSH_ENVIRONMENT_STOPPED
                !manager.components.state.value.dshInstalled -> "当前版本的 DSH 程序不完整，请先修复同版程序"
                else -> "服务状态已变化，请重新检查当前版本"
            }
        }

    private suspend fun finishVerifiedSwitch(version: String, attempt: Long) {
        withTimeout(200_000) { manager.state.first { it.service != ServiceState.STARTING } }
        check(version == pendingSwitch()) { "当前版本已改变，请重新检查" }
        manager.commitVerifiedUpdate(attempt) {
            manager.paths.deleteState("update-transaction")
            check(SnapshotFormat.stateText(manager.paths.state, "update-transaction") == null)
        }
    }

    @Synchronized fun install(release: Release, reinstall: Boolean = false) {
        val expectedGeneration = manager.startRequestGeneration()
        if (job?.isActive == true || manager.state.value.update.protectsData || !keepForeground()) return
        job = manager.scope.launch {
            if (!manager.awaitInitialized()) return@launch
            var staging: String? = null
            val retryId = manager.beginOperationRetry { install(release, reinstall) }
            try {
                val attempt = manager.mutation.withLock {
                    if (manager.rejectLocalAgentMutation()) {
                        manager.completeOperationRetry(retryId)
                        return@launch
                    }
                    // 先于下载和写日志复核，排队时可能刚刚完成恢复。拒绝不接管其他事务。
                    if (!manager.canActivateDsh()) {
                        manager.completeOperationRetry(retryId)
                        return@launch
                    }
                    check(manager.state.value.service !in setOf(ServiceState.RUNNING, ServiceState.STARTING, ServiceState.STOPPING) && !manager.hasLiveChild) { "请确认停止服务后再安装，可能中断任务" }
                    manager.backends.requireIdle()
                    val install = installerOrRefuse(retryId) ?: return@launch
                    val old=manager.paths.metadata()
                    val hasMetadata=File(manager.paths.state,"installed.json").exists()
                    check(!hasMetadata || old.optBoolean("ready") && old.has("ubuntu") && old.has("node") && old.has("dsh")) { "安装元数据不完整，已保留会话；请恢复匹配元数据" }
                    val previous=old.optString("dsh")
                    if(hasMetadata) {
                        check(VersionOrder.compare(release.version,previous)>=0) { "现有数据由 DSH $previous 使用过；安装旧版前需恢复该版本的匹配数据快照" }
                    } else requireFirstInstall()
                    if (reinstall) {
                        check(DshVersions.reinstallVersion(manager.paths.engines,old) == release.version) {
                            "无法核对当前 DSH 或目录已变化，请检查版本和环境"
                        }
                        check(releases.value.any { it.version == release.version && it.source == release.source &&
                            it.integrity == release.integrity && it.node == release.node }) { "请重新获取官方版本，再确认修复" }
                    }
                    val prepared = JSONObject().put("candidate", release.version).put("phase", "staging").toString()
                    DataSnapshots.commit(manager.paths, "update-transaction", prepared)
                    staging = prepared
                    val batch = manager.batches.register(coroutineContext.job)
                    manager.state.update { it.copy(updateBatch = batch, update = UpdateState.STAGING,stage="准备 DSH ${release.version}",error="",failure=null,download=null,bytes=0,total=-1) }
                    install.prepare(release.node, activate = true)
                    // Keep the exact old program available to the data snapshot's restore path.
                    if(hasMetadata && previous!=release.version && !manager.components.state.value.dshInstalled) {
                        manager.state.update { it.copy(stage="补齐快照回退所需的 DSH $previous") }
                        manager.installEngine(previous,cachedRelease(previous).integrity)
                    }
                    manager.installEngine(release.version, release.integrity, replaceExisting=reinstall) { candidate ->
                        manager.state.update { it.copy(update = UpdateState.TESTING,stage="检查 DSH ${release.version} 候选启动") }
                        test(release.version,candidate)
                    }
                    val metadata = install.installer.installedBase().metadata(release.version, old)
                    manager.backends.changes.withDataFiles {
                        val snapshot=if(hasMetadata) {
                            manager.state.update { it.copy(update = UpdateState.BACKUP,stage="保存版本匹配的私有数据快照") }
                            DataSnapshots.create(manager.paths)
                        } else null
                        val journal=JSONObject().put("candidate",release.version).put("phase","switching")
                        if (snapshot != null) journal.put("snapshot", snapshot.name)
                        else {
                            requireFirstInstall()
                            journal.put("firstInstall", true)
                        }
                        manager.batches.beginCommit(batch, currentCoroutineContext().job)
                        DataSnapshots.commit(manager.paths, "update-transaction", journal.toString())
                        manager.state.update { it.copy(update = UpdateState.SWITCHING, stage = "切换到 DSH ${release.version}", phasePercent = null, download = null, bytes = 0, total = -1) }
                        DataSnapshots.commit(manager.paths, "installed.json", metadata.toString())
                    }
                    manager.components.refresh()
                    startVerification(expectedGeneration)
                }
                finishVerifiedSwitch(release.version, attempt)
                manager.state.update { it.copy(update = UpdateState.SUCCESS,stage="DSH ${release.version} 安装与本机启动检查完成",error="",failure=null) }
                manager.event("DSH 已安装，本机服务检查通过")
                manager.completeOperationRetry(retryId)
            } catch (t: Throwable) {
                // 只有本次确实提交的 staging 才可清除。switching、损坏或未知日志必须保留。
                val safe = runCatching {
                    val journal = SnapshotFormat.stateText(manager.paths.state, "update-transaction")
                    if (journal != null) {
                        check(journal == staging)
                        manager.paths.deleteState("update-transaction")
                        check(SnapshotFormat.stateText(manager.paths.state, "update-transaction") == null)
                    }
                    DataSnapshots.canResumeAfterRejectedRestore(manager.paths)
                }.getOrDefault(false)
                manager.state.update {
                    if (it.update.protectsData) it
                    else it.copy(update = if (safe) UpdateState.FAILED else UpdateState.RECOVERY_REQUIRED)
                }
                manager.fail(t)
                runCatching { manager.components.refresh() }
                if (safe) manager.recordOperationFailure(retryId, cancelled = t is CancellationException)
                else manager.completeOperationRetry(retryId)
            }
        }
    }

    /** 仅准入拒绝保留当前状态。开始写事务后任何失败都必须走原恢复与重试流程。 */
    private fun installerOrRefuse(retryId: Long): DshInstallTarget? = try {
        manager.backends.dshInstallTarget().also {
            // 刷新可能同步本机已安装版本，停机或方式未确认时不能提前写回。
            manager.components.refresh(false)
            it.requireReady()
        }
    } catch (denied: DshInstallUnavailable) {
        manager.completeOperationRetry(retryId)
        manager.state.update { it.copy(error = denied.reason, stage = denied.reason) }
        null
    }

    /** 私有目录和更新、恢复日志保持原样。修复只允许使用本人确认过的同版本官方程序。 */
    fun stage(release: Release) = prepareProgram(release, repair = false)
    fun repairProgram(release: Release) = prepareProgram(release, repair = true)

    private fun mayReplaceProgram(release: Release, repair: Boolean): Boolean {
        val paths = manager.paths
        if (repair) {
            check(manager.state.value.update.protectsData &&
                release.version == DshVersions.reinstallVersion(paths.engines, paths.metadata())) {
                "恢复状态或目标版本已变化，请重新确认"
            }
        } else {
            val target = File(paths.engines, release.version)
            if (DshVersions.isInstalled(paths.engines, release.version) ||
                !SnapshotFormat.directory(target) || !SnapshotFormat.regular(File(target, ".installed"))) return false
        }
        check(releases.value.any { it.version == release.version && it.source == release.source &&
            it.integrity == release.integrity && it.node == release.node }) { "请重新获取官方版本，再确认修复" }
        return true
    }

    @Synchronized private fun prepareProgram(release: Release, repair: Boolean) {
        if(job?.isActive==true || !keepForeground())return
        job=manager.scope.launch {
            if (!manager.awaitInitialized()) return@launch
            val retryId = manager.beginOperationRetry { prepareProgram(release, repair) }
            try {
                manager.mutation.withLock {
                    if (manager.rejectLocalAgentMutation()) {
                        manager.completeOperationRetry(retryId)
                        return@launch
                    }
                    check(manager.state.value.service !in setOf(ServiceState.RUNNING,ServiceState.STARTING,ServiceState.STOPPING) && !manager.hasLiveChild) { "请先停止 DSH" }
                    manager.backends.requireIdle()
                    val install = installerOrRefuse(retryId) ?: return@launch
                    val replace = mayReplaceProgram(release, repair)
                    val label = if (replace) "修复" else "安装备用"
                    val batch = manager.batches.register(coroutineContext.job)
                    manager.state.update { it.versionStep(UpdateState.STAGING).copy(updateBatch = batch,
                        stage="$label DSH ${release.version}", error="", failure=null, download=null, bytes=0, total=-1) }
                    install.prepare(release.node, activate = false)
                    manager.installEngine(release.version, release.integrity, replaceExisting = replace) { candidate ->
                        manager.state.update { it.versionStep(UpdateState.TESTING).copy(stage="隔离检查 DSH ${release.version}") }
                        test(release.version, candidate)
                        if (replace) check(mayReplaceProgram(release, repair)) { "目标程序已经变化，请重新确认" }
                    }
                    manager.components.refresh()
                    manager.state.update { it.versionStep(UpdateState.AVAILABLE).copy(
                        stage="DSH ${release.version} 程序已就绪，数据版本未切换", error="", failure=null) }
                }
                manager.event("DSH ${release.version} 隔离启动检查完成，正式数据未切换")
                manager.completeOperationRetry(retryId)
            } catch(t:Throwable) {
                manager.state.update { it.versionStep(UpdateState.FAILED) }
                manager.fail(t)
                runCatching { manager.components.refresh() }
                if (!manager.state.value.update.protectsData) manager.recordOperationFailure(retryId, cancelled = t is CancellationException)
                else manager.completeOperationRetry(retryId)
            }
        }
    }
    private suspend fun test(version: String,engineHome:File=File(manager.paths.engines,version)) {
        val isolated = File(manager.paths.runtime, "candidate-test")
        RuntimeManager.deleteTree(isolated)
        val child = manager.launcher.start(manager.paths.root,
            listOf("/opt/node/bin/node", "/opt/engines/node_modules/@deepseek-ai/dsh/lib/bin.js", "web", "--no-open", "--host", "127.0.0.1", "--port", "0"),
            File(isolated, "home"), File(isolated, "dsh"), File(isolated, "workspace"), engineHome)
        coroutineScope {
            val url = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val collector = async { manager.launcher.collect(child) { line -> if (line.contains("dsh web:")) url.set(Regex("http://127\\.0\\.0\\.1:\\d+/[^\\s\\u001B]*").find(line)?.value) } }
            try {
                withTimeout(180000) {
                    while (url.get() == null) { check(child.process.isAlive) { "候选版本就绪前退出" }; delay(200) }
                    val request = URL(url.get()).openConnection() as HttpURLConnection
                    request.instanceFollowRedirects = false; request.connectTimeout = 5000; request.readTimeout = 5000
                    try { check(request.responseCode in 200..399) { "候选 Web 认证入口未就绪" } } finally { request.disconnect() }
                }
            } finally {
                withContext(NonCancellable) {
                    try { child.stop() } finally {
                        val ended=withTimeoutOrNull(5000) { collector.join();true } ?: false
                        collector.cancelAndJoin()
                        check(ended) { "候选 DSH 输出未能结束，当前版本与数据未切换" }
                    }
                }
            }
        }
        RuntimeManager.deleteTree(isolated)
        manager.probeSandbox(version,engineHome)
    }
    @Synchronized fun resumeInterrupted() {
        val expectedGeneration = manager.startRequestGeneration()
        if (job?.isActive == true) return
        if (manager.backends.stopped) {
            manager.event(DSH_ENVIRONMENT_STOPPED)
            return
        }
        if (!keepForeground()) return
        job = manager.scope.launch {
            if (!manager.awaitInitialized() || manager.state.value.update != UpdateState.RECOVERY_REQUIRED) return@launch
            try {
                val (version, attempt) = manager.mutation.withLock {
                    if (manager.state.value.update != UpdateState.RECOVERY_REQUIRED) return@launch
                    if (manager.backends.stopped) {
                        manager.event(DSH_ENVIRONMENT_STOPPED)
                        return@launch
                    }
                    check(!manager.hasLiveChild &&
                        manager.state.value.service !in setOf(ServiceState.RUNNING, ServiceState.STARTING, ServiceState.STOPPING)) {
                        "请先停止 DSH，再检查中断的切换"
                    }
                    manager.backends.requireIdle()
                    pendingSwitch() to startVerification(expectedGeneration)
                }
                finishVerifiedSwitch(version, attempt)
                manager.state.update { it.copy(update=UpdateState.SUCCESS,error="",failure=null) }
                manager.event("中断更新已通过本机启动检查，保留当前版本与数据；未回滚项目")
            }catch(t:Throwable){manager.fail(t);manager.state.update { it.copy(update=UpdateState.RECOVERY_REQUIRED) }}
        }
    }
    @Synchronized fun restore() {
        if (job?.isActive == true || !keepForeground()) return
        job = manager.scope.launch {
            if (!manager.awaitInitialized()) return@launch
            try {
                manager.mutation.withLock {
                    if (manager.rejectLocalAgentMutation()) return@launch
                    check(!manager.hasLiveChild && manager.state.value.service !in setOf(ServiceState.RUNNING, ServiceState.STARTING, ServiceState.STOPPING)) { "请先停止服务" }
                    restorePrivateSnapshot(manager.paths, manager.backends.changes, manager.state)
                    manager.event(if (manager.state.value.update == UpdateState.RESTORED_PENDING_CHECK)
                        "已恢复匹配程序和数据快照，项目目录未回滚；请启动服务验收"
                    else "本机 Linux 私有数据已恢复，项目目录未回滚；可重新打开助手")
                }
            } catch (t: Throwable) { manager.fail(t) }
        }
    }
    private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(65536)
        while (true) { val n = read(buffer); if (n < 0) break; check(out.size() + n <= limit) { "版本元数据超过大小限制" }; out.write(buffer, 0, n) }
        return out.toByteArray()
    }
}
