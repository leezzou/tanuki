package com.tanuki.runtime

import com.tanuki.download.Downloader
import com.tanuki.storage.SafeTar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.atomic.AtomicLong

/** User-selected mode: AUTO re-measures and adopts the fastest source; MANUAL is never overwritten. */
private const val AUTO = "auto"
private const val MANUAL = "manual"
/** 只有当前清单和实际安装标记、入口均有效时，才考虑保护旧 DSH。 */
internal fun installedDshForMaintenance(engines: File, metadata: JSONObject): String? =
    metadata.optString("dsh").takeIf { metadata.opt("ready") == true && DshVersions.isInstalled(engines, it) }

private const val DSH_REPAIR = "请在“组件维护与诊断 → DSH”获取官方版本后重新安装"

/** 结构完整只能用于定位修复对象。自动启动与运行清单都要求当前依赖锁匹配。 */
internal fun verifiedDshForUse(engines: File, metadata: JSONObject): String? =
    DshVersions.reinstallVersion(engines, metadata)?.takeIf { DshVersions.isLockVerified(engines, it) }

/** 原 Ubuntu 已无法启动时，不执行缺失锁文件的助手，也不能让它阻止基础系统的恢复。 */
internal fun protectedDshForUbuntuRepair(
    engines: File, metadata: JSONObject, warning: (String) -> Unit
): String? {
    val version = installedDshForMaintenance(engines, metadata) ?: return null
    if (DshVersions.isLockVerified(engines, version)) return version
    warning("已保留 DSH $version 的文件。依赖锁无法核实，修复 Ubuntu 后请单独修复 DSH。$DSH_REPAIR")
    return null
}

private const val NODE_REPAIR = "请在“组件维护与诊断 → Node.js”确认版本后重新安装"

// 只用于判断已有目录是否需要显示明确的替换入口，不把重定向目录视为可覆盖的组件。
internal fun hasComponentFiles(directory: File): Boolean =
    Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) && directory.list()?.isNotEmpty() == true

/** 只读取官方发行目录的入口属性。不可跟随用户替换的目录链接或执行冷启动脚本。 */
internal fun npmLauncherReady(node: File): Boolean = runCatching {
    val home = node.toPath()
    if (!Files.isDirectory(home, NOFOLLOW_LINKS) ||
        !Files.isDirectory(home.resolve("bin"), NOFOLLOW_LINKS)) return false
    val link = home.resolve("bin/npm")
    if (!Files.isSymbolicLink(link)) return false
    val relative = Files.readSymbolicLink(link)
    if (relative.toString() != "../lib/node_modules/npm/bin/npm-cli.js") return false
    var directory = home
    for (part in listOf("lib","node_modules","npm","bin")) {
        directory = directory.resolve(part)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return false
    }
    val target = directory.resolve("npm-cli.js")
    Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) > 0 && Files.isExecutable(target)
}.getOrDefault(false)

/** 自动修复只允许复原已知的原版本。无标记的旧目录、自装全局包和未知版本留给用户确认。 */
internal fun nodeRepairArtifact(node: File): RuntimeArtifact? {
    if (Files.notExists(node.toPath(), NOFOLLOW_LINKS)) return null
    check(Files.isDirectory(node.toPath(), NOFOLLOW_LINKS)) { "Node.js 目录无效，已保留原文件。$NODE_REPAIR" }
    if (node.list()?.isEmpty() == true) return null
    val marker = File(node, ".component-version")
    val artifact = if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) && marker.length() in 1..64)
        RuntimeCatalog.find(RuntimeComponent.NODE, marker.readText().trim()) else null
    return checkNotNull(artifact) { "无法确认原 Node.js 版本，已保留原文件。$NODE_REPAIR" }
}

/** 旧版原有的目录项只能用旧版归档核对，不能把新版恰好出现的同名文件当作已知文件。 */
internal suspend fun automaticNodeTemplate(
    previous: String, next: String, candidate: File, loadOriginal: suspend (RuntimeArtifact) -> File
): File {
    val installed = checkNotNull(RuntimeCatalog.find(RuntimeComponent.NODE,previous)) {
        "无法确认 Node.js 原版目录，已保留原文件。$NODE_REPAIR"
    }
    return if (previous == next) candidate else loadOriginal(installed)
}

/**
 * 自动替换不接管用户自己放入的工具和全局设置。只检查目录项、类型及链接，不读取配置正文。
 * 与已校验哈希的原版解压目录比对，允许缺件，不允许多出的用户文件。
 */
internal fun checkAutomaticNodeLayout(node: File, candidate: File? = null) {
    val blocked = "检测到额外的 Node.js 工具或配置，已保留原目录。请先备份，再到“组件维护与诊断 → Node.js”重新安装"
    fun directory(dir: File, vararg allowed: String) {
        if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) return
        check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) &&
            dir.list()?.all { it in allowed } == true) { blocked }
    }
    directory(node, ".component-version", "bin", "lib", "include", "share", "CHANGELOG.md", "LICENSE", "README.md")
    directory(File(node,"bin"), "corepack", "node", "npm", "npx")
    directory(File(node,"lib"), "node_modules")
    directory(File(node,"lib/node_modules"), "corepack", "npm")
    if (candidate == null) return
    val original = node.toPath()
    val pristine = candidate.toPath()
    // 避免进入自定义目录或跟随符号链接，先核对这一层的原版对象。
    Files.walkFileTree(original, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
        private fun verify(path: java.nio.file.Path, attr: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
            val expected = pristine.resolve(original.relativize(path))
            val known = when {
                attr.isDirectory -> Files.isDirectory(expected, NOFOLLOW_LINKS)
                attr.isRegularFile -> Files.isRegularFile(expected, NOFOLLOW_LINKS)
                attr.isSymbolicLink -> Files.isSymbolicLink(expected) &&
                    Files.readSymbolicLink(path) == Files.readSymbolicLink(expected)
                else -> false
            }
            check(known) { blocked }
            return java.nio.file.FileVisitResult.CONTINUE
        }
        override fun preVisitDirectory(dir: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) = verify(dir,attrs)
        override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) = verify(file,attrs)
        override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException): java.nio.file.FileVisitResult = error(blocked)
    })
}

/** 同版修复、没有可运行的旧 Node 时，维护基础环境无需启动 DSH。跨版本只放行明确的原有缺件。 */
internal suspend fun protectedDshForChange(
    engines: File, metadata: JSONObject, currentNode: String?, targetNode: String?,
    warning: (String) -> Unit, probe: suspend (String) -> CommandResult
): String? {
    if (currentNode == null || currentNode == targetNode) return null
    val version = installedDshForMaintenance(engines, metadata) ?: return null
    check(DshVersions.isLockVerified(engines, version)) {
        "DSH $version 的依赖锁无法核实，已保留原组件。$DSH_REPAIR"
    }
    val before = probe(version)
    currentCoroutineContext().ensureActive()
    // 不把超时、系统杀进程、权限异常或未知错误当作依赖损坏。无法确认时，候选仍须通过完整检查。
    if (before.exitCode == 1 && ("code: 'MODULE_NOT_FOUND'" in before.stderr ||
            "code: 'ERR_MODULE_NOT_FOUND'" in before.stderr)) {
        warning("原 DSH $version 缺少依赖，保留其文件并继续维护基础环境。$DSH_REPAIR")
        return null
    }
    return version
}

