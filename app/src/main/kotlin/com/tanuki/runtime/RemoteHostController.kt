package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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
    /** 只归属最近一次候选的结果。主机断线会清掉候选，恢复时单独核对 saved。 */
    val attemptConfig: RemoteHostConfig? = null,
    val attemptProfileId: String? = null,
    /** 与已建立连接的 agentConnectionId 分离。仅在这次候选仍可取消时有效。 */
    val cancellableAttemptId: Long? = null,
    /** 终态仍保留本次编号，向导不必保留已被删除的登录凭据来匹配错误。 */
    val attemptReceipt: Long? = null,
    /** 测试失败后仍只允许重新测试，不能隐式改为连接或安装。 */
    val attemptTestOnly: Boolean = false,
    /** 只在修改已保存的直连电脑期间核对来源，不把候选凭据写入旧记录。 */
    val correctingProfile: RemoteHostProfile? = null
)

internal enum class RemoteRecoverySource { SAVED, FAILED }

internal data class RemoteRecoveryTarget(
    val config: RemoteHostConfig, val profileId: String?, val name: String, val testOnly: Boolean,
    val switching: Boolean
) {
    val needsConfirmation get() = switching || config.managed && !(testOnly && config.installLatest)
    val endpoint: String get() {
        config.relay?.let { return "${config.user}@${config.displayName()} · ${it.endpointLabel()}" }
        val host = requireNotNull(config.normalizedHost())
        val address = if (':' in host) "[$host]" else host
        return "${config.user}@$address:${config.sshPort}"
    }
}

/** 与持久化规则一致，只忽略未启用的认证字段。主机、用途和当前凭据必须逐项相同。 */
private fun RemoteHostConfig.selectedAuth() = when (auth) {
    RemoteAuthType.PASSWORD -> copy(privateKey = "", passphrase = "")
    RemoteAuthType.PRIVATE_KEY -> copy(password = "")
}

internal fun RemoteHostUiState.recovery(
    source: RemoteRecoverySource, forEdit: Boolean = false
): RemoteRecoveryTarget? {
    if (busy || pendingFingerprint != null || cancellableAttemptId != null) return null
    val failed = source == RemoteRecoverySource.FAILED
    if (failed && (failure == null || attemptReceipt == null || attemptSucceeded)) return null
    val config = (if (failed) attemptConfig else saved) ?: return null
    val id = if (failed) attemptProfileId else sourceProfileId
    // 仅允许重新填写未命名直连的登录信息。这份残缺记录不能用于重连、测试或领取命名连接。
    val fixLogin = forEdit && !failed && id == null && config.canCorrectSshLogin()
    if (!fixLogin && config.validationError() != null) return null
    // 过期的命名连接不能降级成无来源的手工配置，也不套用同名连接的新凭据。
    val profile = id?.let { key ->
        val previous = correctingProfile.takeIf { failed && !attemptTestOnly }
        profiles.singleOrNull {
            it.id == key && if (previous == null) it.config == config.selectedAuth()
                else it == previous && config.sshOnly && config.relay == null
        } ?: return null
    }
    val testing = failed && attemptTestOnly
    return RemoteRecoveryTarget(config, id, profile?.name.orEmpty(), testing, status.sshConnected && !testing)
}

/** 表单只预填目标地址、短用户名和认证方式。凭据和身份确认均需走本次连接。 */
internal class ComputerCorrection(
    val address: String,
    val user: String,
    val auth: RemoteAuthType,
    val profileName: String?,
    val connect: (RemoteHostConfig, Int?) -> Boolean
)

internal fun RemoteRecoveryTarget.correction(
    submit: (RemoteHostConfig, Int?) -> Boolean
): ComputerCorrection? {
    if (testOnly || !config.canCorrectSshLogin()) return null
    val host = config.normalizedHost() ?: return null
    val endpoint = if (':' in host) "[$host]" else host
    val address = if (config.sshPort == 22) endpoint else "$endpoint:${config.sshPort}"
    val parsed = ComputerTarget.parse(address) ?: return null
    if (!ComputerTarget.acceptsDraft(address) || parsed.host != host || parsed.port != config.sshPort) return null
    return ComputerCorrection(parsed.address, config.user, config.auth, name.takeIf { profileId != null }, submit)
}

sealed interface RemoteAttemptResult {
    data class HostKeyConfirmation(val fingerprint: String) : RemoteAttemptResult
    data class Success(val message: String, val localPort: Int? = null) : RemoteAttemptResult
    data class Failure(val message: String) : RemoteAttemptResult
}

