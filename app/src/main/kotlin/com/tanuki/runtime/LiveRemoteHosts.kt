package com.tanuki.runtime

import java.util.Collections
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一项只对应一条已认证的隧道。转发端点可能带票据，不能进入界面状态或按主机名查找。 */
internal class LiveRemoteHost(
    val status: RemoteHostStatus,
    val tunnel: SshTunnel,
    private val identity: String,
    private val user: String,
    private val endpoint: RemoteEndpoint?,
    sourceProfileId: String? = null,
    private val sshPort: Int = 22,
) {
    val id = checkNotNull(status.agentConnectionId)
    var observer: Job? = null
    @Volatile var sourceProfileId: String? = sourceProfileId
        private set
    fun invalidateProfile(id: String) {
        if (sourceProfileId == id) sourceProfileId = null
    }
    fun maintenanceOwner() = SshMaintenanceOwner(status.fingerprint, user)

    // 同一个 SSH 登录共用安装目录。换 DSH 端口、服务模式或中继房间不能另开维护租约。
    fun label(): String {
        val host = status.host.let { if (':' in it && !it.startsWith("relay:") && !it.startsWith("[")) "[$it]" else it }
        return "$user@$host:$sshPort"
    }

    fun sameLogin(address: String, login: String) = identity == address && user == login
    fun replaces(other: LiveRemoteHost) = other.sameLogin(identity, user)
    fun alive() = runCatching { tunnel.isAlive() }.getOrDefault(false)

    fun select(machine: RemoteHostMachine) {
        // 每次返回都创建新的前台状态。旧页的终端请求不能因回到同一连接而重新有效。
        if (endpoint == null) {
            machine.sshConnected(status.host, status.fingerprint, id, status.agentScope)
        } else {
            machine.remoteConnected(endpoint, status.host, checkNotNull(status.localPort), status.fingerprint,
                status.cookieScope, status.managedConnectionId, id)
        }
    }

    fun close() {
        observer?.cancel()
        runCatching { tunnel.close() }
    }
}

/** 只在提交、明确断开或确认掉线时改表。读端不等待其他电脑的认证、写盘和通道协商。 */
internal class LiveRemoteHosts {
    @Volatile private var entries = emptyMap<Int, LiveRemoteHost>()
    private val mutable = MutableStateFlow<List<RemoteHostStatus>>(emptyList())
    val statuses = mutable.asStateFlow()

    operator fun get(id: Int): LiveRemoteHost? = entries[id]
    fun owns(link: LiveRemoteHost) = entries[link.id] === link
    fun owns(tunnel: SshTunnel) = entries.values.any { it.tunnel === tunnel }

    fun keeps(status: RemoteHostStatus): Boolean {
        val id = status.agentConnectionId ?: return false
        val link = entries[id] ?: return false
        val known = link.status
        return known.phase == status.phase && known.agentScope == status.agentScope &&
            known.cookieScope == status.cookieScope && known.fingerprint == status.fingerprint &&
            link.alive() && owns(link)
    }

    fun invalidateProfile(id: String) = entries.values.forEach { it.invalidateProfile(id) }
    fun fromProfile(id: String) = entries.values.singleOrNull { it.sourceProfileId == id }

    fun connectedElsewhere(address: String, login: String, selected: Int?) =
        entries.values.any { it.id != selected && it.sameLogin(address, login) && it.alive() }

    /** 返回需要回收的原登录。只在换代成功后关闭，失败的候选绝不替换活动项。 */
    @Synchronized
    fun install(link: LiveRemoteHost): LiveRemoteHost? {
        val old = entries.values.firstOrNull(link::replaces)
        replace(entries.filterKeys { it != old?.id } + (link.id to link))
        return old
    }

    @Synchronized
    fun remove(link: LiveRemoteHost): Boolean {
        if (!owns(link)) return false
        replace(entries - link.id)
        return true
    }

    @Synchronized
    fun drain(): List<LiveRemoteHost> {
        val links = entries.values.toList()
        replace(emptyMap())
        return links
    }

    private fun replace(next: Map<Int, LiveRemoteHost>) {
        entries = next
        mutable.value = Collections.unmodifiableList(next.values.map { it.status })
    }
}