/** A completed speed sample older than this is re-measured before an automatic download. */
private const val SAMPLE_FRESH_MS = 10L * 60 * 1000
/** Never start another mirror attempt when the device is already at the download reserve. */
private const val DOWNLOAD_DISK_RESERVE = 64L * 1024 * 1024

/** All mutations run through RuntimeManager's one operation/mutex; userdata is never a target. */
enum class RuntimeComponent { UBUNTU, NODE }
data class RuntimeSource(val id: String, val title: String, val url: String, val detail: String, val expectedBytes: Long = -1)
data class ComponentInventory(val ubuntuInstalled: Boolean = false, val nodeInstalled: Boolean = false,
    val dshInstalled: Boolean = false, val ubuntuSource: String = "official", val nodeSource: String = "official",
    val installedDshVersions: Set<String> = emptySet(), val ubuntuVersion:String="未安装",val nodeVersion:String="未安装",
    val selectedUbuntuVersion:String=RuntimeManager.UBUNTU,val selectedNodeVersion:String=RuntimeManager.NODE,
    val ubuntuAutomatic:Boolean=true,val nodeAutomatic:Boolean=true,
    val repairableDsh:String? = null, val incompleteNode:Boolean = false,
    val npmMissing: Boolean = false, val incompleteUbuntu: Boolean = false) {
    val clientInstalled get() = ubuntuInstalled && nodeInstalled && !incompleteUbuntu && !incompleteNode
    val developmentReady get() = clientInstalled && !npmMissing
    val needsDshRepair get() = !dshInstalled && repairableDsh != null
}

/** 只复核已知客户端的 npm 入口。不把其他原因的修复状态改成仅缺 npm 或安装完成。 */
internal fun ComponentInventory.recheckNpm(snapshot: Snapshot, node: File): ComponentInventory? {
    if (!clientInstalled || !snapshot.remote.usingPhone || snapshot.operationActive || snapshot.update.protectsData) return null
    if (snapshot.environment != EnvironmentState.READY &&
        !(snapshot.environment == EnvironmentState.REPAIR && npmMissing)) return null
    val missing = !npmLauncherReady(node)
    if (missing == npmMissing && snapshot.environment == baseEnvironment(false)) return null
    return copy(npmMissing = missing)
}

/** 手动指定的是长期偏好。下载重试和测速只能在仍处于自动模式时记住来源。 */
internal class RuntimeSourceChoices(private val read: () -> String?, private val write: (String) -> Unit) {
    constructor(paths: Paths) : this(
        { paths.read("download-sources.json") }, { paths.atomic("download-sources.json", it) },
    )

    data class Choice(val mode: String, val id: String)

    private fun preferences() = runCatching { JSONObject(read() ?: "{}") }.getOrDefault(JSONObject())
    private fun choice(values: JSONObject, component: RuntimeComponent): Choice {
        val stored = values.optJSONObject(component.name) ?: return Choice(AUTO, "")
        return Choice(if (stored.optString("mode") == MANUAL) MANUAL else AUTO, stored.optString("id"))
    }
    private fun save(values: JSONObject, component: RuntimeComponent, mode: String, id: String) {
        write(values.put(component.name, JSONObject().put("mode", mode).put("id", id)).toString())
    }

    @Synchronized fun choice(component: RuntimeComponent) = choice(preferences(), component)

    @Synchronized fun select(component: RuntimeComponent, id: String) {
        val values = preferences()
        if (id == AUTO) save(values, component, AUTO, choice(values, component).id)
        else save(values, component, MANUAL, id)
    }

    // 在同一把锁下复核和写回，避免迟到的结果覆盖刚完成的手动选择。
    @Synchronized fun remember(component: RuntimeComponent, id: String, startedMode: String): Boolean {
        if (startedMode != AUTO) return false
        val values = preferences()
        if (choice(values, component).mode != AUTO) return false
        save(values, component, AUTO, id)
        return true
    }
}

class RuntimeComponents(private val manager: RuntimeManager) {
    private val paths get() = manager.paths
    val state = MutableStateFlow(ComponentInventory())
    internal fun ubuntuMarker() = installedUbuntuMarker(paths.root).orEmpty()
    internal fun toolsMatch() = manager.requiredTools.value.passedFor(ubuntuMarker())
    internal val verification = BaseVerification(
        identity = {
            if (!baseReady()) null else baseFingerprint(
                paths.root, paths.node, ubuntuMarker(), installedNodeVersion().orEmpty(),
                AgentSetupRequest.bridgeProbe(manager.context), RuntimeRequirements.PROFILE,
            )
        },
        read = { paths.read("base-verification") },
        write = { paths.atomic("base-verification", it) },
    )
    val sourceTests=RuntimeComponent.entries.associateWith { SourceSpeedTester(manager.scope) }
    private val epochs=RuntimeComponent.entries.associateWith { AtomicLong() }
    private fun versionPreferences()=runCatching { JSONObject(paths.read("component-versions.json") ?: "{}") }.getOrDefault(JSONObject())
    fun selected(component:RuntimeComponent):RuntimeArtifact = RuntimeCatalog.find(component,versionPreferences().optString(component.name)) ?: RuntimeCatalog.entries(component).first()
    private val versionSelection = RuntimeVersionSelection(::selected, ::persistVersion, manager::invalidateOperationRetry)
    fun selectVersion(component:RuntimeComponent,version:String) {
        check(!manager.hasActiveOperation && !manager.hasLiveChild) { "请等待当前操作完成并停止 DSH" }
        versionSelection.select(component, version)
    }
    private fun persistVersion(component: RuntimeComponent, version: String) {
        require(RuntimeCatalog.find(component, version) != null) { "未知组件版本" }
        paths.atomic("component-versions.json", versionPreferences().put(component.name, version).toString())
        // 旧版本开始的测速不能替新选择决定下载来源。
        bumpEpoch(component)
        sourceTests.getValue(component).clear()
        refresh(false)
    }
    /** Entering an installer step starts a sample automatically; a fresh result is reused. */
    fun prepareSources(component:RuntimeComponent) {
        if(choice(component).mode!=AUTO || sourceTests.getValue(component).state.value.running)return
        if(freshSample(component,sources(component))!=null)return
        startTest(component,adoptBest=true)
    }
    fun testSources(component:RuntimeComponent) {
        if(sourceTests.values.any { it.state.value.running })return
        startTest(component,adoptBest=true)
    }
    /** Starts one probe run; automatic mode adopts the completed sample's fastest source. */
    private fun startTest(component:RuntimeComponent,adoptBest:Boolean) {
        val tester=sourceTests.getValue(component)
        val token=bumpEpoch(component)
        val artifact=selected(component)
        val options=sources(component,artifact)
        tester.test(options)
        if(!tester.state.value.running)return
        if(!adoptBest || choice(component).mode!=AUTO)return
        manager.scope.launch {
            val snapshot=try { tester.state.first { !it.running } }
                catch(cancelled:CancellationException) { throw cancelled }
                catch(error:Throwable) { manager.event("下载源测速结果未保存：${Redact.text(error.message ?: "未知错误")}");return@launch }
            // Automatic mode adopts this run's fastest source; the persisted user choice is not read.
            adoptBest(component,token,artifact,snapshot)
        }
    }
    /** Persists the measured best source only while version, probe epoch and automatic mode are unchanged. */
    private fun adoptBest(component:RuntimeComponent,token:Long,artifact:RuntimeArtifact,snapshot:SourceSpeedSnapshot) {
        if(epochs.getValue(component).get()!=token)return
        if(choice(component).mode!=AUTO)return
        if(!sameArtifact(artifact,selected(component)))return
        if(snapshot.measuredAtMillis<=0L)return
        val best=snapshot.bestSourceId?.let { id -> sources(component,artifact).firstOrNull { it.id==id } } ?: return
        if (!sourceChoices.remember(component, best.id, AUTO)) return
        refresh(false)
        manager.event("自动测速完成，已选择下载源：${best.title}")
    }
    private fun bumpEpoch(component:RuntimeComponent):Long=epochs.getValue(component).incrementAndGet()
    private fun sameArtifact(expected:RuntimeArtifact,actual:RuntimeArtifact)=expected.version==actual.version &&
        expected.sha256==actual.sha256 && expected.filename==actual.filename
    fun installedUbuntuVersion(): String? = RuntimeCatalog.ubuntuFromMarker(ubuntuMarker())?.version
    fun installedNodeVersion(): String? = installedNodeIdentity(paths.node) {
        paths.metadata().optString("node", RuntimeManager.NODE)
    }