/**
 * 远程主机连接流程：校验配置 -> 首次主机密钥确认 -> SSH 认证/端口转发 -> 远程 DSH 探测 -> 切换 origin。
 *
 * 候选的网络探测不持有活动隧道锁。确认、认证和检查均通过后才切换，失败保留原主机。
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

    private val connected = LiveRemoteHosts()
    internal val activeHosts: StateFlow<List<RemoteHostStatus>> = connected.statuses
    @Volatile private var closed = false

    // 只保留原来的「最近一次」配置。切回其他在线电脑时不能把这份登录交给它的编辑和清除按钮。
    private class Saved(val connection: Int?, val config: RemoteHostConfig, val profile: String?)
    @Volatile private var lastSaved: Saved? = null

    internal fun keeps(status: RemoteHostStatus): Boolean =
        !closed && scope.isActive && connected.keeps(status)

    // 只在这个短锁内认领、取消和发布尝试，不在主线程等待网络或存储。
    private val attemptLock = Any()

    // 从抽屉选中离线连接只定位到原有确认页。记录只认本次等候的配置和页面。
    private class PendingReview(val profile: RemoteHostProfile, val original: RemoteHostStatus)
    private var review: PendingReview? = null

    internal fun reviewProfile(profile: RemoteHostProfile) = synchronized(attemptLock) {
        val state = ui.value
        check(!closed && !state.busy && state.pendingFingerprint == null && profile in state.profiles)
        review = PendingReview(profile, state.status)
    }

    internal fun consumeReview(): RemoteHostProfile? = synchronized(attemptLock) {
        val request = review ?: return@synchronized null
        review = null
        val state = ui.value
        request.profile.takeIf { !closed && !state.busy && state.pendingFingerprint == null &&
            state.status === request.original && it in state.profiles }
    }

    internal fun profileFor(status: RemoteHostStatus): String? =
        status.agentConnectionId?.let { connected[it]?.sourceProfileId }.takeIf { keeps(status) }

    internal fun maintenanceOwner(id: Int): SshMaintenanceOwner =
        checkNotNull(connected[id]) { "电脑已断开，请重新连接" }.maintenanceOwner()

    /** 只认原登录生成的连接。名称、地址或同一账号的另一份配置不足以选中后台设备。 */
    internal fun attached(expected: RemoteHostUiState, profile: RemoteHostProfile?): Int? {
        if (closed || !scope.isActive || ui.value !== expected || expected.busy ||
            expected.pendingFingerprint != null || expected.cancellableAttemptId != null) return null
        val link = if (profile == null) {
            val saved = lastSaved ?: return null
            if (saved.config != expected.saved || saved.profile != expected.sourceProfileId) return null
            connected[saved.connection ?: return null]?.takeIf { it.sourceProfileId == saved.profile }
        } else {
            if (profile !in expected.profiles) return null
            connected.fromProfile(profile.id)?.takeIf {
                it.status.agentScope == profile.config.cookieScope() &&
                    (it.status.phase == RemotePhase.SSH_ONLY) == profile.config.sshOnly
            }
        }
        return link?.takeIf { keeps(it.status) }?.id
    }

    internal suspend fun returnTo(expected: RemoteHostUiState, profile: RemoteHostProfile?, id: Int): Boolean =
        selectConnected(expected.status.agentConnectionId, id) { attached(expected, profile) == id }

    internal fun connectionLabel(status: RemoteHostStatus) =
        status.agentConnectionId?.let { connected[it]?.label() } ?: status.host

    internal fun replacesCurrent(config: RemoteHostConfig): Boolean {
        val id = ui.value.status.agentConnectionId ?: return false
        return connected[id]?.sameLogin(config.hostIdentity() ?: return false, config.user) == true
    }
    private var attemptSerial = 0L
    private var activeAttempt: Attempt? = null
    private var editingProfiles = false
    @Volatile private var pending: Attempt? = null
    private var connectionSerial = 0
    private var onScopeClose: DisposableHandle? = null

    init {
        onScopeClose = scope.coroutineContext[Job]?.invokeOnCompletion { close() }
        scope.launch {
            mutex.withLock {
                // 延迟调度到首次连接之后时，不得把刚提交的连接代次覆盖成冷启动记录。
                if (closed || lastSaved != null) return@withLock
                val saved = runCatching { storage.load() }.getOrElse { error ->
                    mutableUi.update { it.copy(error = "已保存的远程配置无法读取：${friendlyStorage(error)}") }
                    null
                }
                val source = saved?.let { runCatching { storage.sourceProfileId() }.getOrNull() }
                if (closed) return@withLock
                lastSaved = saved?.let { Saved(null, it, source) }
                mutableUi.update { it.copy(saved = saved, sourceProfileId = source) }
                refreshProfiles()
            }
        }
    }

    /** 返回是否接收本次测试；拒绝并发时，调用方不能进入等待结果的状态。 */
    fun test(config: RemoteHostConfig, profileId: String? = null): Boolean =
        testReceipt(config, profileId) != null

    fun testReceipt(config: RemoteHostConfig, profileId: String?): Long? {
        val request = reserve(config, keepTunnel = false, profileId = profileId) ?: return null
        scope.launch { execute(request) }
        return request.id
    }

    // 仅从配置重连的入口沿用已知来源；向导显式传入空 ID 表示新增。
    fun connect(config: RemoteHostConfig, profileId: String? = sourceProfileIdFor(config)) {
        launchAttempt(config, keepTunnel = true, profileId = profileId)
    }

    /** 旧页面和旧确认弹窗都不能领取新一次的失败。配置只从控制器读取。 */
    internal fun recoveryTarget(
        expected: RemoteHostUiState, source: RemoteRecoverySource, forEdit: Boolean = false
    ): RemoteRecoveryTarget? =
        synchronized(attemptLock) {
            if (expected !== mutableUi.value || !scope.isActive || editingProfiles || activeAttempt != null) null
            else expected.recovery(source, forEdit)
        }

    /** 只允许原连接或当前对话框自己的最近一次尝试继续。迟到的按钮不能覆盖同名电脑。 */
    internal fun computerCorrection(expected: RemoteHostUiState, source: RemoteRecoverySource): ComputerCorrection? {
        val original = recoveryTarget(expected, source, forEdit = true) ?: return null
        return correctionFor(expected, original)
    }

    /** 「我的连接」可能选择当前未连接的电脑。表单和后续提交必须一直绑定同一个条目。 */
    internal fun profileCorrection(expected: RemoteHostUiState, selected: RemoteHostProfile): ComputerCorrection? =
        synchronized(attemptLock) {
            if (expected !== mutableUi.value || !scope.isActive || editingProfiles || activeAttempt != null ||
                expected.profiles.singleOrNull { it.id == selected.id } != selected) return@synchronized null
            correctionFor(expected, RemoteRecoveryTarget(selected.config, selected.id, selected.name,
                testOnly = false, switching = expected.status.sshConnected))
        }

    private fun correctionFor(expected: RemoteHostUiState, original: RemoteRecoveryTarget): ComputerCorrection? {
        val profile = original.profileId?.let { id -> expected.profiles.singleOrNull { it.id == id } ?: return null }
        val connection = expected.status.agentConnectionId
        var last: Long? = null
        return original.correction edit@{ config, confirmed ->
            if (!config.sshOnly || config.relay != null || config.validationError() != null ||
                config.selectedAuth() != config) return@edit false
            val request = synchronized(attemptLock) {
                val ui = mutableUi.value
                if (!scope.isActive || ui.status.agentConnectionId != connection ||
                    ui.status.sshConnected != expected.status.sshConnected ||
                    ui.status.sshConnected && (connection == null || confirmed != connection) ||
                    !ui.status.sshConnected && confirmed != null) return@edit false
                if (last == null) {
                    if (ui !== expected) return@edit false
                } else if (ui.attemptReceipt != last || ui.attemptSucceeded ||
                    ui.attemptTestOnly || ui.cancellableAttemptId != null || ui.pendingFingerprint != null) return@edit false
                if (profile != null && ui.profiles.singleOrNull { it.id == profile.id } != profile) return@edit false
                val next = reserve(config, keepTunnel = true, profileId = original.profileId,
                    correcting = profile) ?: return@edit false
                next.activateProfile = profile != null
                last = next.id
                next
            }
            scope.launch { execute(request) }
            true
        }
    }

    internal fun reconnect(
        expected: RemoteHostUiState, source: RemoteRecoverySource, confirmed: Boolean = false
    ): Boolean {
        val request = synchronized(attemptLock) {
            val target = recoveryTarget(expected, source) ?: return false
            if (source == RemoteRecoverySource.SAVED && expected.status.sshConnected ||
                source == RemoteRecoverySource.FAILED && expected.failure?.retryable != true ||
                target.needsConfirmation && !confirmed) return false
            val previous = expected.correctingProfile.takeIf { source == RemoteRecoverySource.FAILED }
            reserve(target.config, !target.testOnly, target.profileId, previous)?.also {
                it.resumeSource = source
                it.activateProfile = target.profileId != null && !target.testOnly
            } ?: return false
        }
        scope.launch { execute(request) }
        return true
    }

    /** 命名连接同样先领取尝试编号，不能在用户取消后再异步发起连接。 */
    fun connectProfile(profile: RemoteHostProfile) {
        val request = reserve(profile.config, keepTunnel = true, profileId = profile.id) ?: return
        request.activateProfile = true
        scope.launch { execute(request) }
    }

    /**
     * 保存命名连接。
     *
     * @param connect 保存后立即连接；连接仍会重新执行主机密钥/认证/DSH 探测。
     */
    fun saveProfile(name: String, config: RemoteHostConfig, id: String?, connect: Boolean) {
        // 在排队写盘前就占用唯一尝试。断开、取消或切换后，迟到的保存不能再触发拨号。
        val request = if (connect) reserve(config, keepTunnel = true, profileId = id) ?: return else null
        if (request == null && !beginProfileEdit()) return
        scope.launch {
            try {
                saveNamedProfile(name, config, id, request)
            } finally {
                if (request == null) endProfileEdit()
            }
        }
    }

    private suspend fun saveNamedProfile(name: String, config: RemoteHostConfig, id: String?, request: Attempt?) {
        val store = profileStore
        if (store == null) {
            if (request != null && id == null) execute(request)
            else if (request != null) rejectStaleProfile(request)
            else mutableUi.update { it.copy(error = "连接库不可用，未保存") }
            return
        }
        val profile = runCatching { store.save(name, config, id) }.getOrElse { error ->
            val message = (error as? IllegalArgumentException)?.message ?: "保存连接失败，请重试"
            if (request == null) mutableUi.update { it.copy(error = message) }
            else owned(request) {
                activeAttempt = null
                mutableUi.update {
                    it.copy(busy = false, stage = null, error = message, message = "",
                        cancellableAttemptId = null, attemptProfileId = null, attemptConfig = null, correctingProfile = null)
                }
            }
            return
        }
        // 编辑配置后，旧连接仍可用，但不能再通过修改过的记录定位它。
        if (id != null && ui.value.profiles.singleOrNull { it.id == id }?.config != profile.config) {
            connected.invalidateProfile(id)
        }
        if (request != null) {
            refreshProfiles()
            owned(request) {
                request.profileId = profile.id
                request.activateProfile = true
                mutableUi.update { it.copy(attemptProfileId = profile.id) }
            }
            execute(request)
        } else {
            runCatching { store.activate(profile.id) }
            refreshProfiles()
            mutableUi.update { it.copy(message = "已保存连接“${profile.name}”", error = "") }
        }
    }

    /** 删除命名连接及加密凭据；当前已建立的远程会话不受影响，直到用户断开。 */
    fun deleteProfile(id: String) {
        if (!beginProfileEdit()) return
        scope.launch {
            try {
                mutex.withLock { deleteProfileLocked(id) }
            } finally {
                endProfileEdit()
            }
        }
    }

    private fun beginProfileEdit(): Boolean = synchronized(attemptLock) {
        if (closed || !scope.isActive || editingProfiles || activeAttempt != null || mutableUi.value.busy) return false
        editingProfiles = true
        mutableUi.update { it.copy(busy = true) }
        true
    }

    private fun endProfileEdit() = synchronized(attemptLock) {
        editingProfiles = false
        mutableUi.update { it.copy(busy = false) }
    }

    private fun deleteProfileLocked(id: String) {
        val store = profileStore ?: return
        val removed = runCatching { store.list().firstOrNull { it.id == id } }.getOrNull()
        runCatching { store.delete(id) }.getOrElse { error ->
            mutableUi.update { it.copy(error = error.message ?: "删除连接失败，请重试") }
            return
        }
        connected.invalidateProfile(id)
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
        if (activeCleared) lastSaved = null
        refreshProfiles()
        mutableUi.update {
            val state = if (it.attemptProfileId != id) it else it.copy(
                attemptConfig = null, correctingProfile = null,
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

    /** 按钮回调必须先领取当前待确认项，异步调度后不能误认领下一台电脑。 */
    fun confirmHostKey() {
        pending?.let { confirmAttempt(it.id) }
    }

    fun confirmAttempt(id: Long): Boolean {
        val request = takeConfirmation(id) ?: return false
        scope.launch { execute(request) }
        return true
    }

    internal suspend fun confirmHostKeyNow(): RemoteAttemptResult {
        val request = pending?.let { takeConfirmation(it.id) }
            ?: return RemoteAttemptResult.Failure("没有待确认的主机密钥")
        return execute(request)
    }

    private fun takeConfirmation(id: Long): Attempt? = synchronized(attemptLock) {
        val request = pending?.takeIf { it.id == id } ?: return null
        pending = null
        mutableUi.update { it.copy(busy = true, pendingFingerprint = null, pendingHost = "") }
        request
    }

    fun cancelHostKey() {
        pending?.let { cancelAttempt(it.id) }
    }

    /** 撤销仅限这次连接，旧弹窗不能关掉其它尝试或已连接的主机。 */
    fun cancelAttempt(id: Long): Boolean {
        val request = synchronized(attemptLock) {
            val current = activeAttempt ?: return false
            if (current.id != id || mutableUi.value.cancellableAttemptId != id) return false
            activeAttempt = null
            pending = null
            mutableUi.update {
                it.copy(
                    busy = false, stage = null, completedStages = emptySet(), localPort = null,
                    failure = null, error = "", attemptSucceeded = false, attemptConfig = null, correctingProfile = null,
                    attemptTestOnly = false, attemptProfileId = null, cancellableAttemptId = null, pendingFingerprint = null, pendingHost = "",
                    message = if (it.status.sshConnected) "已取消，继续使用当前电脑" else "已取消连接"
                )
            }
            current
        }
        request.cancel()
        return true
    }

    /** 已有连接被明确断开、遗忘或丢失后，不得接受先前在途的切换结果。 */
    private fun invalidateAttempt() {
        val request = synchronized(attemptLock) {
            val current = activeAttempt
            activeAttempt = null
            pending = null
            val abort = current?.takeIf { mutableUi.value.cancellableAttemptId == it.id }
            mutableUi.update { it.copy(busy = true, cancellableAttemptId = null, pendingFingerprint = null, pendingHost = "") }
            abort
        }
        request?.cancel()
    }

    /** 只切换前台投影。保留其他连接及其管道，不重新拨号、保存凭据或沿用上一页的确认。 */
    internal suspend fun selectConnected(
        expected: Int?, target: Int?, stillSelected: () -> Boolean = { true },
    ): Boolean {
        val before = machine.status
        if (before.agentConnectionId != expected) return false
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (closed || !scope.isActive || machine.status !== before) return@withLock false
                if (!stillSelected()) return@withLock false
                val next = target?.let { connected[it]?.takeIf { link -> link.alive() } ?: return@withLock false }
                if (target == expected && (target != null || before.phase == RemotePhase.LOCAL)) return@withLock true
                if (!beginProfileEdit()) return@withLock false
                val nextScope = next?.status?.cookieScope ?: DshCookieIsolation.LOCAL_SCOPE
                var switched = false
                try {
                    if (switchScope(nextScope) != null) return@withLock false
                    currentCoroutineContext().ensureActive()
                    synchronized(attemptLock) {
                        if (closed || !scope.isActive || machine.status !== before ||
                            next != null && (!connected.owns(next) || !next.alive())) return@withLock false
                        if (next == null) machine.remoteDisconnected("已切回这台手机")
                        else next.select(machine)
                        switched = true
                    }
                    publish(machine.status, message = machine.status.message, clearAttempt = true)
                    true
                } finally {
                    if (!switched && nextScope != before.cookieScope) switchScope(before.cookieScope)
                    endProfileEdit()
                }
            }
        }
    }

    /** 终端只属于提出请求的前台页。即使 A → B → A 后仍是同一隧道，旧页面也不能再领取终端。 */
    internal suspend fun openSshPty(
        agentConnectionId: Int, cols: Int, rows: Int, pageCurrent: () -> Boolean
    ): SshPty {
        require(cols in 2..500 && rows in 1..200)
        val page = machine.status
        val current = connected[agentConnectionId] ?: throw RemoteHostFailure("请先连接 SSH 主机")
        fun verify() {
            check(page.phase == RemotePhase.SSH_ONLY && page.agentConnectionId == agentConnectionId &&
                machine.status === page && keeps(page) && pageCurrent()) { "SSH 主机已切换或断开" }
        }
        mutex.withLock { currentCoroutineContext().ensureActive(); verify() }
        val pipe = current.tunnel.openPty(cols, rows)
        try {
            mutex.withLock { currentCoroutineContext().ensureActive(); verify() }
            return pipe
        } catch (error: Throwable) {
            pipe.close()
            throw error
        }
    }

    /** 在同一条已认证的连接上打开独立通道。排队期间即使端口被复用也不改连其他主机。 */
    suspend fun openAgent(program: List<String>, agentConnectionId: Int): AgentPipe {
        val args = AgentProcess.checked(program)
        require(AgentProgram.entries.none { it.argv == args && it.requiresModelChannel })
        return withAgentPipe(agentConnectionId) { it.openAgent(args) }
    }

    internal suspend fun openAgentSetup(request: AgentSetupRequest, agentConnectionId: Int): AgentPipe =
        withAgentPipe(agentConnectionId) { it.openAgentSetup(request) }

    private suspend fun withAgentPipe(agentConnectionId: Int, open: suspend (SshTunnel) -> AgentPipe): AgentPipe {
        val link = connected[agentConnectionId] ?: throw RemoteHostFailure("请先连接 SSH 主机")
        currentCoroutineContext().ensureActive()
        if (!keeps(link.status)) throw RemoteHostFailure("远程主机已断开，请重新连接")
        // 登录通道可能等待服务器很久，不能拿着所有电脑共用的提交锁。只向原连接交付结果。
        val pipe = open(link.tunnel)
        try {
            currentCoroutineContext().ensureActive()
            if (!keeps(link.status)) throw RemoteHostFailure("远程主机已断开")
            return pipe
        } catch (error: Throwable) {
            runCatching { pipe.close() }
            throw error
        }
    }

    fun disconnect() {
        val expected = machine.status
        val receipt = mutableUi.value.attemptReceipt
        scope.launch { disconnectSelected(expected, receipt) }
    }

    /** 主机列表的断开按钮精确绑定连接代次，断开后台项不触碰前台会话或在途候选。 */
    internal suspend fun disconnectConnected(expected: Int): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (closed || !scope.isActive) return@withLock false
            val link = connected[expected] ?: return@withLock false
            if (machine.status.agentConnectionId != expected) return@withLock retire(link)
            disconnectLocked("已断开电脑连接，已返回这台手机")
            true
        }
    }

    /** 本地连接代次防止延迟的确认误停新连接。远端还会校验进程的随机代次。 */
    fun stopManagedRemote(connectionId: Int) {
        val expected = machine.status
        if (expected.managedConnectionId != connectionId || mutableUi.value.busy ||
            mutableUi.value.pendingFingerprint != null) return
        scope.launch { stopManagedSelected(connectionId, expected) }
    }

    internal suspend fun stopManagedNow(connectionId: Int) = stopManagedSelected(connectionId, machine.status)

    private suspend fun stopManagedSelected(connectionId: Int, expected: RemoteHostStatus) = mutex.withLock {
        if (closed || expected !== machine.status || mutableUi.value.busy) return@withLock
        val active = connected[connectionId]?.tunnel ?: return@withLock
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

    internal suspend fun disconnectNow() = disconnectSelected(machine.status, mutableUi.value.attemptReceipt)

    private suspend fun disconnectSelected(expected: RemoteHostStatus, receipt: Long?) = mutex.withLock {
        if (!closed && machine.status === expected && mutableUi.value.attemptReceipt == receipt) {
            disconnectLocked("已断开电脑连接，已返回这台手机")
        }
    }

    private fun disconnectLocked(message: String) {
        invalidateAttempt()
        machine.status.agentConnectionId?.let { connected[it] }?.let(::retire)
        val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
        machine.remoteDisconnected(message)
        publish(
            machine.status.copy(error = cookieError.orEmpty()),
            message = machine.status.message,
            error = cookieError.orEmpty(),
            clearAttempt = true
        )
    }

    internal fun forgetAction(expected: RemoteHostUiState): () -> Unit {
        val version = storage.trustRevision
        return { scope.launch { forgetNow(expected, version) } }
    }

    internal suspend fun forgetNow(
        expected: RemoteHostUiState = mutableUi.value, version: Any = storage.trustRevision
    ) = mutex.withLock {
        val saved = expected.saved ?: return@withLock
        synchronized(attemptLock) {
            if (expected !== mutableUi.value || !beginProfileEdit()) return@withLock
        }
        try {
            // 不因过期的配置清除弹窗取消新的连接，保留其他电脑所有端口的信任。
            if (runCatching { storage.clearActive(saved, version) }.isFailure) {
                mutableUi.update { it.copy(error = "配置已变化或清除失败，请核对后重试") }
                return@withLock
            }
            val owner = lastSaved?.connection
            lastSaved = null
            if (owner != null && machine.status.agentConnectionId == owner) {
                disconnectLocked("已清除电脑连接信息，已返回这台手机")
            } else {
                // 手机上清除「上次使用」时，旧登录可能仍在后台。不能关闭别的主机或凭地址猜测归属。
                owner?.let { connected[it] }?.let(::retire)
                publish(machine.status, message = "已清除电脑连接信息", saved = null, clearAttempt = true)
            }
        } finally {
            endProfileEdit()
        }
    }

    /** 只认领当前失败产生的确认对象。清除后仍由用户手动发起新连接、核对指纹。 */
    internal suspend fun forgetChangedHostKey(review: HostKeyReview): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            synchronized(attemptLock) {
                val state = mutableUi.value
                if (!scope.isActive || state.failure?.changedKey !== review || state.attemptReceipt != review.receipt ||
                    state.attemptConfig?.hostIdentity() != review.saved.identity || pending != null || !beginProfileEdit()
                ) return@withLock false
            }
            try {
                currentCoroutineContext().ensureActive()
                if (!runCatching { storage.forgetIfCurrent(review.saved) }.getOrDefault(false)) return@withLock false
                val message = "已忘记旧指纹。请重新连接并核对新指纹。"
                val fallback = machine.status.phase == RemotePhase.FALLBACK && machine.status.error == mutableUi.value.error
                if (fallback) machine.remoteDisconnected(message)
                mutableUi.update {
                    it.copy(
                        status = if (fallback) machine.status else it.status,
                        failure = null, error = "", message = message, stage = null, completedStages = emptySet()
                    )
                }
                if (fallback) onStatus(machine.status)
                true
            } finally {
                endProfileEdit()
            }
        }
    }

    fun close() {
        synchronized(attemptLock) {
            if (closed) return
            closed = true
        }
        onScopeClose?.dispose()
        invalidateAttempt()
        val links = connected.drain()
        lastSaved = null
        machine.remoteDisconnected("已断开电脑连接")
        mutableUi.value = RemoteHostUiState(status = machine.status)
        links.forEach(LiveRemoteHost::close)
    }

    private fun launchAttempt(config: RemoteHostConfig, keepTunnel: Boolean, profileId: String? = null): Boolean {
        val request = reserve(config, keepTunnel, profileId) ?: return false
        scope.launch { execute(request) }
        return true
    }

    private fun reserve(
        config: RemoteHostConfig, keepTunnel: Boolean, profileId: String?, correcting: RemoteHostProfile? = null
    ): Attempt? =
        synchronized(attemptLock) {
            if (closed || !scope.isActive || editingProfiles || activeAttempt != null || mutableUi.value.busy) return null
            val request = Attempt(++attemptSerial, config, keepTunnel, profileId, machine.status.agentConnectionId, correcting)
            activeAttempt = request
            mutableUi.update {
                it.copy(
                    busy = true, error = "", message = "正在校验远程主机配置…",
                    pendingFingerprint = null, pendingHost = "", stage = RemoteConnectionStage.TCP,
                    completedStages = emptySet(), failure = null, attemptSucceeded = false, localPort = null,
                    attemptConfig = config, attemptProfileId = profileId, correctingProfile = correcting,
                    cancellableAttemptId = request.id, attemptReceipt = request.id, attemptTestOnly = !keepTunnel
                )
            }
            request
        }

    internal suspend fun attempt(
        config: RemoteHostConfig,
        keepTunnel: Boolean,
        forcedFingerprint: String? = null,
        profileId: String? = null
    ): RemoteAttemptResult {
        val request = reserve(config, keepTunnel, profileId) ?: return RemoteAttemptResult.Failure("已有连接正在进行")
        request.fingerprint = forcedFingerprint
        return execute(request)
    }

    private inline fun <T> owned(request: Attempt, block: () -> T): T = synchronized(attemptLock) {
        if (closed || !scope.isActive || activeAttempt !== request) throw CancellationException("连接已取消")
        block()
    }

    private fun seal(request: Attempt) = owned(request) {
        mutableUi.update { it.copy(cancellableAttemptId = null) }
    }

    private fun rejectStaleProfile(request: Attempt, staleSaved: Boolean = false) = owned(request) {
        activeAttempt = null
        if (staleSaved) lastSaved = null
        val message = "这条连接已变更或删除，请重新选择"
        mutableUi.update {
            it.copy(busy = false, error = message, message = "", stage = null, attemptProfileId = null,
                saved = if (staleSaved) null else it.saved,
                sourceProfileId = if (staleSaved) null else it.sourceProfileId,
                failure = RemoteConnectionErrors.validation(message), attemptConfig = null, correctingProfile = null, cancellableAttemptId = null, pendingHost = "", pendingFingerprint = null)
        }
        RemoteAttemptResult.Failure(message)
    }

    private suspend fun execute(request: Attempt): RemoteAttemptResult {
        val config = request.config
        var savedTrust: RemoteHostStorage.StoredFingerprint? = null
        try {
            return withContext(request.dial) {
                owned(request) { request.job = coroutineContext[Job] }
                // 在连接、旧回调重试和确认指纹后都复核来源。草稿测试允许不同于已保存的配置。
                val source = request.profileId
                if (request.resumeSource == RemoteRecoverySource.SAVED && !runCatching {
                        storage.load() == config.selectedAuth().copy(host = config.host.trim()) &&
                            storage.sourceProfileId() == source
                    }.getOrDefault(false)) {
                    return@withContext rejectStaleProfile(request, staleSaved = true)
                }
                if (source != null) {
                    val stored = runCatching { profileStore?.load(source) }.getOrNull()
                    val valid = when {
                        stored == null -> false
                        request.correcting != null -> request.correcting == stored
                        request.keepTunnel || request.resumeSource != null -> stored.config == config.selectedAuth()
                        else -> true
                    }
                    if (!valid) {
                        if (request.resumeSource != null || request.correcting != null) refreshProfiles()
                        return@withContext rejectStaleProfile(request)
                    }
                }
                val validation = config.validationError()
                val identity = config.hostIdentity()
                if (validation != null || identity == null) return@withContext owned(request) {
                    activeAttempt = null
                    failWith(RemoteConnectionErrors.validation(validation ?: "远程主机身份无效"), false)
                }
                // 已经在后台运行的登录不能被另一台电脑上的连接按钮悄悄替换。测试只验候选。
                if (request.keepTunnel && connected.connectedElsewhere(identity, config.user, request.originalConnectionId)) {
                    return@withContext owned(request) {
                        activeAttempt = null
                        failWith(RemoteConnectionErrors.validation("这台电脑已连接，请切回该电脑。更换登录前请先断开原连接。"), false)
                    }
                }
                val host = config.displayName()
                val trusted = request.fingerprint ?: storage.readTrust(identity)?.also { savedTrust = it }?.value
                owned(request) {
                    mutableUi.update { it.copy(
                        message = if (config.relay != null) "正在通过中继 ${config.relay.endpointLabel()} 配对 $host…"
                            else "正在连接 ${config.user}@$host:${config.sshPort}…"
                    ) }
                }
                if (trusted == null) {
                    val probe = probeHostKey(request)
                    return@withContext owned(request) {
                        request.fingerprint = probe.fingerprint
                        pending = request
                        mutableUi.update {
                            it.copy(
                                busy = false, pendingFingerprint = probe.fingerprint, pendingHost = host,
                                message = "首次连接 $host，请核对主机密钥指纹后确认",
                                stage = RemoteConnectionStage.SSH_HANDSHAKE,
                                completedStages = setOf(RemoteConnectionStage.TCP, RemoteConnectionStage.SSH_HANDSHAKE)
                            )
                        }
                        RemoteAttemptResult.HostKeyConfirmation(probe.fingerprint)
                    }
                }
                openAndVerify(request, identity, trusted)
            }
        } catch (error: Throwable) {
            if (error is CancellationException) {
                cancelAttempt(request.id)
                currentCoroutineContext().ensureActive()
            }
            return synchronized(attemptLock) {
                if (activeAttempt !== request) return RemoteAttemptResult.Failure("连接已取消")
                activeAttempt = null
                val failure = RemoteConnectionErrors.from(error, mutableUi.value.stage)
                val review = savedTrust?.let { previous -> reviewChangedKey(request, previous, error) }
                failWith(if (review != null) failure.copy(changedKey = review) else failure, request.keepTunnel)
            }
        }
    }

    private fun reviewChangedKey(
        request: Attempt, previous: RemoteHostStorage.StoredFingerprint, error: Throwable
    ): HostKeyReview? {
        // 中继按 hostId 绑定；首次握手、人工确认后的二次变化也没有可清除的旧记录。
        if (request.config.relay != null || error !is RemoteHostKeyChangedException) return null
        val host = request.config.normalizedHost() ?: return null
        val fingerprint = Regex("SHA256:[A-Za-z0-9+/]{43}")
        if (!fingerprint.matches(previous.value) || !fingerprint.matches(error.actualFingerprint) ||
            error.actualFingerprint == previous.value
        ) return null
        val address = (if (':' in host) "[$host]" else host) + ":" + request.config.sshPort
        return HostKeyReview(request.id, previous, address, error.actualFingerprint)
    }

    private suspend fun openAndVerify(
        request: Attempt, identity: String, fingerprint: String
    ): RemoteAttemptResult {
        val config = request.config
        val keepTunnel = request.keepTunnel
        owned(request) {
            mutableUi.update {
                it.copy(
                    message = when {
                        config.sshOnly -> "正在验证 SSH 连接…"
                        config.relay != null -> "正在通过中继建立 SSH 通道并检测远程 DSH…"
                        else -> "正在建立 SSH 隧道并检测远程 DSH…"
                    },
                    busy = true, failure = null, stage = RemoteConnectionStage.TCP,
                    completedStages = emptySet(), attemptSucceeded = false, localPort = null
                )
            }
        }
        var candidate: SshTunnel? = null
        try {
            // 测试只认证 SSH 和检查前置条件。传输层根本拿不到安装或启动指令。
            val checkOnly = !keepTunnel && config.installLatest
            val target = if (checkOnly) config.copy(managed = false, installLatest = false, sshOnly = true) else config
            val opened = openTunnel(request, target, fingerprint)
            // 一个传输实例只能属于一个登录，不能当作候选继续操作或在失败时被误关。
            if (connected.owns(opened)) throw RemoteHostFailure("该连接已在使用，请重新连接")
            candidate = opened
            owned(request) { check(candidate.isAlive()) }
            if (checkOnly) {
                publishStage(request, RemoteConnectionStage.MANAGED_CHECK)
                candidate.checkManagedPrerequisites()
            }
            val managed = candidate.managed
            if (target.managed != (managed != null)) throw ManagedDshProtocol.failure("")
            val stages = RemoteConnectionStage.forMode(config.sshOnly, checkOnly).toSet()
            val port = candidate.localPort.takeUnless { target.sshOnly }
            if (port != null) {
                publishStage(request, RemoteConnectionStage.PORT_FORWARD)
                publishStage(request, RemoteConnectionStage.DSH_PROBE)
                if (!httpProbe(port)) {
                    if (managed != null) throw RemoteHostFailure("托管 DSH 未响应，请检查远端实例状态")
                    throw RemoteHostFailure(
                        "远程 DSH 端口未响应；请确认远程 DSH 已启动并监听 127.0.0.1:${config.remoteDshPort}"
                    )
                }
            }
            return mutex.withLock {
                currentCoroutineContext().ensureActive()
                seal(request)
                val established = candidate
                if (!established.isAlive() || machine.status.agentConnectionId != request.originalConnectionId) {
                    throw RemoteHostFailure("连接已变化，请重新连接")
                }
                if (!keepTunnel) {
                    established.close()
                    candidate = null
                    rememberTrust(identity, fingerprint)
                    val message = when {
                        checkOnly -> "SSH、Node.js 和 npm 检查通过。连接时才会准备 DSH。"
                        config.sshOnly -> "SSH 认证通过。新建对话时将启动所选 Agent。"
                        managed != null -> "托管 DSH 已就绪。关闭向导后仍会运行，连接后可手动停止。"
                        else -> "连接测试成功：SSH 认证通过，远程 DSH 端口可达"
                    }
                    owned(request) {
                        activeAttempt = null
                        mutableUi.update {
                            it.copy(busy = false, error = "", message = message, attemptSucceeded = true,
                                localPort = port, stage = RemoteConnectionStage.COMPLETE, completedStages = stages,
                                failure = null)
                        }
                    }
                    return@withLock RemoteAttemptResult.Success(message, port)
                }

                val endpoint = if (port == null) null else {
                    (if (managed != null) managed.endpoint(port) else config.endpointFor(port))
                        ?: throw RemoteHostFailure("本机 SSH 隧道端口无效")
                }
                val scope = if (endpoint == null) DshCookieIsolation.LOCAL_SCOPE else config.cookieScope()
                val prior = machine.status.cookieScope
                val known = storage.knownFingerprint(identity)
                var replaced: LiveRemoteHost? = null
                lateinit var next: LiveRemoteHost
                try {
                    if ((scope != prior || !machine.status.sshConnected) && switchScope(scope) != null) {
                        throw RemoteHostFailure("无法隔离主机 Cookie，已取消远程连接")
                    }
                    if (!established.isAlive()) throw RemoteHostFailure("连接已断开，请重新连接")
                    rememberTrust(identity, fingerprint)
                    try {
                        saveConnection(request) {
                            // 同步落盘可能远慢于握手。最后一次存活检查与接替旧连接之间不再做磁盘操作。
                            owned(request) {
                                if (!established.isAlive() || machine.status.agentConnectionId != request.originalConnectionId ||
                                    connected.connectedElsewhere(identity, config.user, request.originalConnectionId)) {
                                    throw RemoteHostFailure("连接已断开，请重新连接")
                                }
                                check(connectionSerial < Int.MAX_VALUE)
                                val serial = ++connectionSerial
                                if (endpoint == null) {
                                    machine.sshConnected(config.displayName(), fingerprint, serial, config.cookieScope())
                                } else {
                                    machine.remoteConnected(endpoint, config.displayName(), established.localPort, fingerprint,
                                        scope, managedConnectionId = if (managed != null) serial else null, agentConnectionId = serial)
                                }
                                next = LiveRemoteHost(machine.status, established, identity, config.user, endpoint,
                                    request.profileId, config.sshPort)
                                next.observer = watchTunnel(next)
                                request.profileId?.let(connected::invalidateProfile)
                                replaced = connected.install(next)
                                lastSaved = Saved(serial, config, request.profileId)
                                candidate = null
                                activeAttempt = null
                            }
                        }
                    } catch (e: Exception) {
                        if (known == null) runCatching { storage.forgetFingerprint(identity) }
                        if (e is RemoteHostFailure || e is CancellationException) throw e
                        throw RemoteHostFailure("凭据无法加密保存，已取消远程连接")
                    }
                } catch (error: Throwable) {
                    if (scope != prior) switchScope(prior)
                    throw error
                }
                replaced?.close()
                next.observer?.start()
                publish(machine.status, message = machine.status.message, saved = config,
                    sourceProfileId = request.profileId, attemptSucceeded = true, localPort = port,
                    stage = RemoteConnectionStage.COMPLETE, completedStages = stages)
                val store = profileStore
                val profileId = request.profileId
                if (request.activateProfile && profileId != null && store != null) {
                    runCatching { store.activate(profileId) }
                    refreshProfiles()
                }
                RemoteAttemptResult.Success(machine.status.message, port)
            }
        } finally {
            runCatching { candidate?.close() }
        }
    }

    private fun saveConnection(request: Attempt, accept: () -> Unit) {
        val previous = request.correcting
        if (previous == null) {
            storage.saveAndAccept(request.config, request.profileId, accept = accept)
        } else {
            check(previous.id == request.profileId)
            checkNotNull(profileStore).replaceAndAccept(previous, request.config, storage, accept)
        }
    }

    private fun rememberTrust(identity: String, fingerprint: String) {
        val known = storage.knownFingerprint(identity)
        if (known != null && known != fingerprint) throw RemoteHostKeyChangedException(fingerprint)
        if (known == null) runCatching { storage.trustFingerprint(identity, fingerprint) }.getOrElse {
            throw RemoteHostFailure("主机密钥信任记录无法保存，已取消远程连接")
        }
    }

    /** 每个连接独立观察。重连后的旧观察器、后台断线和在途候选互不接管。 */
    private fun watchTunnel(link: LiveRemoteHost): Job = scope.launch(start = CoroutineStart.LAZY) {
        while (isActive) {
            delay(5_000)
            if (!connected.owns(link)) return@launch
            if (link.alive()) continue
            mutex.withLock {
                if (closed || !connected.owns(link)) return@withLock
                if (machine.status.agentConnectionId != link.id) {
                    retire(link)
                    return@withLock
                }
                invalidateAttempt()
                retire(link)
                val cookieError = switchScope(DshCookieIsolation.LOCAL_SCOPE)
                machine.remoteFailed(
                    if (cookieError == null) "SSH 隧道已断开" else "SSH 隧道已断开；$cookieError"
                )
                publish(
                    machine.status,
                    message = machine.status.message,
                    error = machine.status.error,
                    // 掉线恢复只认失联的登录，不能把另一台电脑的最近配置给到重试入口。
                    saved = lastSaved?.takeIf { it.connection == link.id }?.config,
                    failure = RemoteFailureInfo(
                        stage = null,
                        kind = RemoteFailureKind.NETWORK,
                        reason = "SSH 隧道已断开",
                        suggestion = "已回到手机工作台，请检查网络后重新连接",
                        retryable = false
                    ),
                    clearAttempt = true
                )
            }
            return@launch
        }
    }

    /** 候选失败只更新尝试结果，绝不关闭旧隧道、变更原主机身份或把任务引回本机。 */
    private fun failWith(info: RemoteFailureInfo, keepTunnel: Boolean): RemoteAttemptResult {
        val message = info.message
        if (keepTunnel && !machine.status.sshConnected) {
            machine.remoteFailed(message)
            publish(machine.status, message = machine.status.message, error = machine.status.error,
                failure = info, stage = info.stage ?: mutableUi.value.stage, completedStages = mutableUi.value.completedStages)
        } else {
            mutableUi.update {
                val invalid = info.kind == RemoteFailureKind.VALIDATION
                it.copy(
                    busy = false, error = message, failure = info, attemptSucceeded = false,
                    message = if (it.status.sshConnected) "继续使用当前电脑" else "",
                    stage = if (invalid) null else info.stage ?: it.stage,
                    completedStages = if (invalid) emptySet() else it.completedStages,
                    cancellableAttemptId = null
                )
            }
        }
        return RemoteAttemptResult.Failure(message)
    }

    private fun switchScope(scope: String): String? =
        runCatching { activateScope(scope) }.exceptionOrNull()?.let { "主机 Cookie 隔离失败，请重启应用后重试" }

    private fun retire(link: LiveRemoteHost): Boolean {
        if (!connected.remove(link)) return false
        link.close()
        return true
    }

    private fun publish(
        status: RemoteHostStatus,
        message: String,
        saved: RemoteHostConfig? = lastSaved?.takeIf {
            !status.sshConnected || it.connection == status.agentConnectionId
        }?.config,
        error: String = "",
        failure: RemoteFailureInfo? = null,
        stage: RemoteConnectionStage? = null,
        completedStages: Set<RemoteConnectionStage> = emptySet(),
        attemptSucceeded: Boolean = false,
        localPort: Int? = null,
        clearAttempt: Boolean = false,
        sourceProfileId: String? = lastSaved?.profile
    ) {
        if (closed) return
        mutableUi.update {
            it.copy(
                saved = saved,
                sourceProfileId = sourceProfileId.takeIf { saved != null },
                status = status,
                cancellableAttemptId = null,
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
                correctingProfile = if (clearAttempt || attemptSucceeded) null else it.correctingProfile,
                attemptProfileId = if (clearAttempt) null else it.attemptProfileId,
                attemptReceipt = if (clearAttempt) null else it.attemptReceipt,
                attemptTestOnly = !clearAttempt && it.attemptTestOnly
            )
        }
        onStatus(status)
    }

    private fun publishStage(request: Attempt, stage: RemoteConnectionStage) = owned(request) {
        if (request.config.managed && (request.keepTunnel || !request.config.installLatest) &&
            stage in RemoteConnectionStage.MANAGED_CHECK..RemoteConnectionStage.MANAGED_START) {
            seal(request)
        }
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

    private suspend fun probeHostKey(request: Attempt): HostKeyProbe {
        val staged = transport as? StagedSshTransport
        return if (staged != null) staged.probeHostKey(request.config) { publishStage(request, it) }
        else transport.probeHostKey(request.config)
    }

    private suspend fun openTunnel(request: Attempt, config: RemoteHostConfig, fingerprint: String): SshTunnel {
        val staged = transport as? StagedSshTransport
        if (staged != null) return staged.open(config, fingerprint) { publishStage(request, it) }
        publishStage(request, RemoteConnectionStage.SSH_HANDSHAKE)
        publishStage(request, RemoteConnectionStage.AUTHENTICATION)
        // 无分阶段回调的传输无法区分认证与启动，提交远端操作前就结束取消窗口。
        if (config.managed) seal(request)
        return transport.open(config, fingerprint)
    }

    private fun refreshProfiles() {
        val store = profileStore ?: return
        val profiles = runCatching { store.list() }.getOrElse { emptyList() }
        val active = runCatching { store.activeId() }.getOrNull()
        mutableUi.update { state ->
            // 上次连接的归属与实际登录一起提交。切换后立即退出时，独立的偏好标记可能仍留在上一台。
            val source = state.sourceProfileId?.takeIf { id ->
                profiles.any { it.id == id && it.config == state.saved?.selectedAuth() }
            }
            state.copy(profiles = profiles, activeProfileId = source ?: active)
        }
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
        if (current.saved == config) return current.sourceProfileId
        return null
    }

    private class Attempt(
        val id: Long,
        val config: RemoteHostConfig,
        val keepTunnel: Boolean,
        var profileId: String?,
        val originalConnectionId: Int?,
        val correcting: RemoteHostProfile?
    ) {
        val dial = SshPendingDial()
        var fingerprint: String? = null
        var activateProfile = false
        var resumeSource: RemoteRecoverySource? = null
        var job: Job? = null

        fun cancel() {
            dial.cancel()
            job?.cancel()
        }
    }
}
