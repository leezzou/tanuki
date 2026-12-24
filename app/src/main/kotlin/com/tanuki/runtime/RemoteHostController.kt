package com.tanuki.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 远程主机设置面板状态；saved 是当前活动配置，profiles 是命名连接库。 */
data class RemoteHostUiState(
    val saved: RemoteHostConfig? = null,
    val status: RemoteHostStatus = RemoteHostStatus(),
    val busy: Boolean = false,
    val message: String = "",
    val error: String = "",
    val pendingFingerprint: String? = null,
    val pendingHost: String = "",
    val profiles: List<RemoteHostProfile> = emptyList(),
    val activeProfileId: String? = null,
    /** 当前活动配置的来源，独立于最近使用的命名连接。 */
    val sourceProfileId: String? = null,
    val stage: RemoteConnectionStage? = null,
    val completedStages: Set<RemoteConnectionStage> = emptySet(),
    val failure: RemoteFailureInfo? = null,
    val attemptSucceeded: Boolean = false,
    val localPort: Int? = null,
    /** 最近一次尝试使用的配置；失败后“重试/返回修改”必须用它，而不是上一次成功的 saved。 */
    val attemptConfig: RemoteHostConfig? = null,
    val attemptProfileId: String? = null
)

sealed interface RemoteAttemptResult {
    data class HostKeyConfirmation(val fingerprint: String) : RemoteAttemptResult
    data class Success(val message: String, val localPort: Int? = null) : RemoteAttemptResult
    data class Failure(val message: String) : RemoteAttemptResult
}

/**
 * 远程主机连接流程：校验配置 -> 首次主机密钥确认 -> SSH 认证/端口转发 -> 远程 DSH 探测 -> 切换 origin。
 *
 * 任何失败都会关闭隧道并回退本地；token 只用于本机 loopback 启动 URL，不写日志。
 * 阶段进度与结构化错误只用于展示，不改变严格的主机密钥校验。
 */