    internal fun readBase(metadata: JSONObject) = installedBaseInventory(paths.root, paths.node) {
        metadata.optString("node", RuntimeManager.NODE)
    }

    fun sources(component: RuntimeComponent): List<RuntimeSource> = sources(component,selected(component))
    internal fun sources(component: RuntimeComponent, version: String): List<RuntimeSource> =
        sources(component, requireNotNull(RuntimeCatalog.find(component, version)))
    /** Eight public mirrors per component; every entry serves the same official archive and digest. */
    private fun sources(component: RuntimeComponent, artifact: RuntimeArtifact): List<RuntimeSource> {
        val ubuntu = "ubuntu-base/releases/${artifact.series}/release/${artifact.filename}"
        val node = "v${artifact.version}/${artifact.filename}"
        val bytes=artifact.size
        return when(component) {
            RuntimeComponent.UBUNTU -> listOf(
                RuntimeSource("official", "Ubuntu 官方", "https://cdimage.ubuntu.com/$ubuntu", "cdimage.ubuntu.com",bytes),
                RuntimeSource("huawei", "华为云", "https://repo.huaweicloud.com/ubuntu-cdimage/$ubuntu", "repo.huaweicloud.com",bytes),
                RuntimeSource("huawei-mirror", "华为云镜像", "https://mirrors.huaweicloud.com/ubuntu-cdimage/$ubuntu", "mirrors.huaweicloud.com",bytes),
                RuntimeSource("tuna", "清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/$ubuntu", "mirrors.tuna.tsinghua.edu.cn",bytes),
                RuntimeSource("ustc", "中科大 USTC", "https://mirrors.ustc.edu.cn/ubuntu-cdimage/$ubuntu", "mirrors.ustc.edu.cn",bytes),
                RuntimeSource("aliyun", "阿里云", "https://mirrors.aliyun.com/ubuntu-cdimage/$ubuntu", "mirrors.aliyun.com",bytes),
                RuntimeSource("nju", "南京大学 NJU", "https://mirror.nju.edu.cn/ubuntu-cdimage/$ubuntu", "mirror.nju.edu.cn",bytes),
                RuntimeSource("bfsu", "北外 BFSU", "https://mirrors.bfsu.edu.cn/ubuntu-cdimage/$ubuntu", "mirrors.bfsu.edu.cn",bytes))
            RuntimeComponent.NODE -> listOf(
                RuntimeSource("official", "Node.js 官方", "https://nodejs.org/dist/$node", "nodejs.org",bytes),
                RuntimeSource("npmmirror", "npmmirror", "https://cdn.npmmirror.com/binaries/node/$node", "cdn.npmmirror.com",bytes),
                RuntimeSource("tuna", "清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/nodejs-release/$node", "mirrors.tuna.tsinghua.edu.cn",bytes),
                RuntimeSource("huawei", "华为云", "https://repo.huaweicloud.com/nodejs/$node", "repo.huaweicloud.com",bytes),
                RuntimeSource("huawei-mirror", "华为云镜像", "https://mirrors.huaweicloud.com/nodejs/$node", "mirrors.huaweicloud.com",bytes),
                RuntimeSource("tencent", "腾讯云", "https://mirrors.cloud.tencent.com/nodejs-release/$node", "mirrors.cloud.tencent.com",bytes),
                RuntimeSource("aliyun", "阿里云", "https://mirrors.aliyun.com/nodejs-release/$node", "mirrors.aliyun.com",bytes),
                RuntimeSource("nju", "南京大学 NJU", "https://mirror.nju.edu.cn/nodejs-release/$node", "mirror.nju.edu.cn",bytes))
        }
    }
    private val sourceChoices = RuntimeSourceChoices(paths)
    private fun choice(component: RuntimeComponent) = sourceChoices.choice(component)
    /** The actual source used next: the fresh measured best in auto mode, else the chosen/official one. */
    fun sourceFor(component: RuntimeComponent): RuntimeSource {
        val options=sources(component)
        val chosen=choice(component)
        if(chosen.mode==AUTO) freshSample(component,options)?.bestSourceId?.let { best ->
            options.firstOrNull { it.id==best }?.let { return it }
        }
        return options.firstOrNull { it.id==chosen.id } ?: options.first()
    }
    fun selectSource(component: RuntimeComponent, id: String) {
        check(!manager.hasActiveOperation && !manager.hasLiveChild) { "请等待当前操作完成并停止 DSH" }
        val options=sources(component)
        if(id==AUTO) {
            sourceChoices.select(component, id)
            bumpEpoch(component)
            sourceTests.getValue(component).cancel()
            refresh(false)
            manager.event("已启用自动选择下载源：安装前先测速，再选择最快的可用源")
            startTest(component,adoptBest=true)
            return
        }
        require(options.any { it.id==id }) { "未知下载源" }
        sourceChoices.select(component, id)
        // A running probe must not overwrite a manual choice; its epoch is invalidated.
        bumpEpoch(component)
        refresh(false)
        manager.event("已固定下载源：${options.first { it.id==id }.title}；自动测速不会再更改")
    }
    /** A completed sample for every current source, measured recently enough to trust. */
    private fun freshSample(component:RuntimeComponent,options:List<RuntimeSource>):SourceSpeedSnapshot? {
        val snapshot=sourceTests.getValue(component).state.value
        if(snapshot.running || snapshot.measuredAtMillis<=0L)return null
        if(System.currentTimeMillis()-snapshot.measuredAtMillis>SAMPLE_FRESH_MS)return null
        if(options.any { option -> snapshot.results[option.id]?.status.let { status -> status==null || status==SourceProbeStatus.TESTING } })return null
        return snapshot
    }
    /**
     * Resolves the artifact once and returns its SHA-256 verified archive. Automatic mode measures
     * first (reusing a <=10 minute sample); the chosen source is tried first in manual mode. Only
     * transport/digest failures fall through to the next mirror - cancellation and a full disk stop.
     */
    suspend fun downloadArtifact(component: RuntimeComponent): File = downloadArtifact(component, selected(component))
    private suspend fun downloadArtifact(component: RuntimeComponent, artifact: RuntimeArtifact): File {
        currentCoroutineContext().ensureActive()
        val cached=File(paths.downloads,artifact.cacheName)
        if(Files.exists(cached.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(cached.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "下载缓存路径被重定向，已保留原文件" }
        }
        if (Downloader.recoverArchive(cached, artifact.sha256, artifact.size)) {
            currentCoroutineContext().ensureActive()
            manager.state.update { it.copy(bytes=artifact.size,total=artifact.size,phasePercent=null,
                download=RuntimeDownloadProgress(component.name.lowercase(),"已校验缓存",artifact.size,artifact.size,0,true)) }
            manager.event("复用已校验的 ${artifact.cacheName}")
            return cached
        }
        currentCoroutineContext().ensureActive()
        val options=sources(component,artifact)
        val mode=choice(component).mode
        val interrupted = if (mode == AUTO) Downloader.interruptedSource(cached, artifact.size, options.map { it.url }) else null
        val sample = freshSample(component, options) ?: if (mode == AUTO && interrupted == null)
            measure(component, artifact, options) else null
        val ranked = orderedSources(component, options, mode, sample)
        // 自动模式下优先续传已落盘的同源分片。手动选择的下载源始终排在首位。
        val ordered = if (interrupted == null) ranked else ranked.sortedByDescending { it.url == interrupted }
        if (interrupted != null) manager.event("优先恢复上次下载：${ordered.first().title}")
        var last:Throwable?=null
        for((index,source) in ordered.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                manager.event("下载 ${artifact.cacheName}：${source.title}")
                val file=manager.download(source.url,artifact.cacheName,artifact.sha256,component.name.lowercase(),source.title,expectedSize=source.expectedBytes)
                sourceChoices.remember(component, source.id, mode)
                refresh(false)
                manager.event("已从 ${source.title} 下载 ${artifact.cacheName} 并通过 SHA-256 校验")
                return file
            } catch(cancelled:CancellationException) {
                throw cancelled
            } catch(error:Throwable) {
                last=error
                if(paths.base.usableSpace<=DOWNLOAD_DISK_RESERVE) throw error
                if(index==ordered.lastIndex) break
                manager.event("下载源 ${source.title} 失败，改用下一个源")
            }
        }
        throw last ?: IllegalStateException("没有可用的下载源")
    }
    /** Reuses a running probe or runs one, then adopts its best source for automatic mode. */
    private suspend fun measure(component:RuntimeComponent,artifact:RuntimeArtifact,options:List<RuntimeSource>):SourceSpeedSnapshot? {
        val tester=sourceTests.getValue(component)
        val token=bumpEpoch(component)
        if(!tester.state.value.running)tester.test(options)
        if(!tester.state.value.running)return freshSample(component,options)
        val snapshot=try { tester.state.first { !it.running } }
            catch(cancelled:CancellationException) { tester.cancel();throw cancelled }
        adoptBest(component,token,artifact,snapshot)
        return freshSample(component,options) ?: snapshot
    }
    private fun orderedSources(component:RuntimeComponent,options:List<RuntimeSource>,mode:String,sample:SourceSpeedSnapshot?):List<RuntimeSource> {
        val preferred = choice(component).id
        val resolved=options.firstOrNull { it.id==preferred } ?: options.first()
        val best=sample?.bestSourceId?.let { id -> options.firstOrNull { it.id==id } }
        val successful=sample?.results?.values.orEmpty()
            .filter { it.status==SourceProbeStatus.SUCCESS && it.bytesPerSecond>0 }
            .sortedWith(compareByDescending<SourceProbeResult> { it.bytesPerSecond }.thenBy { it.latencyMs })
            .mapNotNull { result -> options.firstOrNull { it.id==result.sourceId } }
        val head=if(mode==AUTO) listOfNotNull(best ?: resolved) else listOf(resolved)
        return (head+successful+options).distinctBy { it.id }
    }
    private val changes get() = manager.backends.changes
    fun canRunNode(): Boolean {
        val installed = state.value
        return !changes.recoveryPending && installed.clientInstalled &&
            installedUbuntuVersion() == installed.ubuntuVersion && installedNodeVersion() == installed.nodeVersion
    }

    /** 保留旧环境的终端、CLI、维护与账号入口。首次引导另看完整检查结果。 */
    fun baseReady(): Boolean = state.value.developmentReady && canRunNode() && npmLauncherReady(paths.node)

    /** 设置读取不排队等待维护，也不在组件替换的中间态发布入口缺失。 */
    internal fun reconcileNpmIfIdle() {
        if (!manager.mutation.tryLock()) return
        try { reconcileNpmLocked() } finally { manager.mutation.unlock() }
    }

    /** 调用方在 IO 线程持有组件锁。只核对版本标记和入口属性，不遍历依赖、不执行脚本、不写入安装记录。 */
    internal fun reconcileNpmLocked() {
        check(manager.mutation.isLocked)
        val previous = state.value
        val snapshot = manager.state.value
        if (!previous.clientInstalled || changes.recoveryPending || journalPending() ||
            verification.status.value == BaseStatus.CHECKING || !canRunNode()) return
        val checked = previous.recheckNpm(snapshot, paths.node) ?: return
        // 恢复入口并不等于完成工具自检。完整回执仍由原来的离线验证流程签收。
        verification.invalidate()
        if (!state.compareAndSet(previous, checked)) return
        manager.state.update { current ->
            if (current.environment != snapshot.environment || current.operationActive ||
                current.update.protectsData || !current.remote.usingPhone) current
            else current.copy(environment = checked.baseEnvironment(false))
        }
    }

    /** 完整已安装清单（含体积/时间/校验）；会遍历 node_modules，调用方应在 IO 线程执行。 */
    fun installedDshDetails(): InstalledDshInventory = DshVersions.scan(paths.engines,paths.metadata().optString("dsh"))
    fun refresh(updateEnvironment: Boolean = true) {
        val meta = paths.metadata()
        publishInventory(readBase(meta), meta, updateEnvironment)
    }