class RemoteHostController(
    private val storage: RemoteHostStorage,
    private val transport: SshTransport,
    private val scope: CoroutineScope,
    private val machine: RemoteHostMachine,
    private val onStatus: (RemoteHostStatus) -> Unit = {},
    private val httpProbe: (Int) -> Boolean = { RemoteHttpProbe.probe(it) },
    /** 在切换主机端点前交换 Cookie 容器；失败时拒绝远程连接/回退。 */
    private val activateScope: (String) -> Unit = {},
    /** 命名连接库；为空时仍可连接，只是不能保存到“我的连接”。 */
    private val profileStore: RemoteHostProfileStore? = null
) {
    private val mutex = Mutex()
    private val mutableUi = MutableStateFlow(RemoteHostUiState(status = machine.status))
    val ui: StateFlow<RemoteHostUiState> = mutableUi.asStateFlow()

    @Volatile private var tunnel: SshTunnel? = null
    private var watchJob: Job? = null
    private var pending: PendingConnection? = null
    private var connectionSerial = 0

    init {
        scope.launch {
            val saved = runCatching { storage.load() }.getOrElse { error ->
                mutableUi.update { it.copy(error = "已保存的远程配置无法读取：${friendlyStorage(error)}") }
                null
            }
            val source = saved?.let { runCatching { storage.sourceProfileId() }.getOrNull() }
            mutableUi.update { it.copy(saved = saved, sourceProfileId = source) }
            refreshProfiles()
        }
    }

    /** 返回是否接收本次测试；拒绝并发时，调用方不能进入等待结果的状态。 */
    fun test(config: RemoteHostConfig, profileId: String? = null): Boolean =
        launchAttempt(config, keepTunnel = false, profileId = profileId)

    // 仅从配置重连的入口沿用已知来源；向导显式传入空 ID 表示新增。
    fun connect(config: RemoteHostConfig, profileId: String? = sourceProfileIdFor(config)) {
        launchAttempt(config, keepTunnel = true, profileId = profileId)
    }

    /** 连接命名连接：先标记“上次使用”，再走与手动配置相同的严格流程。 */
    fun connectProfile(profile: RemoteHostProfile) {
        scope.launch {
            runCatching { profileStore?.activate(profile.id) }
            refreshProfiles()
            connect(profile.config, profile.id)
        }
    }

    /**
     * 保存命名连接。
     *
     * @param connect 保存后立即连接；连接仍会重新执行主机密钥/认证/DSH 探测。
     */
    fun saveProfile(name: String, config: RemoteHostConfig, id: String?, connect: Boolean) {
        scope.launch {
            val store = profileStore
            if (store == null) {
                mutableUi.update { it.copy(error = "命名连接库不可用，未保存；本次仍可直接连接") }
                if (connect) connect(config)
                return@launch
            }
            val profile = runCatching { store.save(name, config, id) }.getOrElse { error ->
                mutableUi.update { it.copy(error = error.message ?: "保存连接失败，请重试") }
                return@launch
            }
            runCatching { store.activate(profile.id) }
            refreshProfiles()
            mutableUi.update {
                it.copy(
                    message = "已保存连接“${profile.name}”",
                    error = "",
                    activeProfileId = profile.id
                )
            }
            if (connect) connect(config, profile.id)
        }
    }

    /** 删除命名连接及加密凭据；当前已建立的远程会话不受影响，直到用户断开。 */
    fun deleteProfile(id: String) {
        if (!canDeleteProfile()) return
        scope.launch {
            mutex.withLock {
                if (canDeleteProfile() && pending == null) deleteProfileLocked(id)
            }
        }
    }

    private fun canDeleteProfile(): Boolean = mutableUi.value.let {
        RemoteWizardAttemptGuard.canOpen(it.busy, it.pendingFingerprint)
    }

    private fun deleteProfileLocked(id: String) {
        val store = profileStore ?: return
        val removed = runCatching { store.list().firstOrNull { it.id == id } }.getOrNull()
        runCatching { store.delete(id) }.getOrElse { error ->
            mutableUi.update { it.copy(error = error.message ?: "删除连接失败，请重试") }
            return
        }
        val identity = removed?.config?.hostIdentity()
        if (identity != null && !store.identityUsedByOthers(identity, id)) {
            // 只有没有其他连接复用同一主机身份时才清理信任指纹，避免误伤。
            runCatching { storage.forgetFingerprint(identity) }
        }
        // 成功连接会把同一份凭据复制到活动配置存储；删除命名连接时必须同步清掉这份副本，
        // 否则重启后仍可通过“连接当前配置”使用已被删除的凭据。只清活动配置，不动 known_hosts。
        // 归属以写入时记录的稳定 sourceProfileId 为准：编辑同一 profile 的目标后，host/user/端口
        // 已经变化，不能再用它们判断；同服务的另一条 profile 也不能被误删。
        val sourceId = runCatching { storage.sourceProfileId() }.getOrNull()
        // 手动连接没有来源 ID，不按服务器地址猜测它属于哪个命名连接。
        val removeActiveCopy = sourceId == id
        val activeCleared = if (removeActiveCopy) {
            runCatching { storage.clearConfig() }.isSuccess
        } else {
            false
        }
        refreshProfiles()
        mutableUi.update {
            val state = if (it.attemptProfileId != id) it else it.copy(
                attemptConfig = null,
                attemptProfileId = null,
                failure = null,
                stage = null,
                completedStages = emptySet(),
                attemptSucceeded = false,
                localPort = null
            )
            state.copy(
                saved = if (activeCleared) null else it.saved,
                sourceProfileId = if (activeCleared) null else it.sourceProfileId,
                message = "已删除连接${removed?.name?.let { name -> "“$name”" } ?: ""}；当前远程会话不受影响",
                error = if (removeActiveCopy && !activeCleared) {
                    "已删除连接，但活动配置副本清理失败；请使用“清除当前活动配置”"
                } else {
                    ""
                }
            )
        }
    }

    /** 用户核对指纹后继续首次连接；完成认证和所选模式的检查后写入信任。 */
    fun confirmHostKey() {
        scope.launch { confirmHostKeyNow() }
    }

    internal suspend fun confirmHostKeyNow(): RemoteAttemptResult {
        val value = pending ?: return RemoteAttemptResult.Failure("没有待确认的主机密钥")
        pending = null
        mutableUi.update { it.copy(busy = true, pendingFingerprint = null, pendingHost = "") }
        return attempt(value.config, value.keepTunnel, value.fingerprint, value.profileId)
    }

    fun cancelHostKey() {
        val value = pending ?: return
        pending = null
        mutableUi.update {
            it.copy(
                pendingFingerprint = null,
                pendingHost = "",
                busy = false,
                failure = null,
                stage = null,
                completedStages = emptySet()
            )
        }
        if (!value.keepTunnel && machine.status.sshConnected) {
            // 测试连接不改变活动端点；取消测试必须保留原来的远程 A。
            publish(machine.status, message = "已取消连接测试，继续使用当前远程连接", clearAttempt = true)
            return
        }
        machine.remoteDisconnected("已取消首次主机密钥确认，继续使用本地运行时")
        publish(machine.status, message = machine.status.message, clearAttempt = true)
    }

    /** 在同一条已认证的连接上打开独立通道。排队期间即使端口被复用也不改连其他主机。 */
    suspend fun openAgent(program: List<String>, agentConnectionId: Int): AgentPipe {
        val args = AgentProcess.checked(program)
        return withAgentPipe(agentConnectionId) { it.openAgent(args) }
    }

    internal suspend fun openAgentSetup(request: AgentSetupRequest, agentConnectionId: Int): AgentPipe =
        withAgentPipe(agentConnectionId) { it.openAgentSetup(request) }

    private suspend fun withAgentPipe(agentConnectionId: Int, open: suspend (SshTunnel) -> AgentPipe): AgentPipe {
        val current = tunnel ?: throw RemoteHostFailure("请先连接 SSH 主机")
        return mutex.withLock {
            check(tunnel === current && current.isAlive() && machine.status.sshConnected &&
                machine.status.agentConnectionId == agentConnectionId) { "远程主机已切换，请重新选择" }
            val pipe = open(current)
            if (tunnel !== current || !current.isAlive()) {
                pipe.close()
                throw RemoteHostFailure("远程主机已断开")
            }
            pipe
        }
    }

    fun disconnect() {
        scope.launch { disconnectNow() }
    }

    /** 本地连接代次防止延迟的确认误停新连接。远端还会校验进程的随机代次。 */
    fun stopManagedRemote(connectionId: Int) {
        if (mutableUi.value.busy || mutableUi.value.pendingFingerprint != null) return
        scope.launch { stopManagedNow(connectionId) }
    }

    internal suspend fun stopManagedNow(connectionId: Int) = mutex.withLock {
        val active = tunnel ?: return@withLock
        if (active.managed == null || !active.isAlive() || !machine.status.connected ||
            machine.status.managedConnectionId != connectionId || pending != null) return@withLock
        mutableUi.update {
            it.copy(busy = true, stage = null, failure = null, error = "", message = "正在停止托管 DSH…")
        }
        val stopped = try {
            active.stopManaged()
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        // 停止响应丢失时不能继续向可能已被复用的远端端口发送认证请求。
        disconnectLocked(
            if (stopped) "托管 DSH 已停止，已切回本地运行时"
            else "未确认托管 DSH 已停止，已断开。请在电脑上检查实例状态"
        )
    }

    internal suspend fun disconnectNow() = mutex.withLock {
        disconnectLocked("已断开远程主机，WebView 已切回本地运行时")
    }

    private fun disconnectLocked(message: String) {
        closeTunnel()
        val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
        machine.remoteDisconnected(message)
        publish(
            machine.status.copy(error = cookieError.orEmpty()),
            message = machine.status.message,
            error = cookieError.orEmpty(),
            clearAttempt = true
        )
    }

    fun forget() {
        scope.launch { forgetNow() }
    }

    internal suspend fun forgetNow() = mutex.withLock {
        closeTunnel()
        val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
        val cleared = runCatching { storage.clear() }.isSuccess
        machine.remoteDisconnected(
            if (cleared) "已清除远程主机配置，WebView 已切回本地运行时"
            else "已断开远程主机，但清除本机配置失败；请重试"
        )
        publish(
            machine.status.copy(error = cookieError.orEmpty()),
            message = machine.status.message,
            saved = if (cleared) null else mutableUi.value.saved,
            error = cookieError ?: if (cleared) "" else "远程主机配置清除失败，请重试",
            clearAttempt = true
        )
    }

    fun close() {
        watchJob?.cancel()
        watchJob = null
        tunnel?.close()
        tunnel = null
    }

    private fun launchAttempt(config: RemoteHostConfig, keepTunnel: Boolean, profileId: String? = null): Boolean {
        if (mutableUi.value.busy || mutableUi.value.pendingFingerprint != null) return false
        mutableUi.update {
            it.copy(
                busy = true,
                error = "",
                message = "正在校验远程主机配置…",
                pendingFingerprint = null,
                pendingHost = "",
                stage = RemoteConnectionStage.TCP,
                completedStages = emptySet(),
                failure = null,
                attemptSucceeded = false,
                localPort = null,
                attemptConfig = config,
                attemptProfileId = profileId
            )
        }
        scope.launch { attempt(config, keepTunnel, profileId = profileId) }
        return true
    }

    internal suspend fun attempt(
        config: RemoteHostConfig,
        keepTunnel: Boolean,
        forcedFingerprint: String? = null,
        profileId: String? = null
    ): RemoteAttemptResult = mutex.withLock {
        pending = null
        // 直接调用 attempt 的测试/内部路径也要记录本次配置/来源，保证失败重试与删除清理可定位。
        mutableUi.update { it.copy(attemptConfig = config, attemptProfileId = profileId) }
        val problem = config.validationError()
        // 配置本身无效时不要拆掉已经连着的远程隧道。
        if (problem != null) return failWith(RemoteConnectionErrors.validation(problem), keepTunnel = false)
        val identity = config.hostIdentity()
            ?: return failWith(RemoteConnectionErrors.validation("远程主机身份无效"), keepTunnel = false)
        val host = config.displayName()

        mutableUi.update {
            it.copy(
                busy = true,
                error = "",
                message = if (config.relay != null) {
                    "正在通过中继 ${config.relay.endpointLabel()} 配对 $host…"
                } else {
                    "正在连接 ${config.user}@$host:${config.sshPort}…"
                },
                pendingFingerprint = null,
                stage = RemoteConnectionStage.TCP,
                completedStages = emptySet(),
                failure = null,
                attemptSucceeded = false,
                localPort = null
            )
        }
        if (keepTunnel) {
            // 先切到本地 Cookie 作用域，再撤销旧远程端点；失败时保留原连接。
            val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
            if (cookieError != null) {
                return failWith(RemoteConnectionErrors.validation(cookieError), keepTunnel = false)
            }
            closeTunnel()
            machine.remoteConnecting(host, config.sshOnly)
            onStatus(machine.status)
        }
        try {
            val trusted = forcedFingerprint ?: storage.knownFingerprint(identity)
            if (trusted == null) {
                publishStage(RemoteConnectionStage.TCP)
                val probe = probeHostKey(config)
                pending = PendingConnection(config, keepTunnel, probe.fingerprint, mutableUi.value.attemptProfileId)
                mutableUi.update {
                    it.copy(
                        busy = false,
                        pendingFingerprint = probe.fingerprint,
                        pendingHost = host,
                        message = "首次连接 $host，请核对主机密钥指纹后确认",
                        stage = RemoteConnectionStage.SSH_HANDSHAKE,
                        completedStages = setOf(
                            RemoteConnectionStage.TCP,
                            RemoteConnectionStage.SSH_HANDSHAKE
                        )
                    )
                }
                return RemoteAttemptResult.HostKeyConfirmation(probe.fingerprint)
            }
            openAndVerify(config, identity, trusted, keepTunnel, profileId)
        } catch (error: Throwable) {
            failWith(RemoteConnectionErrors.from(error, mutableUi.value.stage), keepTunnel, error)
        } finally {
            mutableUi.update { it.copy(busy = false) }
        }
    }

    private suspend fun openAndVerify(
        config: RemoteHostConfig,
        identity: String,
        fingerprint: String,
        keepTunnel: Boolean,
        profileId: String?
    ): RemoteAttemptResult {
        mutableUi.update {
            it.copy(
                message = if (config.sshOnly) {
                    "正在验证 SSH 连接…"
                } else if (config.relay != null) {
                    "正在通过中继建立 SSH 通道并检测远程 DSH…"
                } else {
                    "正在建立 SSH 隧道并检测远程 DSH…"
                },
                busy = true,
                failure = null,
                stage = RemoteConnectionStage.TCP,
                completedStages = emptySet(),
                attemptSucceeded = false,
                localPort = null
            )
        }
        publishStage(RemoteConnectionStage.TCP)
        var candidate: SshTunnel? = null
        try {
            // 测试只认证 SSH 和检查前置条件。传输层根本拿不到安装或启动指令。
            val checkOnly = !keepTunnel && config.installLatest
            val target = if (checkOnly) config.copy(managed = false, installLatest = false, sshOnly = true) else config
            candidate = openTunnel(target, fingerprint)
            if (checkOnly) {
                publishStage(RemoteConnectionStage.MANAGED_CHECK)
                candidate.checkManagedPrerequisites()
            }
            val managed = candidate.managed
            if (target.managed != (managed != null)) throw ManagedDshProtocol.failure("")
            val stages = RemoteConnectionStage.forMode(config.sshOnly, checkOnly).toSet()
            val port = candidate.localPort.takeUnless { target.sshOnly }
            if (port != null) {
                publishStage(RemoteConnectionStage.PORT_FORWARD)
                publishStage(RemoteConnectionStage.DSH_PROBE)
                if (!httpProbe(port)) {
                    if (managed != null) throw RemoteHostFailure("托管 DSH 未响应，请检查远端实例状态")
                    throw RemoteHostFailure(
                        "远程 DSH 端口未响应；请确认远程 DSH 已启动并监听 127.0.0.1:${config.remoteDshPort}"
                    )
                }
            }
            runCatching { storage.trustFingerprint(identity, fingerprint) }.getOrElse {
                throw RemoteHostFailure("主机密钥信任记录无法保存，已取消远程连接")
            }
            if (!keepTunnel) {
                candidate.close()
                candidate = null
                publishStage(RemoteConnectionStage.COMPLETE)
                val message = when {
                    checkOnly -> "SSH、Node.js 和 npm 检查通过。连接时才会准备 DSH。"
                    config.sshOnly -> "SSH 认证通过。新建对话时将启动所选 Agent。"
                    managed != null -> "托管 DSH 已就绪。关闭向导后仍会运行，连接后可手动停止。"
                    else -> "连接测试成功：SSH 认证通过，远程 DSH 端口可达"
                }
                mutableUi.update {
                    it.copy(
                        busy = false,
                        error = "",
                        message = message,
                        attemptSucceeded = true,
                        localPort = port,
                        stage = RemoteConnectionStage.COMPLETE,
                        completedStages = stages,
                        failure = null
                    )
                }
                return RemoteAttemptResult.Success(message, port)
            }
            runCatching { storage.save(config, profileId) }.getOrElse {
                throw RemoteHostFailure("凭据无法加密保存，已取消远程连接")
            }
            val endpoint = if (port == null) null else {
                (if (managed != null) managed.endpoint(port) else config.endpointFor(port))
                    ?: throw RemoteHostFailure("本机 SSH 隧道端口无效")
            }
            if (endpoint != null && switchScope(config.cookieScope()) != null) {
                throw RemoteHostFailure("无法隔离主机 Cookie，已取消远程连接")
            }
            val established = candidate
            closeTunnel()
            tunnel = established
            candidate = null
            val serial = ++connectionSerial
            if (endpoint == null) {
                machine.sshConnected(config.displayName(), fingerprint, serial, config.cookieScope())
            } else {
                machine.remoteConnected(
                    endpoint,
                    config.displayName(),
                    established.localPort,
                    fingerprint,
                    config.cookieScope(),
                    managedConnectionId = if (managed != null) serial else null,
                    agentConnectionId = serial
                )
            }
            publishStage(RemoteConnectionStage.COMPLETE)
            publish(
                machine.status,
                message = machine.status.message,
                saved = config,
                sourceProfileId = profileId,
                attemptSucceeded = true,
                localPort = port,
                stage = RemoteConnectionStage.COMPLETE,
                completedStages = stages
            )
            watchTunnel(established)
            return RemoteAttemptResult.Success(machine.status.message, port)
        } catch (error: Throwable) {
            candidate?.close()
            throw error
        }
    }

    private fun watchTunnel(value: SshTunnel) {
        watchJob?.cancel()
        watchJob = scope.launch {
            while (isActive) {
                delay(5_000)
                if (tunnel !== value) return@launch
                if (!value.isAlive()) {
                    mutex.withLock {
                        if (tunnel === value) {
                            closeTunnel()
                            val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
                            machine.remoteFailed(
                                if (cookieError == null) "SSH 隧道已断开" else "SSH 隧道已断开；$cookieError"
                            )
                            publish(
                                machine.status,
                                message = machine.status.message,
                                error = machine.status.error,
                                failure = RemoteFailureInfo(
                                    stage = null,
                                    kind = RemoteFailureKind.NETWORK,
                                    reason = "SSH 隧道已断开",
                                    suggestion = "已切回本地运行时；检查网络后重新连接远程主机"
                                )
                            )
                        }
                    }
                    return@launch
                }
            }
        }
    }

    private fun failWith(
        info: RemoteFailureInfo,
        keepTunnel: Boolean,
        cause: Throwable? = null
    ): RemoteAttemptResult {
        val message = info.message
        val wasConnecting = machine.status.phase == RemotePhase.CONNECTING || machine.status.sshConnected
        if (keepTunnel && wasConnecting) {
            closeTunnel()
            val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
            machine.remoteFailed(if (cookieError == null) message else "$message；$cookieError")
            publish(
                machine.status,
                message = machine.status.message,
                error = machine.status.error,
                failure = info,
                stage = info.stage ?: mutableUi.value.stage,
                completedStages = mutableUi.value.completedStages
            )
        } else {
            mutableUi.update {
                it.copy(
                    busy = false,
                    error = message,
                    message = "",
                    failure = info,
                    stage = if (info.kind == RemoteFailureKind.VALIDATION) null else info.stage ?: it.stage,
                    completedStages = if (info.kind == RemoteFailureKind.VALIDATION) {
                        emptySet()
                    } else {
                        it.completedStages
                    },
                    attemptSucceeded = false
                )
            }
        }
        // cause 仅用于保留异常类型判断，错误文案已由映射器固定，不输出异常原文。
        if (cause is RemoteHostKeyChangedException) {
            mutableUi.update {
                it.copy(
                    error = RemoteConnectionErrors.from(cause, info.stage).message
                )
            }
        }
        return RemoteAttemptResult.Failure(mutableUi.value.error.ifBlank { message })
    }

    private fun switchScope(scope: String): String? =
        runCatching { activateScope(scope) }.exceptionOrNull()?.let { "主机 Cookie 隔离失败，请重启应用后重试" }

    private fun closeTunnel() {
        watchJob?.cancel()
        watchJob = null
        tunnel?.close()
        tunnel = null
    }

    private fun publish(
        status: RemoteHostStatus,
        message: String,
        saved: RemoteHostConfig? = mutableUi.value.saved,
        error: String = "",
        failure: RemoteFailureInfo? = null,
        stage: RemoteConnectionStage? = null,
        completedStages: Set<RemoteConnectionStage> = emptySet(),
        attemptSucceeded: Boolean = false,
        localPort: Int? = null,
        clearAttempt: Boolean = false,
        sourceProfileId: String? = mutableUi.value.sourceProfileId
    ) {
        mutableUi.update {
            it.copy(
                saved = saved,
                sourceProfileId = sourceProfileId.takeIf { saved != null },
                status = status,
                busy = false,
                message = message,
                error = error,
                pendingFingerprint = null,
                pendingHost = "",
                failure = failure,
                stage = stage,
                completedStages = completedStages,
                attemptSucceeded = attemptSucceeded,
                localPort = localPort,
                attemptConfig = if (clearAttempt) null else it.attemptConfig,
                attemptProfileId = if (clearAttempt) null else it.attemptProfileId
            )
        }
        onStatus(status)
    }

    private fun publishStage(stage: RemoteConnectionStage) {
        mutableUi.update { current ->
            val existing = current.stage
            if (existing != null && existing.order > stage.order) {
                current
            } else {
                current.copy(
                    stage = stage,
                    completedStages = current.completedStages +
                        RemoteConnectionStage.forMode(current.attemptConfig?.sshOnly == true).filter { it.order < stage.order }
                )
            }
        }
    }

    private suspend fun probeHostKey(config: RemoteHostConfig): HostKeyProbe {
        val staged = transport as? StagedSshTransport
        return if (staged != null) {
            staged.probeHostKey(config) { publishStage(it) }
        } else {
            publishStage(RemoteConnectionStage.TCP)
            transport.probeHostKey(config).also { publishStage(RemoteConnectionStage.SSH_HANDSHAKE) }
        }
    }

    private suspend fun openTunnel(config: RemoteHostConfig, fingerprint: String): SshTunnel {
        val staged = transport as? StagedSshTransport
        return if (staged != null) {
            staged.open(config, fingerprint) { publishStage(it) }
        } else {
            publishStage(RemoteConnectionStage.TCP)
            publishStage(RemoteConnectionStage.SSH_HANDSHAKE)
            publishStage(RemoteConnectionStage.AUTHENTICATION)
            transport.open(config, fingerprint).also { if (!config.sshOnly) publishStage(RemoteConnectionStage.PORT_FORWARD) }
        }
    }

    private fun refreshProfiles() {
        val store = profileStore ?: return
        val profiles = runCatching { store.list() }.getOrElse { emptyList() }
        val active = runCatching { store.activeId() }.getOrNull()
        mutableUi.update { it.copy(profiles = profiles, activeProfileId = active) }
    }

    /** 存储层异常可能包含路径等本机信息；这里只保留可操作的中文原因。 */
    private fun friendlyStorage(error: Throwable): String =
        error.message?.takeIf { it.startsWith("连接") || it.startsWith("中继") || it.startsWith("已保存") }
            ?: "请重试，或删除本机远程配置后重新添加"

    /**
     * 公开 connect 路径的来源推断：
     * - 失败重试：本次 attemptConfig 相同，沿用 attemptProfileId；
     * - 重启后“连接当前配置”：与已保存活动配置完全相同，沿用持久化的 sourceProfileId；
     * - 新的手工配置：不继承旧来源，避免把新配置归到旧 profile。
     */
    private fun sourceProfileIdFor(config: RemoteHostConfig): String? {
        val current = mutableUi.value
        if (current.attemptConfig == config && current.attemptProfileId != null) {
            return current.attemptProfileId
        }
        val stored = runCatching { storage.load() }.getOrNull()
        if (stored == config) {
            return runCatching { storage.sourceProfileId() }.getOrNull()
        }
        return null
    }

    private data class PendingConnection(
        val config: RemoteHostConfig,
        val keepTunnel: Boolean,
        val fingerprint: String,
        val profileId: String?
    )
}