    /** 恢复时先核实转移日志，再同步元数据，避免恢复未完成时改写 installed.json。 */
    internal fun publishInventory(base: ComponentInventory, meta: JSONObject, updateEnvironment: Boolean) {
        val version = meta.optString("dsh")
        val versions = DshVersions.installedVersions(paths.engines)
        val inventory = base.copy(
            dshInstalled = version in versions && verifiedDshForUse(paths.engines, meta) == version,
            ubuntuSource = sourceFor(RuntimeComponent.UBUNTU).id, nodeSource = sourceFor(RuntimeComponent.NODE).id,
            installedDshVersions = versions,
            selectedUbuntuVersion = selected(RuntimeComponent.UBUNTU).version,
            selectedNodeVersion = selected(RuntimeComponent.NODE).version,
            ubuntuAutomatic = choice(RuntimeComponent.UBUNTU).mode == AUTO,
            nodeAutomatic = choice(RuntimeComponent.NODE).mode == AUTO,
            repairableDsh = DshVersions.reinstallVersion(paths.engines,meta),
        )
        if (!changes.recoveryPending && !manager.state.value.update.protectsData &&
            meta.optBoolean("ready") && inventory.clientInstalled &&
            (meta.optString("ubuntu") != inventory.ubuntuVersion || meta.optString("node") != inventory.nodeVersion)) {
            paths.atomic("installed.json",meta.put("ubuntu",inventory.ubuntuVersion).put("node",inventory.nodeVersion).toString())
        }
        val previous = state.value
        if (!inventory.developmentReady || changes.recoveryPending ||
            previous.ubuntuVersion != inventory.ubuntuVersion || previous.nodeVersion != inventory.nodeVersion)
            verification.invalidate()
        state.value = inventory
        if (updateEnvironment) manager.state.update { it.copy(
            environment = inventory.baseEnvironment(changes.recoveryPending),
            ubuntu = inventory.ubuntuVersion, node = inventory.nodeVersion,
            dsh = if (inventory.dshInstalled) version else "未安装") }
    }
    /** Reject redirected component roots before rename or recursive deletion. */
    private fun owned(file: File) {
        var cursor=file.absoluteFile
        val base=paths.base.absoluteFile
        check(cursor.toPath().normalize().startsWith(base.toPath())) { "组件路径越界" }
        while(cursor!=base) {
            check(!Files.isSymbolicLink(cursor.toPath())) { "组件目录被重定向，已保留文件：${cursor.name}" }
            cursor=cursor.parentFile ?: error("组件路径越界")
        }
    }
    private fun remove(file: File) { owned(file); RuntimeManager.deleteTree(file) }
    private fun checkToolPaths() {
        check(!manager.hasLiveChild) { "请先停止正在运行的服务" }
        owned(paths.root)
        owned(paths.node)
        owned(paths.pnpm)
    }
    // 与替换、卸载及恢复共用独占目录锁。单独的 DSH 事务不改变 Ubuntu 或 Node 的运行条件。
    private fun beginComponentChange(name: String) {
        if (name == "dsh") return
        manager.backends.discardComponentChecks()
        verification.beginMaintenance()
    }
    /** 恢复与移除始终在运行目录独占锁内；旧实例还在退出时，保留原目录和日志待重试。 */
    fun recover() = changes.recover(::journalPending) {
        val raw = checkNotNull(paths.read("component-transaction")) { "组件恢复日志无法读取，已保留原目录" }
        recoverLocked(raw)
    }

    internal fun journalPending() = listOf("component-transaction", "component-transaction.bak").any {
        !Files.notExists(File(paths.state, it).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }

    private fun recoverLocked(raw: String) {
        val journal=JSONObject(raw)
        val name=journal.getString("component")
        require(name in setOf("ubuntu","node","dsh"))
        // 旧版留下的已提交事务也可能替换了同版本目录，不能在稍后的冷启动恢复旧成绩。
        beginComponentChange(name)
        if(journal.optString("action")=="uninstall") {
            if(name=="dsh") {
                // 只处理版本程序目录与隔离目录；用户数据、项目、快照和共享缓存不在事务删除范围内。
                val version=journal.getString("version");require(version.matches(VERSION))
                val target=File(paths.engines,version)
                val quarantine=File(paths.runtime,"dsh-$version.uninstall")
                DshUninstallRecovery.apply(
                    phase=journal.optString("phase").takeIf { it.isNotEmpty() },
                    target=target,
                    quarantine=quarantine,
                    move={from,to->owned(from);owned(to);from.renameTo(to)},
                    deleteFile={remove(it)})
            } else {
                val targets=when(name) {
                    "ubuntu"->listOf(paths.root,paths.stage)
                    else->listOf(paths.node,paths.pnpm,paths.nodeCache)
                }
                targets.forEach(::remove)
            }
        } else {
            val (destination,previous)=swapTargets(name,journal.optString("version").takeIf { it.isNotEmpty() })
            owned(destination);owned(previous)
            if(journal.optString("phase")=="committed") remove(previous)
            else if(previous.exists()) {
                remove(destination)
                check(previous.renameTo(destination)) { "组件恢复未完成，请保留数据后重试" }
            } else if(!journal.optBoolean("hadPrevious")) remove(destination)
            remove(when(name) {
                "ubuntu" -> paths.stage
                "node" -> File(paths.runtime,"node.install")
                else -> File(paths.runtime,"engine-install")
            })
        }
        paths.deleteState("component-transaction")
    }
    private fun swapTargets(name:String,version:String?):Pair<File,File> = when(name) {
        "ubuntu" -> paths.root to File(paths.runtime,"ubuntu.previous")
        "node" -> paths.node to File(paths.runtime,"node.previous")
        "dsh" -> {
            require(version!=null && version.matches(VERSION)) { "DSH 替换事务缺少有效版本" }
            File(paths.engines,version) to File(paths.runtime,"dsh-$version.previous")
        }
        else -> error("未知组件替换事务")
    }
    internal suspend fun replaceEngine(version:String,block:suspend ()->Unit) = replace("dsh",version,block = block)
    private suspend fun replace(
        name: String, version:String?=null, beforeRetain: () -> Unit = {}, block: suspend ()->Unit
    ) =
        // 安装/重装会重写 component-transaction；必须先恢复待处理的卸载或其他中断事务，
        // 恢复失败时不得覆盖旧日志。栅栏在同一个 mutation 内执行。
        DshComponentJournal.recoverThenWrite({ recover() }) {
            val (destination,previous) = swapTargets(name,version)
            val journal = JSONObject().put("component",name).put("phase","switching")
            if (version != null) journal.put("version", version)
            var journalWritten = false
            changes.replace(
                retain = {
                    owned(destination)
                    owned(previous)
                    check(!journalPending() && !previous.exists()) { "存在待恢复的组件，请先修复运行环境" }
                    beforeRetain()
                    beginComponentChange(name)
                    val hadPrevious = destination.exists()
                    paths.atomic("component-transaction", journal.put("hadPrevious", hadPrevious).toString())
                    journalWritten = true
                    if (hadPrevious) check(destination.renameTo(previous)) { "无法保留旧组件，未进行替换" }
                },
                install = block,
                finish = {
                    paths.atomic("component-transaction",journal.put("phase","committed").toString())
                    remove(previous)
                    paths.deleteState("component-transaction")
                    check(!journalPending()) { "组件恢复日志未清理，请重试修复" }
                },
                rollback = { if (journalWritten) recover() }
            )
        }
    suspend fun checkNodeRange(range:String?,nodeHome:File?=null,targetVersion:String?=null,label:String="DSH") {
        if(range.isNullOrBlank() || range=="未声明")return
        val script="const{createRequire}=require('node:module');const req=createRequire('/opt/node/lib/node_modules/npm/package.json');const semver=req('semver');const actual=process.argv[2]||process.versions.node;if(!semver.satisfies(actual,process.argv[1])){console.error('Node.js '+actual+' does not satisfy '+process.argv[1]);process.exit(42)}"
        val result=manager.launcher.run(paths.root,listOf("/opt/node/bin/node","-e",script,"--",range,targetVersion ?: ""),nodeHome=nodeHome)
        check(result.exitCode==0) { "$label 要求 Node.js $range；所选版本不兼容，当前组件保留。${result.stderr.takeLast(800)}" }
    }
    fun dshNodeRequirement(version:String=paths.metadata().optString("dsh")):String? {
        if(!version.matches(VERSION))return null
        val pkg=File(paths.engines,"$version/node_modules/@deepseek-ai/dsh/package.json")
        return if(DshVersions.isInstalled(paths.engines, version) && Files.isRegularFile(pkg.toPath(), NOFOLLOW_LINKS) &&
            pkg.length() <= 1024 * 1024)runCatching { JSONObject(pkg.readText()).optJSONObject("engines")?.optString("node") }.getOrNull() else null
    }
    suspend fun checkDshNodeCompatibility(version:String,nodeHome:File?=null,targetVersion:String?=null) {
        require(version.matches(VERSION))
        checkNodeRange(dshNodeRequirement(version),nodeHome,targetVersion,"DSH $version")
    }
    /** 维护命令不能读取日常会话、项目或 npm 用户配置。 */
    private suspend fun probeComponent(args: List<String>, nodeHome: File? = null): CommandResult {
        val isolated = File(paths.runtime, "component-probe")
        remove(isolated)
        try {
            return manager.launcher.run(paths.root, args, 120000, File(isolated, "home"),
                File(isolated, "dsh"), File(isolated, "workspace"), nodeHome = nodeHome)
        } finally { withContext(NonCancellable) { remove(isolated) } }
    }

    private suspend fun runningNode(nodeHome: File? = null): String? {
        val binary = File(nodeHome ?: paths.node, "bin/node")
        owned(binary)
        if (!binary.isFile) return null
        val result = probeComponent(listOf("/opt/node/bin/node", "--version"), nodeHome)
        val version = result.stdout.trim().removePrefix("v").takeIf { result.exitCode == 0 && it.matches(VERSION) }
        check(nodeHome != null || version != null || result.exitCode in setOf(1, 126, 127)) {
            "未能确认原 Node.js 状态，已保留原组件。请重试，或在“组件维护与诊断”检查运行状态"
        }
        return version
    }

    internal suspend fun npmWorks(nodeHome: File? = null): Boolean {
        if (!npmLauncherReady(nodeHome ?: paths.node)) return false
        val result = probeComponent(listOf("/bin/sh", "-c",
            "npm_config_offline=true npm_config_update_notifier=false /opt/node/bin/npm --version"), nodeHome)
        return result.exitCode == 0 && result.stdout.trim().matches(VERSION)
    }

    private suspend fun probeDsh(version: String, nodeHome: File? = null) = probeComponent(listOf(
        "/opt/node/bin/node", "/opt/engines/$version/node_modules/@deepseek-ai/dsh/lib/bin.js", "--version"
    ), nodeHome)

    private suspend fun dshBeforeChange(targetNode: String? = null): String? {
        val meta = paths.metadata()
        if (installedUbuntuVersion() == null) {
            // 安装记录已损坏时不得在原目录执行命令。已有组件仍需在替换提交前核实兼容性。
            if (installedNodeVersion() == null || Files.notExists(File(paths.root,".base-verified").toPath(), NOFOLLOW_LINKS))
                return null
            return protectedDshForUbuntuRepair(paths.engines, meta, manager::event)
        }
        if (installedDshForMaintenance(paths.engines, meta) == null) return null
        val current = runningNode()
        if (current == null && targetNode != null && File(paths.node, "bin/node").isFile)
            check(targetNode == installedNodeVersion()) { "原 Node.js 无法启动，已保留当前组件。请先修复运行环境，再更换版本" }
        return protectedDshForChange(paths.engines, meta, current, targetNode, manager::event) { probeDsh(it) }
    }

    private suspend fun protectDsh(version: String?, nodeHome: File? = null) {
        if (version == null) return
        check(DshVersions.isLockVerified(paths.engines, version)) { "DSH 依赖锁已变化。$DSH_REPAIR" }
        checkDshNodeCompatibility(version, nodeHome)
        check(probeDsh(version, nodeHome).exitCode == 0) {
            "DSH $version 与候选组件不兼容，当前组件保留。请选择其他版本，或在“组件维护与诊断 → DSH”检查更新"
        }
    }

    /** 只在当前 Node 不符合新发布要求时升级。旧引擎须在候选 Node 上仍能通过原有探测。 */
    internal suspend fun ensureDshNode(range: String?) {
        if (range.isNullOrBlank() || range == "未声明") return
        val current = installedNodeVersion() ?: error("请先安装 Node.js")
        val choices = RuntimeCatalog.node.filter {
            com.tanuki.update.VersionOrder.compare(it.version, current) > 0
        }.sortedByDescending { it.version.substringBefore('.') == current.substringBefore('.') }
        val script = """
            const semver = require('node:module').createRequire('/opt/node/lib/node_modules/npm/package.json')('semver');
            const range = process.argv[1];
            if (!semver.validRange(range)) process.exit(42);
            console.log([process.versions.node, ...process.argv.slice(2)].find(v => semver.satisfies(v, range)) || '');
        """.trimIndent()
        val result = manager.launcher.run(paths.root, listOf("/opt/node/bin/node", "-e", script, "--", range) +
            choices.map { it.version })
        check(result.exitCode == 0) { "无法核对 DSH 所需的 Node.js 版本，当前组件保留" }
        val compatible = result.stdout.trim()
        if (compatible == current) return
        val candidate = choices.firstOrNull { it.version == compatible }
            ?: error("最新版 DSH 要求 Node.js $range，目前没有兼容的升级包，当前组件保留")
        manager.event("最新版 DSH 需要兼容的 Node.js，准备校验并升级到 ${candidate.version}")
        checkAutomaticNodeLayout(paths.node)
        installNode(candidate, force = true, automaticFrom = current)
        checkNodeRange(range)
    }

    suspend fun ensureNode(force: Boolean = false, preparedTools: RequiredToolsStatus? = null, repair: Boolean = false) {
        if (repair && !force) {
            checkToolPaths()
            val original = nodeRepairArtifact(paths.node)
            if (original != null) {
                manager.phase("检查 Node.js 与 npm", EnvironmentState.VERIFYING)
                val running = runningNode()
                check(running == null || running == original.version) {
                    "Node.js 实际版本和安装标记不一致，已保留原文件。$NODE_REPAIR"
                }
                if (running != null && npmWorks()) return
                checkAutomaticNodeLayout(paths.node)
                manager.event("使用原版本修复 Node.js ${original.version} 和 npm")
                return installNode(original, true, preparedTools, automaticFrom = original.version)
            }
        }
        installNode(selected(RuntimeComponent.NODE), force, preparedTools)
    }

    private suspend fun installNode(
        artifact: RuntimeArtifact, force: Boolean, preparedTools: RequiredToolsStatus? = null,
        automaticFrom: String? = null
    ) {
        checkToolPaths()
        // 只有一键准备在持有同一 mutation 时传入刚完成的检查，Ubuntu 更换后标记不匹配则重检。
        val reuseTools = preparedTools?.passedFor(ubuntuMarker()) == true
        if (!force && File(paths.node, "bin/node").isFile) {
            check(installedNodeVersion() != null && npmLauncherReady(paths.node)) {
                "Node.js 或 npm 不完整，请先修复运行环境。$NODE_REPAIR"
            }
            return
        }
        if (!force) check(Files.notExists(paths.node.toPath(), NOFOLLOW_LINKS) || paths.node.list()?.isEmpty() == true) {
            "原 Node.js 目录不完整，已保留原文件，请先修复运行环境。$NODE_REPAIR"
        }
        check(paths.base.usableSpace >= artifact.size*6 + DOWNLOAD_DISK_RESERVE) {
            "Node.js 下载和解压空间不足，请先清理存储；当前组件保留"
        }
        manager.phase("下载 Node.js ${artifact.version}",EnvironmentState.DOWNLOADING)
        val archive=downloadArtifact(RuntimeComponent.NODE,artifact)
        manager.phase("校验与解压 Node.js",EnvironmentState.INSTALLING)
        val staging=File(paths.runtime,"node.install")
        remove(staging)
        try {
            SafeTar.extract(archive,staging)
            val candidate=File(staging,"node-v${artifact.version}-linux-arm64")
            if (!reuseTools) manager.ensureNodeLibraries()
            manager.phase("验证 Node.js ${artifact.version}",EnvironmentState.VERIFYING)
            check(runningNode(candidate) == artifact.version) { "Node.js 候选启动检查失败，已保留原组件。$NODE_REPAIR" }
            check(npmWorks(candidate)) { "候选 npm 启动检查失败，已保留原组件。$NODE_REPAIR" }
            if (!reuseTools) manager.ensureUbuntuTools()
            // 只有已启用的 DSH 才需要兼容性保护。插件管理器由用户安装或启动 DSH 时准备。
            protectDsh(dshBeforeChange(artifact.version), candidate)
            File(candidate,".component-version").writeText(artifact.version)
            val pristine = automaticFrom?.let { previous ->
                automaticNodeTemplate(previous,artifact.version,candidate) { original ->
                    check(paths.base.usableSpace >= original.size*6 + DOWNLOAD_DISK_RESERVE) {
                        "核对原版 Node.js 的空间不足，已保留当前组件"
                    }
                    manager.phase("核对原版 Node.js $previous",EnvironmentState.DOWNLOADING)
                    val reference = downloadArtifact(RuntimeComponent.NODE,original)
                    manager.phase("检查已有的 Node.js 配置",EnvironmentState.VERIFYING)
                    val clean = File(staging,"original")
                    check(Files.notExists(clean.toPath(),NOFOLLOW_LINKS))
                    SafeTar.extract(reference,clean)
                    val directory = File(clean,"node-v$previous-linux-arm64")
                    check(Files.isDirectory(directory.toPath(),NOFOLLOW_LINKS))
                    val marker = File(directory,".component-version")
                    check(marker.createNewFile())
                    marker.writeText(previous)
                    directory
                }
            }
            currentCoroutineContext().ensureActive()
            replace("node", beforeRetain = {
                if (automaticFrom != null) {
                    check(nodeRepairArtifact(paths.node)?.version == automaticFrom) { "原版本已变化，已停止自动替换" }
                    checkAutomaticNodeLayout(paths.node,checkNotNull(pristine))
                }
            }) {
                changes.commit { check(candidate.renameTo(paths.node)) { "无法提交 Node.js 组件" } }
            }
            val meta=paths.metadata()
            if(meta.optBoolean("ready"))paths.atomic("installed.json",meta.put("node",artifact.version).toString())
        } finally { withContext(NonCancellable) { remove(staging) } }
    }
    internal val maintenance = object : BackendMaintenance {
        override val controls = ComponentControls.UBUNTU_NODE
        override val supportsBaseInstallation = true
        override val supportsFixedHealth = true
        override val completeTools: suspend () -> Unit = {
            check(manager.mutation.isLocked && manager.state.value.operation == "component-tools")
            manager.ensureUbuntuTools()
            manager.verifyPreparedBase(evaluateBackends = false)
        }
        override val dshInstaller = object : DshInstaller {
            override suspend fun prepareTools() {
                if (!manager.requiredTools.value.passed) manager.ensureUbuntuTools()
            }

            override suspend fun prepare(range: String?, upgradeNode: Boolean) {
                if (upgradeNode) ensureDshNode(range) else checkNodeRange(range)
                manager.ensurePnpm()
            }

            override fun installedBase() = DshPackageBase(
                installedUbuntuVersion() ?: error("Ubuntu 镜像版本信息缺失"),
                installedNodeVersion() ?: error("Node.js 版本信息缺失"),
            )
        }

        override val clientInstalled get() = state.value.let {
            it.clientInstalled && !changes.recoveryPending &&
                RuntimeCatalog.find(RuntimeComponent.UBUNTU, it.ubuntuVersion) != null && it.nodeVersion.matches(VERSION)
        }
        override fun baseReady() = this@RuntimeComponents.baseReady()
        override fun canRunNode() = this@RuntimeComponents.canRunNode()
        override val npmMissing get() = state.value.npmMissing
        override fun canRepair(ready: Boolean) = canRepairBase(state.value, ready, changes.recoveryPending || journalPending(),
            manager.state.value.update == UpdateState.RECOVERY_REQUIRED)

        override suspend fun execute(change: ComponentChange) {
            check(manager.mutation.isLocked && manager.state.value.operation == change.label)
            if (change.operation == ComponentOperation.UNINSTALL) uninstallLocked(change.component)
            else installLocked(change.component, change.operation == ComponentOperation.REINSTALL, requireNotNull(change.version))
        }
    }

    fun install(component: RuntimeComponent, force: Boolean = false, version: String? = null) =
        manager.changeComponent(ComponentChange(component,
            if (force) ComponentOperation.REINSTALL else ComponentOperation.INSTALL, version))

    fun uninstall(component: RuntimeComponent) =
        manager.changeComponent(ComponentChange(component, ComponentOperation.UNINSTALL))

    private suspend fun installLocked(component: RuntimeComponent, force: Boolean, version: String) {
        manager.backends.tracking.requireAvailable()
        recover()
        checkToolPaths()
        // 重试恢复原选定版本。当前任务已取代旧重试，不能再让手动选择入口使本次重试失效。
        if (selected(component).version != version) persistVersion(component, version)
        try {
            when(component) {
                RuntimeComponent.NODE -> {
                    check(installedUbuntuVersion()!=null) { "请先安装已知版本的 Ubuntu，再安装 Node.js" }
                    ensureNode(force)
                }
                RuntimeComponent.UBUNTU -> {
                    val base = readBase(paths.metadata())
                    check(force || !base.incompleteUbuntu) { UBUNTU_REPAIR_NOTICE }
                    // 部分提交的镜像由原初始化入口续接。单组件安装不能移动它或自行改换版本。
                    check(force || base.ubuntuInstalled || pendingUbuntu(paths.root) == null) {
                        "Ubuntu 安装尚未提交，请先继续准备基础环境"
                    }
                    if(force || !base.ubuntuInstalled) {
                        val artifact=selected(component)
                        val protected = dshBeforeChange()
                        manager.phase("下载 Ubuntu ${artifact.version}",EnvironmentState.DOWNLOADING)
                        // 只在替换事务内通过 ensureBase 下载一次镜像。
                        replace("ubuntu") { manager.ensureBase(); manager.ensureUbuntuTools(); protectDsh(protected) }
                    } else manager.ensureUbuntuTools()
                    val meta=paths.metadata()
                    if(meta.optBoolean("ready"))paths.atomic("installed.json",meta.put("ubuntu",installedUbuntuVersion()).toString())
                }
            }
            refresh()
            manager.state.update { it.copy(stage="${if(component==RuntimeComponent.UBUNTU)"Ubuntu" else "Node.js"} 安装完成",error="",failure=null,bytes=0,total=-1,download=null) }
        } finally { refresh();manager.state.update { it.copy(download=null) } }
    }

    private suspend fun uninstallLocked(component: RuntimeComponent) {
        manager.backends.requireIdle()
        check(manager.fileTransfers.state.value.isEmpty()) { "请等待文件操作完成" }
        recover();checkToolPaths()
        val targets=if(component==RuntimeComponent.UBUNTU)listOf(paths.root,paths.stage) else listOf(paths.node,paths.pnpm,paths.nodeCache)
        targets.forEach(::owned)
        manager.phase("正在卸载 ${if(component==RuntimeComponent.UBUNTU)"Ubuntu" else "Node.js"}",EnvironmentState.INSTALLING)
        val journal=JSONObject().put("component",if(component==RuntimeComponent.UBUNTU)"ubuntu" else "node").put("action","uninstall")
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            changes.finishJournal(::journalPending) {
                check(!journalPending()) { "存在待恢复的组件，请先修复运行环境" }
                val raw = journal.toString()
                paths.atomic("component-transaction", raw)
                recoverLocked(raw)
            }
            refresh()
        }
        com.tanuki.storage.L2sStore.collectUnreferenced(paths)
        manager.state.update { it.copy(stage="组件已卸载，项目、会话与其他组件保留",error="",failure=null,download=null) }
    }
    /** 更新检查/安装等会写版本元数据的流程；切换或卸载期间必须拒绝。 */
    private fun updateBusy():Boolean = manager.state.value.update in setOf(
        UpdateState.CHECKING,UpdateState.STAGING,UpdateState.TESTING,UpdateState.WAITING,
        UpdateState.BACKUP,UpdateState.SWITCHING,UpdateState.RESTORING,UpdateState.RESTORED_PENDING_CHECK,UpdateState.RECOVERY_REQUIRED)

    /**
     * 卸载非当前 DSH 程序版本。先校验当前/运行/更新占用，再走“改名隔离 → 提交日志 → 删除”的两阶段事务；
     * 失败可回滚，且只删除 `engines/<version>` 与隔离目录，不触碰用户数据、项目、快照和共享缓存。
     */
    fun uninstallDsh(version: String? = null) = manager.launchExclusive("component-uninstall-dsh", FailureRetry("DSH_UNINSTALL", version)) {
        recover()
        val selected=version?.trim().orEmpty()
        val meta=paths.metadata()
        DshUninstall.requireUninstallable(selected,meta.optString("dsh"),DshVersions.installedVersions(paths.engines),
            serviceStopped=manager.state.value.service in setOf(ServiceState.STOPPED,ServiceState.FAILED,ServiceState.INTERRUPTED),
            updateBusy=updateBusy(),busy=false,liveChild=manager.hasLiveChild)
        check(manager.versionGate.tryEnter()) { DshVersionGate.BUSY_MESSAGE }
        try {
            val target=File(paths.engines,selected)
            val quarantine=File(paths.runtime,"dsh-$selected.uninstall")
            owned(target);owned(quarantine)
            manager.phase("卸载 DSH $selected 程序",EnvironmentState.INSTALLING)
            var cleanupWarning=""
            try {
                changes.finishJournal(::journalPending) {
                    check(!journalPending()) { "存在待恢复的组件，请先修复运行环境" }
                    owned(target)
                    owned(quarantine)
                    DshUninstall.apply(selected,target,quarantine,
                        journal={phase->paths.atomic("component-transaction",
                            JSONObject().put("component","dsh").put("action","uninstall").put("version",selected).put("phase",phase).toString())},
                        clearJournal={paths.deleteState("component-transaction")},
                        delete={RuntimeManager.deleteTree(it)})
                }
            } finally { runCatching { refresh(false) } }
            // 只回收不再被任何目录引用的硬链接载荷；共享 userdata/workspaces/backups 与安装归档不在此删除。
            runCatching { com.tanuki.storage.L2sStore.collectUnreferenced(paths) }
                .onFailure { cleanupWarning="；共享缓存回收未完成（用户数据未删除）：${it.message ?: "请稍后重试"}" }
            refresh()
            manager.state.update { it.copy(stage="DSH $selected 已卸载；配置、会话、扩展、项目与其他版本保留$cleanupWarning",error="",failure=null,download=null) }
            manager.event("DSH $selected 程序已卸载；用户数据、快照与其他已安装版本保留")
        } finally { manager.versionGate.exit() }
    }
    /**
     * 在已安装程序之间切换当前版本。只改写 installed.json 并保留切换前数据快照；
     * 不重新下载、不删除目标或旧版本程序；较旧目标仍由数据兼容规则拒绝。
     */
    internal suspend fun switchDshLocked(version: String?, selected: RuntimeBackend) {
        check(manager.mutation.isLocked && manager.state.value.operation == "component-switch-dsh")
        recover()
        check(!manager.state.value.update.protectsData) { "请先处理上次更新恢复，再切换已安装版本" }
        check(manager.versionGate.tryEnter()) { DshVersionGate.BUSY_MESSAGE }
        try {
            val target=version?.trim().orEmpty()
            val meta=paths.metadata()
            val current=meta.optString("dsh")
            DshSwitch.requireSwitchable(target,current,DshVersions.installedVersions(paths.engines),
                targetLockVerified=DshVersions.isLockVerified(paths.engines,target),
                serviceStopped=manager.state.value.service in setOf(ServiceState.STOPPED,ServiceState.FAILED,ServiceState.INTERRUPTED),
                busy=false,liveChild=manager.hasLiveChild,updateBusy=updateBusy())
            // 恢复旧事务后重读当前后端的安装标记，不以页面上的清单代替。
            check(selected.maintenance.canRunNode()) { "请先准备或修复基础环境，再切换 DSH 版本" }
            // 目标可能是在较新 Node 下安装的备用程序；当前 Node 降级后必须在这里拒绝，
            // 否则切换成功后 start 才失败，而旧版回切又会被数据兼容规则拦住。
            manager.phase("检查 DSH $target 与当前 Node.js 的兼容性",EnvironmentState.VERIFYING)
            checkDshNodeCompatibility(target)
            // 兼容性检查完成后再次确认，不把已失效的手选方式换成临时后端写入快照。
            if (manager.backends.maintenanceAccess().requireReady(MaintenanceTask.SWITCH_DSH) !== selected)
                throw LaunchSelectionRequired()
            val snapshot = changes.withDataFiles {
                DshSwitch.apply(meta,target,
                    snapshot={
                        manager.phase("保存当前版本的数据快照",EnvironmentState.INSTALLING)
                        com.tanuki.storage.DataSnapshots.create(paths).name
                    },
                    write={paths.atomic("installed.json",it.toString())})
            }
            refresh()
            manager.state.update { it.copy(stage="已切换到 DSH $target；旧版本程序与切换前快照保留",error="",failure=null,download=null) }
            manager.event("DSH 已切换到 $target；未重新下载或删除版本，切换前快照 $snapshot 保留")
        } finally { manager.versionGate.exit() }
    }
    companion object { private val VERSION=DshVersions.VERSION }
}
